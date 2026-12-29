package com.antivocale.app

import android.app.Application
import android.os.StrictMode
import android.util.Log
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import androidx.work.Configuration
import com.antivocale.app.audio.MemoryReadings
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.LocaleManager
import androidx.hilt.work.HiltWorkerFactory
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import javax.inject.Inject

@HiltAndroidApp
class BridgeApplication : Application(), Configuration.Provider {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var shareTargetManager: ShareTargetManager
    @Inject lateinit var shareShortcutManager: ShareShortcutManager
    @Inject lateinit var voiceNoteIdentityCache: com.antivocale.app.receiver.VoiceNoteIdentityCache
    @Inject lateinit var launcherIconManager: com.antivocale.app.ui.appearance.LauncherIconManager
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var externalModelStore: com.antivocale.app.data.ExternalModelStore
    @Inject lateinit var externalImportRepairer: com.antivocale.app.data.ExternalImportRepairer
    @Inject lateinit var logDao: com.antivocale.app.data.local.LogDao
    /** TASK-1037: the session store the cold-start park and the cleanup exemption read. */
    @Inject lateinit var sessionDao: com.antivocale.app.data.local.SessionDao
    @Inject lateinit var scheduledFolderStore: com.antivocale.app.data.ScheduledFolderStore
    @Inject lateinit var voiceNoteDetectionCoordinators: com.antivocale.app.data.VoiceNoteDetectionCoordinators
    @Inject lateinit var biasingVocabSupplement: com.antivocale.app.data.download.BiasingVocabSupplement
    /** TASK-1335: the deferred orphan sweep; the app-start arm below. */
    @Inject lateinit var stagedAudioOrphanSweeper: com.antivocale.app.data.StagedAudioOrphanSweeper

    /**
     * Shared process-lifetime scope for startup work that must not block the
     * first frame (TASK-438; see [ApplicationScope]). Launch sites pass an
     * explicit dispatcher because the scope itself carries none.
     */
    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    /**
     * Provides the Hilt-aware [androidx.work.WorkManager] configuration so that
     * `@HiltWorker`-annotated Workers (e.g. SubtitleChoiceTimeoutWorker) get their
     * dependencies injected. The manifest disables WorkManager's default
     * initializer so this factory wins.
     */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    companion object {
        private const val PREFS_NAME = "localai_migration_prefs"
        private const val KEY_LANGUAGE_MIGRATED = "language_preference_migrated_v2"
    }

    override fun onCreate() {
        super.onCreate()
        // TASK-1216 AC4: debug-only runtime catch-all for main-thread disk
        // I/O. The static hook (main-thread-io-guard.py) can only see the
        // staged hunk; this surfaces helpers outside it on every device
        // trial. penaltyLog, not penaltyDeath: the trial keeps running and
        // the violation lands in logcat with its stack.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyLog()
                    .build())
        }
        com.antivocale.app.data.catalog.BundledCatalog.attach(this)
        // TASK-684 review: ORDERING. The suspension sweep (further down)
        // posts a Retry notification pointing at files/shared_audio; this
        // 24h cleanup must not delete that file BEFORE the offer. The sweep
        // itself now guards on the file's existence (drops a dead Retry
        // action rather than offering a doomed one), so both orders stay
        // honest; keep the cleanup where it is (early) and let the sweep's
        // guard decide per row.
        // TASK-899 (MEDIUM-4): the cleanup's directory syscalls (exists/
        // listFiles/lastModified/delete) used to run on main here; the
        // ordering note above stays true in both orders (the sweep guards
        // per row), so the move to the application scope is behavior-neutral.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // TASK-1037: the sweep must not delete a live session's source
            // file (the session table IS the live set; the parked-session
            // Resume action would die on a missing file).
            val exempt = runCatching {
                sessionDao.getLiveSourcePaths().toSet()
            }.getOrElse { e ->
                android.util.Log.w("BridgeApplication", "session source read failed; cleanup unexempted", e)
                emptySet()
            }
            runCatching {
                com.antivocale.app.util.SharedAudioHandler.cleanupOldFiles(
                    this@BridgeApplication, exemptPaths = exempt)
            }.onFailure { e ->
                android.util.Log.w("BridgeApplication", "shared_audio cleanup failed", e)
            }
            // TASK-1335: the deferred orphan sweep's app-start arm, the same
            // debounced pass the row-deletion arms schedule. It rides the
            // sweeper's own grace (ORPHAN_SWEEP_GRACE_MS), so a file
            // orphaned while the process was dead is never taken closer
            // than the grace to this start; the 24h cleanup above stays the
            // net either way.
            stagedAudioOrphanSweeper.scheduleAtStartup()
        }
        // TASK-1226 slice 3 (P2), redesigned by TASK-1351: the
        // revision-update crash-window recovery. A kill between the swap's
        // two directory renames leaves an installed variant without its
        // live dir; a kill during the c1 moves leaves a PARTIAL live dir
        // beside a staging that already holds the moved files. The sweep
        // restores (old -> live, then the moved files back into the live)
        // so every state converges to the complete OLD revision, deletes
        // the staging twins and prunes the stale acceptance rows; the
        // built-in orphan cleaner's valid set carries the twin names too
        // (ModelViewModel's sweep), so the two IO passes cannot race each
        // other into deleting the old bytes. Contained: one unreadable dir
        // must not abort the rest of the startup.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                com.antivocale.app.data.download.RevisionAcceptanceStore
                    .init(this@BridgeApplication.filesDir)
            }
            for (entryId in com.antivocale.app.transcription.BuiltInBackendIds.ALL) {
                runCatching {
                    val manager = com.antivocale.app.transcription.SherpaModelManager.of(entryId)
                    com.antivocale.app.data.download.RevisionUpdateRecovery.sweep(
                        manager.getModelStorageDir(this@BridgeApplication),
                        manager.validModelDirNames +
                            com.antivocale.app.data.catalog.RetiredModelDirs.retiredDirNames,
                    )
                }.onFailure { e ->
                    android.util.Log.w("BridgeApplication", "revision-update recovery failed for $entryId", e)
                }
            }
        }
        // TASK-1363: the omni_runner compile cache is request-scoped; a
        // process death mid-request can leave cacheDir/omni_runner_cache
        // behind (the request scope's close never ran). The sweep removes
        // the whole root, skipping a root touched within its mtime grace:
        // a request this process just started refreshes the root's mtime
        // at its first materialization (the old dir at the key is removed
        // and recreated, never adopted). A sweep that has already passed
        // the grace check when a request creates its dir can still race
        // it; that window stays open by design, bounded by the executor's
        // per-spawn mkdirs to a recompile. Contained: a cache concern
        // never crashes startup.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                com.antivocale.app.transcription.OmniRunnerExecutor
                    .sweepOrphanedCaches(this@BridgeApplication.cacheDir)
            }.onFailure { e ->
                android.util.Log.w("BridgeApplication", "omni_runner cache sweep failed", e)
            }
        }
        // TASK-741: reconcile the folder-watch schedules with the records at
        // every process start (off the main thread; the DataStore read is
        // disk IO). WorkManager persists periodic work itself, but a crash
        // between a store write and its sync, or a backup/restore carrying
        // the DataStore without the WorkManager database, would otherwise
        // leave watched folders unscheduled until the next UI edit.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                com.antivocale.app.work.ScheduledFolderScheduler.sync(
                    this@BridgeApplication, scheduledFolderStore.folders(),
                )
            }.onFailure { e ->
                android.util.Log.w("BridgeApplication", "Folder-watch schedule reconcile failed", e)
            }
        }
        // BEFORE syncAll: a persisted "custom-transductor" id must already resolve to an
        // external record, or the share sync (and any early transcription) would see a
        // registry without it and silently fall through to the LLM loader.
        // TASK-899 (ANR audit HIGH-2): the migration used to runBlocking the
        // MAIN thread here (a SHA-256 over ~326 MB of legacy model files for
        // every upgrading user); it now runs on the application scope, arms
        // StartupSweepGate (so no transcription resolves a backend before the
        // registry is migrated), and the share-sync chain below JOINS it as
        // its first step, preserving the old ordering without blocking
        // onCreate. Contained: any IO failure must not crash
        // Application.onCreate (which runs before the global exception
        // handler is installed); the failure path clears the done-marker so
        // the migration retries next launch.
        val legacyMigrationJob = applicationScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                com.antivocale.app.data.CustomTransducerMigrator(preferencesManager, externalModelStore).migrate()
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "External-model migration failed (will retry on next launch)", e)
                // Clear the done-marker so the migration retries on the next launch.
                runCatching { preferencesManager.saveExternalMigrationDone(false) }
            }
        }.also { com.antivocale.app.service.StartupSweepGate.arm(it) }
        // TASK-1219: one-shot WhatsApp auto-copy default migration (see
        // PerAppPreferencesManager.migrateWhatsAppAutoCopyDefaultToOff).
        // Same containment rule: a failure must not crash onCreate, and the
        // marker lands atomically with the removals, so a retry next launch
        // is safe.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            runCatching {
                com.antivocale.app.data.PerAppPreferencesManager(this@BridgeApplication)
                    .migrateWhatsAppAutoCopyDefaultToOff()
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "WhatsApp auto-copy default migration failed (will retry on next launch)", e)
            }
        }.also { com.antivocale.app.service.StartupSweepGate.arm(it) }
        // TASK-993: one-shot legacy promotion (a saved summary prompt with
        // no preset key -> preset=custom); idempotent, re-checked at every
        // start because a settings import can recreate the legacy state.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { preferencesManager.reconcileLegacySummaryPrompt() }
                .onFailure { android.util.Log.w("BridgeApplication", "summary preset reconcile failed", it) }
        }
        // Road test 2026-10-08: backfill of name-derived languages for
        // records imported before the derivation existed (paraformer-zh and
        // friends). Runs at EVERY app start, idempotently (writes only when
        // something changes): import paths that still pass no languages
        // rely on the repeated pass. Must stay OUTSIDE the identity
        // collector above: that collect never completes, so code placed
        // after it inside the same coroutine never runs (code review).
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { externalModelStore.backfillDerivedLanguages() }
                .onFailure { android.util.Log.w("BridgeApplication", "language backfill failed", it) }
        }
        // TASK-994.1: fetch missing variant supplements (the transducer
        // biasing vocab, ~100-320KB) into INSTALLED model dirs, only when
        // the personal dictionary is set; silent, deferred to the next
        // start on failure. A dir without its supplement stays valid, so
        // this can never trigger a heal or a re-download.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { biasingVocabSupplement.run(this@BridgeApplication) }
                .onFailure { android.util.Log.w("BridgeApplication", "supplement pass failed", it) }
        }
        // TASK-994.1: the pass also runs when the dictionary CHANGES
        // (drop(1) skips the value the startup pass above already served;
        // the delay coalesces save-time typing bursts, collectLatest
        // cancels the superseded run): a first-term edit arms biasing
        // within seconds instead of at the next app start.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            preferencesManager.keywordBiasing
                .drop(1)
                .collectLatest {
                    delay(2_000)
                    // The stale-resident fix first (any edit or clear must
                    // reach the armed recognizer), then the fetch pass.
                    biasingVocabSupplement.onDictionaryChanged()
                    runCatching { biasingVocabSupplement.run(this@BridgeApplication) }
                        .onFailure { android.util.Log.w("BridgeApplication", "supplement pass failed", it) }
                }
        }
        // TASK-1204 review: a History DB corruption recovery recreates the
        // database with every row gone, so every reading-bubble shortcut
        // is stale from that moment; without this collector they would
        // linger in the system's conversation surfaces forever (the
        // per-row removal never fires for rows that vanished out-of-band).
        // Process-lifetime because a recovery can fire mid-session from
        // any lazily opened connection, not just at startup.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // filterNotNull: the flow's initial null is a normal start, not
            // a recovery; live shortcuts must survive it.
            com.antivocale.app.data.local.HistoryRecoveryLedger.lastRecovery
                .filterNotNull()
                .collect {
                    com.antivocale.app.service.BubbleConversations.removeAllOurs(this@BridgeApplication)
                }
        }
        // TASK-736 hardening: the identity listener's COMPONENT follows the
        // preference (ships disabled; the toggle, TEST_SPI, or any other
        // writer flips it here, one owner). The flow itself carries the
        // TASK-1009 guard (prefFlow's distinctUntilChanged), so the write
        // is a binder call. Off also clears the RAM identity cache: the
        // service's own collector is cancelled by the disable itself, so
        // this owner must do it (the RAM-only contract: off leaves nothing
        // readable).
        applicationScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            preferencesManager.voiceNoteIdentityEnabled.collect { enabled ->
                voiceNoteIdentityCache.accepting = enabled
                com.antivocale.app.receiver.VoiceNoteIdentityComponent.setEnabled(
                    this@BridgeApplication, enabled)
                if (!enabled) voiceNoteIdentityCache.clear()
            }
        }
        // TASK-272: the voice-note auto-transcription lifecycle (new
        // WhatsApp and WhatsApp Business voice notes enqueue directly, one
        // coordinator per source). start() only arms the preference
        // collector on the application scope; the detector's baseline
        // subscription happens off the main thread inside the coordinator,
        // and only while the toggle AND the runtime permission both hold.
        voiceNoteDetectionCoordinators.start()
        // TASK-272: delete system registrations of channels the enum no
        // longer declares (upgraded installs keep them as dead toggles).
        runCatching {
            com.antivocale.app.util.AppNotificationChannel.cleanupRemovedChannels(this)
        }

        // TASK-785: the Open Transcribe provider component follows its gate
        // the same one-owner way. The flow replays its cached value at
        // startup, so this collector subsumes the former startup-only sync
        // and covers every writer of the preference (the Settings toggle,
        // TEST_SPI, any future one); setEnabled reads first, so the replay
        // never churns package state for the default-off case.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            preferencesManager.openTranscribeEnabled.collect { enabled ->
                com.antivocale.app.service.OpenTranscribeComponentSync
                    .setEnabled(this@BridgeApplication, enabled)
            }
        }

        // TASK-643: builds <=1.13.x persisted the unsuffixed catalog URL on
        // "Restore"; that literal is now the FROZEN legacy index and would
        // read as a phantom override (custom-source badge, no asset fallback,
        // never sees new entries). Clear it once here; a genuine custom URL
        // never equals the legacy default.
        runCatching {
            kotlinx.coroutines.runBlocking {
                if (preferencesManager.externalCatalogUrl.first() ==
                    com.antivocale.app.data.ExternalCatalogRepository.LEGACY_DEFAULT_CATALOG_URL
                ) {
                    preferencesManager.clearExternalCatalogUrl()
                }
            }
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "Legacy catalog-URL cleanup failed (phantom pin stays; retries next launch)", e)
        }

        // TASK-640: a leaked pendingBackendLoad marker means the previous
        // launch died inside a native model load. Quarantine the external
        // record (it becomes unresolvable for the cleaner below) and tell the
        // user, instead of reloading the same crashing model on every launch.
        runCatching {
            kotlinx.coroutines.runBlocking {
                com.antivocale.app.data.CrashQuarantineCheck(preferencesManager, externalModelStore)
                    .check(this@BridgeApplication)
            }
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "Crash-quarantine check failed (marker cleared, no quarantine applied)", e)
        }
        // TASK-963: the repairer's selection capture runs FIRST, inside the
        // same blocking window, because the cleaner's reset is what erases
        // the user's selection of a wiped-but-repairable record. ORDERING IS
        // LOAD-BEARING: moving captureSelections() after cleanIfNeeded()
        // compiles and repairs fine, but the selection restore silently dies
        // (the capture would read the already-reset default). Only the two
        // preference reads need this window (TASK-899's startup lesson): the
        // dangling scan and the wiped-imports notification post run async
        // below, and the repair itself runs ONLY when the user taps Recover
        // (no automatic re-download of gigabyte payloads; maintainer
        // decision).
        runCatching {
            kotlinx.coroutines.runBlocking { externalImportRepairer.captureSelections() }
        }.onFailure { e ->
            // Its own containment: a capture failure must not also skip the
            // cleaner's TASK-342 reset below (the retired 'gemma4_gguf' id
            // has this cleaner as its ONLY reset site).
            android.util.Log.e("BridgeApplication", "External-import repair capture failed (will retry on next launch)", e)
        }
        // Also before syncAll: a persisted external backend id whose record is gone
        // (deleted through another path, files vanished, quarantined) must fall back
        // to the default backend, or every transcription request fails on an
        // unloadable id (TASK-342).
        runCatching {
            kotlinx.coroutines.runBlocking {
                com.antivocale.app.data.DanglingBackendCleaner(preferencesManager, externalModelStore).cleanIfNeeded()
            }
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "Dangling-backend cleanup failed (will retry on next launch)", e)
        }
        // TASK-1164 slice 2: the Cohere identity carry-over, the same
        // persisted-backend heal family as the cleaner above, at EVERY
        // start (two preference reads, plus a keyed-lane read and up to
        // three writes when an interim state is found). Same runBlocking
        // window and same failure contract: contained, logged, retried
        // next launch, never a crash (the pre-heal state still loads
        // through the slice-1 header-probe lane). Ordering: BEFORE the
        // launched share-target sync below, so the alias derives from the
        // healed keyed lane at THIS start.
        runCatching {
            kotlinx.coroutines.runBlocking {
                val healed = com.antivocale.app.data.CohereIdentityCarryOver(preferencesManager)
                    .carryOverIfNeeded()
                if (healed) {
                    android.util.Log.i("BridgeApplication",
                        "Cohere identity carry-over healed an interim state")
                }
            }
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "Cohere identity carry-over failed (will retry on next launch)", e)
        }
        // TASK-657 (GH #117): external dirs whose record was deleted in an earlier
        // run accumulate invisibly; reconcile the external root against the store's
        // records. Launched, not runBlocking: the delete can span GBs and must not
        // block cold start; contained so a sweep failure never crashes startup.
        // No import can be in flight when this sweep starts (the UI and
        // debug-SPI entries need a user, and the TASK-963 repairer JOINS
        // this job before its first download), so no in-flight dir needs
        // excluding. A future non-UI import entry point must do the same.
        val externalDirSweepJob = applicationScope.launch(Dispatchers.IO) {
            runCatching {
                com.antivocale.app.data.OrphanedExternalModelDirCleaner(externalModelStore) {
                    java.io.File(filesDir, com.antivocale.app.data.EXTERNAL_MODELS_DIR_NAME)
                }.cleanIfNeeded()
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "External-model dir sweep failed (will retry on next launch)", e)
            }
        }
        // TASK-963: the repairer joins that job before downloading anything
        // (handed over here because the singleton cannot reach the local).
        externalImportRepairer.onSweepLaunched(externalDirSweepJob)
        // TASK-963: the wiped-import scan and its notification, off the main
        // thread (the blocking window above owns only the preference capture;
        // the scan re-reads the store and stats one dir per record). The scan
        // result feeds only the notification: the repair re-derives the same
        // set at tap time, so no ordering against this launch matters. An
        // empty scan also retires the pending selection snapshot (nothing
        // dangling: a kept snapshot would re-apply a selection the user has
        // since replaced).
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                val wiped = externalImportRepairer.scanWipedImports()
                if (wiped.isNotEmpty()) {
                    com.antivocale.app.receiver.WipedImportRepairNotifications
                        .postWiped(this@BridgeApplication, wiped)
                } else {
                    externalImportRepairer.clearCapturedSelectionsIfIdle()
                }
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "Wiped-imports scan or notification failed", e)
            }
        }
        // TASK-1223: the retired-model notice scan, the same lane shape as
        // the wiped-imports scan above: scan at process start (a user with a
        // multi-GB retired install sees the offer without ever opening the
        // Models tab), post the family's one notice while a retired artifact
        // exists and no keep-or-free decision is recorded, all best-effort
        // (a scan failure must never break startup). The whole evaluation,
        // post policy and retire arm, lives in
        // RetiredModelNotice.evaluateStartupScan; a recorded choice is the
        // permanent anchor, a bare dismissal leaves the offer able to repost.
        applicationScope.launch(Dispatchers.IO) {
            runCatching {
                com.antivocale.app.receiver.RetiredModelNotice
                    .evaluateStartupScan(this@BridgeApplication, preferencesManager)
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "Retired-model notice scan failed", e)
            }
        }
        // GH #51: rows left QUEUED/PROCESSING by a process death can never complete
        // (START_NOT_STICKY restores nothing); fail them so they don't render as a
        // permanently in-flight queue. Runs at process start; the sweep is the
        // only closer of non-terminal rows and StartupSweepGate (TASK-899)
        // orders it against the first live row/run.
        // TASK-396: set BEFORE the sweep (it calls consumeLastCrashWasOOM)
        CrashReporter.filesDir = filesDir
        // TASK-430: annotate every crash report with the device's memory
        // profile, so OOM/kill reports arrive with their heap-class context.
        // Contained: a telemetry failure must not break startup.
        runCatching {
            CrashReporter.setMemoryInfo(
                MemoryReadings.memoryClassMb(this),
                MemoryReadings.totalRamBytes(this),
                MemoryReadings.isLowRamDevice(this))
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "Memory-info telemetry failed", e)
        }
        // TASK-899: only the crash-marker read stays synchronous here (a
        // bounded prefs read; the sweep below needs its verdict).
        val wasOOMCrash = runCatching {
            CrashReporter.consumeLastCrashWasOOM()
        }.onFailure { e ->
            android.util.Log.e("BridgeApplication", "OOM crash-marker read failed", e)
        }.getOrDefault(false)
        // TASK-899 (ANR audit HIGH-1): the sweep's full-table SQLite
        // (plus the process-first Room open, and the whole corruption
        // recovery on a sick disk) used to runBlocking the MAIN thread
        // here at every cold start. It now runs on the application
        // scope; StartupSweepGate preserves the ordering the
        // runBlocking used to guarantee by accident of position: the
        // transcription service's drain AND every queued-row insert
        // await the gate, so "non-terminal = orphaned" stays safe.
        applicationScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // TASK-684 (GH #109): the sweep grew a classifier. Rows a
            // process death orphaned still all close (the GH #51 guarantee:
            // nothing renders as in-flight forever), but a death the
            // heartbeat evidence proves was an OEM-freezer suspension now
            // gets the honest label, the re-run notification, and the
            // battery-exemption link, instead of the bare "Interrupted by
            // app restart" that blamed a restart that never happened.
            runCatching {
                com.antivocale.app.service.SuspendedRunRecovery
                    .closeInterruptedRuns(
                        this@BridgeApplication, logDao, sessionDao, wasOOMCrash,
                        // TASK-684: the user preference gates the generic
                        // class's summary notification (suspended always
                        // notifies). The one-shot getter reads DataStore
                        // directly, so the sweep never depends on cache
                        // coherence. Contained on its own: a DataStore
                        // failure must not abort the row-close sweep this
                        // runCatching guards (the GH #51 guarantee).
                        notifyGenericInterrupted =
                            runCatching { preferencesManager.getInterruptedRunNotifications() }
                                .getOrDefault(PreferencesManager.DEFAULT_INTERRUPTED_RUN_NOTIFICATIONS),
                    )
            }.onFailure { e ->
                android.util.Log.e("BridgeApplication", "Non-terminal log sweep failed", e)
            }
        }.also { com.antivocale.app.service.StartupSweepGate.arm(it) }
        // TASK-264: the share-target sync's DataStore reads + PackageManager IPCs must
        // not block the main thread at cold start, so it launches on the application
        // scope. Ordering (TASK-899): this chain's first step JOINS the
        // legacy migration launched above, so the registry is settled for the
        // sync itself. The dangling-backend cleaner further up still runs
        // BEFORE the migration completes on the one launch where the
        // migration does work; that is benign today only because the cleaner
        // ignores the unprefixed legacy 'custom-transducer' id (it acts on
        // 'external:' ids alone), NOT because the registry is settled; if
        // the cleaner ever validates the active id generally, it must join
        // the migration job first. Race: component enable/disable is
        // idempotent; a share intent racing this async sync resolves its
        // alias against the PREVIOUS sync's component state, which was
        // correct when the app last ran (component state persists in
        // PackageManager), and share-target state only changes when a model
        // is downloaded or deleted.
        // Explicit Default: preserves the pre-TASK-438 private scope's built-in
        // dispatcher; the shared scope carries none.
        // TASK-472b: silent-death telemetry OUTSIDE the launched sync, so an
        // OEM/LMK kill ending the process mid-sync still left its record.
        // TASK-1364: the RunHeartbeat evidence rides in read-only (this is
        // Application.onCreate, before any consumer could clear it), so each
        // death lands in the Crashlytics issue its liveness verdict owns.
        com.antivocale.app.util.NativeCrashDetector.reportUnreportedDeaths(
            this,
            heartbeatMs = com.antivocale.app.service.RunHeartbeat.read(this)?.timestampMs,
        )
        applicationScope.launch(Dispatchers.Default) {
            // TASK-899: the legacy migration (armed above) is the chain's
            // first step: the id must resolve to an external record before
            // the share sync reads the registry.
            legacyMigrationJob.join()
            // Launcher-alias heal BEFORE the shortcut refresh: a user coming
            // from a retired icon variant (TASK-473) has every alias disabled,
            // and the shortcuts must anchor to the healed, enabled Default.
            launcherIconManager.healIfNoAliasEnabled()
            // Ordered chain, TASK-738: the heal, the alias sync and the shortcut
            // refresh must land in this sequence, so the suspend form stays.
            shareTargetManager.syncAllNow()
            // Dynamic long-press share shortcuts (TASK-393): same startup slot,
            // after the alias sync so the components the shortcut intents launch
            // are already in their persisted state.
            shareShortcutManager.refresh()
        }
        migrateLanguagePreference()
        installGlobalExceptionHandler()
    }

    /**
     * Wraps the default uncaught exception handler so that every crash
     * is reported to Crashlytics before the process terminates.
     */
    private fun installGlobalExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            CrashReporter.report(throwable, "Uncaught exception on ${thread.name}")
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    /**
     * Migrates existing language preference from DataStore to the new Per-App Language API.
     * This only runs once for existing users; new users won't have anything to migrate.
     */
    private fun migrateLanguagePreference() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LANGUAGE_MIGRATED, false)) {
            return // Already migrated
        }

        runBlocking {
            val savedLanguage = preferencesManager.getLegacyLanguagePreference()
            if (savedLanguage != "system") {
                LocaleManager.setLocale(savedLanguage)
            }
        }

        prefs.edit().putBoolean(KEY_LANGUAGE_MIGRATED, true).apply()
    }
}
