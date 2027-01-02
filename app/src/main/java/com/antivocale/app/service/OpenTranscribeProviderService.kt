package com.antivocale.app.service

import android.app.Notification
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.antivocale.app.BuildConfig
import com.antivocale.app.R

import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.receiver.TaskerRequestReceiver
import com.antivocale.app.transcription.OpenTranscribeCapabilities
import com.antivocale.app.transcription.RequestOverrides
import com.antivocale.app.transcription.TranscriptionOrchestrator
import com.antivocale.app.util.AppNotificationChannel
import com.antivocale.app.util.CrashReporter
import com.antivocale.app.util.SharedAudioHandler
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.opentranscribe.api.ErrorType
import org.opentranscribe.api.ITranscriptionCallback
import org.opentranscribe.api.ITranscriptionService
import org.opentranscribe.api.ITranscriptionSession
import org.opentranscribe.api.ITranscriptionStream
import org.opentranscribe.api.StreamRequest
import org.opentranscribe.api.TranscriberCapabilities
import org.opentranscribe.api.TranscriptionError
import org.opentranscribe.api.TranscriptionRequest
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * TASK-785 (GH #144): Anti-Vocale as an Open Transcribe contract provider.
 * Contract clients (Forkgram and friends) discover the app by the intent
 * action, bind, and hand a recorded audio file; the text comes back on the
 * callback. The bound service promotes itself to foreground while a job
 * runs so long transcriptions keep the app's foreground-service execution
 * path (the InferenceService precedent), then drops foreground when the
 * queue drains. The client owns the result: no result notifications, no
 * clipboard, no auto-save from this surface (the orchestrator's own row
 * bookkeeping is shared with every caller, Tasker included).
 *
 * TASK-930 (2026-12-02): the v2 openStream arm exists (buffered form,
 * see openStreamArm); capabilities.streaming is true from this build,
 * which is the honest report because the contract defines the flag as
 * "whether openStream may be called at all", not as a real-time decoding
 * promise. v3's segment callback is emitted; v4's maxSegmentDurationMs is
 * present but ignored and v5's file-range fields are unimplemented, so
 * capabilities.contractVersion stays 3 (see OpenTranscribeCapabilities).
 *
 * Run serialization is the orchestrator's own lock (one engine, one run at
 * a time, across every execution site), so a second client request waits
 * there like an in-app one; this service brackets only the foreground
 * lifetime. Session.cancel cancels the job and the client receives
 * ErrorType.CANCELLED; a dead client binder cancels the job too (the
 * contract's crashed-client rule), because every callback delivery is a
 * guarded binder call whose failure is the death signal.
 */
@AndroidEntryPoint
class OpenTranscribeProviderService : Service() {

    @Inject lateinit var preferencesManager: PreferencesManager
    @Inject lateinit var orchestrator: TranscriptionOrchestrator
    @Inject lateinit var activeModelRepository: ActiveModelRepository
    @Inject lateinit var externalModelStore: ExternalModelStore

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + CrashReporter.handler)

    /** Jobs started but not finished; foreground drops when it reaches zero. */
    private val liveJobs = AtomicInteger(0)

    override fun onCreate() {
        super.onCreate()
        AppNotificationChannel.INFERENCE.create(this)
    }

    override fun onBind(intent: Intent?): IBinder? {
        // Defense in depth behind the component gate: a stale component
        // state (or a direct explicit-intent bind) must not reach the API.
        // The flow is cache-seeded, so this reads no disk.
        if (!gateOpen()) return null
        return binder
    }

    /** The consent gate, shared by the bind and every per-request re-check. */
    private fun gateOpen(): Boolean = runCatching {
        runBlocking { preferencesManager.openTranscribeEnabled.first() }
    }.getOrDefault(false)

    override fun onDestroy() {
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private val binder = object : ITranscriptionService.Stub() {

        override fun getCapabilities(): TranscriberCapabilities {
            // Synchronous read on the binder thread; every flow involved is
            // cache-seeded. The one disk arm is the TinyASR
            // installed-languages walk in readCapabilities: stats-only
            // probes, measured under a millisecond on the host JVM in every
            // install shape (TASK-1415; the phone itself was not measured).
            // Any surprise degrades instead of throwing across the binder.
            return runCatching {
                runBlocking { readCapabilities() }
            }.getOrDefault(degradedCapabilities())
        }

        override fun transcribe(
            audio: ParcelFileDescriptor?,
            request: TranscriptionRequest?,
            callback: ITranscriptionCallback?,
        ): ITranscriptionSession? {
            if (callback == null || audio == null || request == null) {
                runCatching { audio?.close() }
                return null
            }
            // Consent re-check on the same cache-seeded read onBind uses:
            // disabling the component does not unbind a client that bound
            // while the gate was open, so consent must hold per request,
            // not per binding.
            if (!gateOpen()) {
                deliverError(callback, ErrorType.UNEXPECTED, "The provider is disabled")
                runCatching { audio.close() }
                return null
            }
            // Binder.getCallingUid is only valid during this transaction.
            val callingPackage = callingPackageName()
            val taskId = "opentranscribe-${UUID.randomUUID()}"
            liveJobs.incrementAndGet()
            val job = serviceScope.launch {
                runJob(this, audio, request, callback, callingPackage, taskId)
            }
            if (job.isCancelled) {
                // The service was destroyed between bind and this call, so
                // the launch produced an already-dead coroutine: the body
                // never runs, and the terminal plus the liveJobs bracket
                // are ours to deliver here.
                liveJobs.decrementAndGet()
                deliverError(callback, ErrorType.CANCELLED, null)
            }
            return object : ITranscriptionSession.Stub() {
                override fun cancel() {
                    cancelClientRun(job, taskId)
                }
            }
        }

        override fun openStream(
            request: StreamRequest?,
            callback: ITranscriptionCallback?,
        ): ITranscriptionStream? = openStreamArm(request, callback)
    }

    private suspend fun readCapabilities(): TranscriberCapabilities {
        val active = activeModelRepository.activeModelFlow.first()
        val record = active.backendId
            .takeIf { it.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX) }
            ?.let { externalModelStore.byId(it.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX)) }
        val entry = if (record == null) BundledCatalog.byId(active.backendId) else null
        return OpenTranscribeCapabilities.derive(
            versionName = BuildConfig.VERSION_NAME,
            modelPath = active.modelPath,
            externalRecord = record,
            catalogEntry = entry,
            // TASK-1409 B1-fix (rule 7c): TinyASR declares the INSTALLED
            // packs' union (any of them is servable; the load resolves the
            // covering pack) and always detects; derive folds the empty
            // union itself (nothing installed keeps the variant shape). The
            // codes fold to BASE languages (the rule-1a vocabulary): the
            // raw engine spellings ("sr_latn", "zh-Hans") are not BCP-47 a
            // client can echo or render (code-review N2).
            installedLanguages = if (entry?.id == BuiltInBackendIds.TINYASR) {
                SherpaModelManager.tinyasrInstalledLanguages(this)
                    .map { com.antivocale.app.util.LanguageTags.comparisonBase(it) }
                    .toSet()
            } else {
                null
            },
        )
    }

    private fun degradedCapabilities(): TranscriberCapabilities = OpenTranscribeCapabilities.derive(
        versionName = BuildConfig.VERSION_NAME,
        modelPath = null,
        externalRecord = null,
        catalogEntry = null,
    )

    private suspend fun runJob(
        jobScope: CoroutineScope,
        audio: ParcelFileDescriptor,
        request: TranscriptionRequest,
        callback: ITranscriptionCallback,
        callingPackage: String?,
        taskId: String,
    ) {
        // The dead-client rule: the emitter's cancel is the DECISION SITE
        // (TASK-1074), so it cancels AND settles through the tracked
        // helper instead of a bare jobScope.cancel().
        val bridge = OpenTranscribeCallbackBridge(
            RemoteEmitter(callback) { cancelClientRun(jobScope.coroutineContext[Job], taskId) })
        val spoolFile = File(cacheDir, "$taskId${spoolExtension(request)}")
        // Every provider-initiated failure carries the same false/0 flags;
        // only the decode classification varies.
        fun fail(errorCode: String, message: String, decode: Boolean = false) {
            bridge.onError(taskId, errorCode, message,
                isShareRequest = false, isNoModelError = false, durationMs = 0,
                isMemoryFailure = false, isDecodeError = decode)
        }
        try {
            // Foreground promotion is best-effort: a client that bound from
            // the background can make startForeground throw (API 31+). The
            // bound job still runs, it only loses the foreground shield, so
            // the throw must not kill the request. Serialization is the
            // orchestrator's runMutex (one engine, one run at a time, every
            // execution site); liveJobs brackets only the foreground life.
            // TASK-1051: idempotent channel re-assert inside the best-effort
            // promotion (mid-lifetime-deletion kill class; InferenceService's
            // promoteToForeground owns the full rationale). No sibling pin
            // test: the promotion rides the binder-bound job, so the
            // discipline is pinned on the two testable services.
            runCatching {
                AppNotificationChannel.INFERENCE.create(this)
                startForeground(NOTIFICATION_ID, buildNotification())
            }
            // The TASK-432 pre-copy gate, the share path's rule: never fill
            // the target storage with a client's audio. A statSize of 0
            // means the size is unknown (a pipe): the gate stays open.
            val statSize = audio.statSize
            if (statSize > 0 && !SharedAudioHandler.hasFreeSpace(cacheDir.usableSpace, statSize)) {
                fail("OUT_OF_SPACE", "Not enough free storage to receive the audio")
                return
            }
            if (!spool(audio, spoolFile)) {
                // The descriptor could not be read (client died or handed
                // garbage): closest contract meaning.
                fail("SPOOL_FAILED", "Reading the audio failed", decode = true)
                return
            }
            orchestratedRun(
                jobScope = jobScope,
                spoolFile = spoolFile,
                languageOverride = languageOverride(request.languageHint),
                bridge = bridge,
                callingPackage = callingPackage,
                taskId = taskId,
            )
        } catch (e: CancellationException) {
            // The cancel terminal must fire no matter WHERE cancellation
            // lands: waiting on the engine lock, spooling, or mid-run.
            // orchestratedRun owns the pipeline region; this arm owns the
            // pre-pipeline one (promotion, space gate, spooling). The
            // bridge drops whichever lands second.
            // TASK-1074: no Room work here. The settle lives at the cancel
            // decision site (cancelClientRun), which joins the run first;
            // this catch keeps only the terminal delivery.
            bridge.deliverCancelled()
            throw e
        } catch (e: Exception) {
            // Review F2: the pre-pipeline region has no orchestrator
            // safety net below it (its catch-all lives inside
            // orchestratedRun, which the early returns never reach), so a
            // throw from the space gate or the spool would kill the job
            // with NO terminal and hang the client until its idle timeout.
            fail("UNEXPECTED", e.message ?: e.javaClass.simpleName)
        } finally {
            // The binder handed us OUR dup of the descriptor; the client's
            // close cannot reach it, so the request settles with ours
            // closed (one fd per request, never leaked to finalization).
            runCatching { audio.close() }
            // Review F1: the early returns (OUT_OF_SPACE, SPOOL_FAILED)
            // skip orchestratedRun, whose finally owns the delete, so the
            // pre-pipeline region must clean its own partial spool. The
            // delete is idempotent across both owners.
            runCatching { spoolFile.delete() }
            if (liveJobs.decrementAndGet() == 0) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        }
    }

    /**
     * TASK-930: the pipeline tail shared by the files arm and the stream
     * arm: the spool exists, the terminal contract and the History row
     * bookkeeping are identical from here on. Owns the spool delete (the
     * stream arm deletes again in its own finally, idempotent) and the
     * cancel/unexpected terminals of the pipeline region.
     */
    private suspend fun orchestratedRun(
        jobScope: CoroutineScope,
        spoolFile: File,
        languageOverride: String?,
        bridge: OpenTranscribeCallbackBridge,
        callingPackage: String?,
        taskId: String,
    ) {
        try {
            // The API run gets a History row like a Tasker run (source and
            // calling package land on it); the orchestrator's run-terminal
            // cleanup no longer depends on the row existing.
            // TASK-899: the sweep gate is awaited inside logQueued.
            orchestrator.logQueued(
                taskId = taskId,
                requestType = TaskerRequestReceiver.REQUEST_TYPE_AUDIO,
                filePath = spoolFile.absolutePath,
                sourcePackageName = callingPackage,
            )
            orchestrator.processRequest(
                taskId = taskId,
                requestType = TaskerRequestReceiver.REQUEST_TYPE_AUDIO,
                filePath = spoolFile.absolutePath,
                overrides = RequestOverrides(
                    source = SOURCE_OPENTRANSCRIBE,
                    sourcePackage = callingPackage,
                    languageOverride = languageOverride,
                ),
                queuePosition = 1,
                queueTotal = 1,
                context = applicationContext,
                cacheDir = cacheDir,
                listener = bridge,
                coroutineScope = jobScope,
            )
        } catch (e: CancellationException) {
            // TASK-1074: no Room work in the cancelled coroutine; the
            // client-cancel settle runs at the cancel decision site
            // (cancelClientRun), which joins the run first. A scope
            // teardown lands here too and settles nothing: the spool dies
            // with the process anyway, the same recovery shape as before.
            // 1074 review: a CHILD's cancellation can also escape here
            // while THIS job is still active; then no decision site runs
            // and the row would sit PROCESSING forever, so a live context
            // closes it directly (the row exists from logQueued above).
            if (currentCoroutineContext().isActive) {
                runCatching { orchestrator.abandonRun(taskId, "Cancelled", 0) }
            }
            bridge.deliverCancelled()
            throw e
        } catch (e: Exception) {
            // Safety net for the exactly-one-terminal guarantee: any
            // unexpected throw between spool and the orchestrator's own
            // error delivery ends here instead of hanging the client until
            // its idle timeout; the bridge drops this when a terminal
            // already fired. The row is failed the same way, so no
            // eternally-processing opentranscribe row outlives the throw.
            // TASK-1074: this catch runs in a LIVE scope (no cancellation
            // occurred), so the close is the direct abandonRun entry point.
            bridge.onError(taskId, "UNEXPECTED", e.message ?: e.javaClass.simpleName,
                isShareRequest = false, isNoModelError = false, durationMs = 0,
                isMemoryFailure = false, isDecodeError = false)
            runCatching { orchestrator.abandonRun(taskId, e.message ?: e.javaClass.simpleName, 0) }
        } finally {
            runCatching { spoolFile.delete() }
        }
    }

    /** Clients speak BCP-47 ("en-US"); the language policy's vocabulary is
     *  a bare 639-1 code, so the primary subtag is the pin and anything
     *  that normalizes to blank falls back to the untouched auto default. */
    private fun languageOverride(hint: String?): String? = hint
        ?.substringBefore('-')
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotBlank() }

    /**
     * TASK-930: the CONTRACT.md v2 "Live audio" arm, buffered form. The
     * client writes 16-bit LE PCM through the returned stream; reception
     * spools it into a disk-backed WAV (backpressure is disk I/O; one
     * write buffer resident regardless of stream length), and endOfStream
     * hands the finalized file to the SAME orchestrator pipeline the files
     * arm uses, so decode, progress, segments, refinement and the
     * exactly-one-terminal guarantee are one code path. Downmix and the
     * 0-means-default rate/channels handling live in the spooler; the
     * bound is the spooler's own MAX_SPOOL_SECONDS at the stream's rate
     * and channel count. Real-time interim decoding against a streaming
     * backend is deliberately NOT this spike: the orchestrator's runMutex
     * owns the engine exclusively, so a live feed would race it; the
     * contract's per-utterance progress still flows during the final
     * processing pass (the bridge accumulates onInterimResult).
     */
    private fun openStreamArm(
        request: StreamRequest?,
        callback: ITranscriptionCallback?,
    ): ITranscriptionStream? {
        if (callback == null || request == null) return null
        if (!gateOpen()) {
            deliverError(callback, ErrorType.UNEXPECTED, "The provider is disabled")
            return null
        }
        val callingPackage = callingPackageName()
        val taskId = "opentranscribe-stream-${UUID.randomUUID()}"
        val spoolFile = File(cacheDir, "$taskId.wav")
        // The bound uses the spooler companion's defaults: ONE source of
        // truth for the "0 means default" rule (/simplify F-SIM3).
        val maxPcmBytes = OpenTranscribePcmSpooler.maxPcmBytes(
            if (request.sampleRate <= 0) OpenTranscribePcmSpooler.DEFAULT_SAMPLE_RATE else request.sampleRate,
            if (request.channels <= 0) OpenTranscribePcmSpooler.DEFAULT_CHANNELS else request.channels,
            OpenTranscribePcmSpooler.MAX_SPOOL_SECONDS,
        )
        val jobRef = java.util.concurrent.atomic.AtomicReference<Job?>(null)
        val session = OpenTranscribeStreamSession(
            target = spoolFile,
            sampleRateHz = request.sampleRate,
            channelCount = request.channels,
            maxPcmBytes = maxPcmBytes,
            // The dead-client rule: a dead callback binder cancels the job,
            // and a dead job refuses further writes with ISE.
            writeGate = { jobRef.get()?.isActive != false },
        )
        // The dead-client rule: the emitter's cancel is the DECISION SITE
        // (TASK-1074), so it cancels AND settles through the tracked
        // helper instead of a bare jobRef cancel.
        val bridge = OpenTranscribeCallbackBridge(
            RemoteEmitter(callback) { cancelClientRun(jobRef.get(), taskId) })
        liveJobs.incrementAndGet()
        val job = serviceScope.launch {
            try {
                runCatching {
                    AppNotificationChannel.INFERENCE.create(this@OpenTranscribeProviderService)
                    startForeground(NOTIFICATION_ID, buildNotification())
                }
                if (session.awaitFinish(SILENT_CLIENT_TIMEOUT_MS) != true) {
                    // The client cancelled, or went silent past the idle
                    // bound (review F5): the CANCELLED terminal, the row
                    // failed, no pipeline run on a stream that will never
                    // finish. This IS the cancel decision site and the
                    // scope is live (no pipeline job to join), so the
                    // settle runs here directly (TASK-1074).
                    bridge.deliverCancelled()
                    runCatching { orchestrator.settleUserCancel(taskId, "Cancelled by the client", 0) }
                } else {
                    orchestratedRun(
                        jobScope = this,
                        spoolFile = spoolFile,
                        languageOverride = languageOverride(request.languageHint),
                        bridge = bridge,
                        callingPackage = callingPackage,
                        taskId = taskId,
                    )
                }
            } catch (e: CancellationException) {
                // Service teardown or the dead-client rule landing while
                // awaiting the finish: the guarded delivery makes a
                // CANCELLED attempt to a dead binder a harmless no-op.
                // TASK-1074: no Room work in the cancelled coroutine; the
                // dead-client settle rides cancelClientRun, a scope
                // teardown settles nothing (no row exists yet: the
                // pipeline never ran).
                bridge.deliverCancelled()
                throw e
            } finally {
                runCatching { spoolFile.delete() }
                if (liveJobs.decrementAndGet() == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
            }
        }
        jobRef.set(job)
        if (job.isCancelled) {
            // Same destroyed-between-bind-and-launch window as the files
            // arm: the coroutine body never runs, the bracket and the
            // terminal are ours here.
            liveJobs.decrementAndGet()
            deliverError(callback, ErrorType.CANCELLED, null)
            runCatching { spoolFile.delete() }
        }
        return object : ITranscriptionStream.Stub() {
            override fun write(pcm: ByteArray?, length: Int) {
                if (pcm == null) return
                session.write(pcm, length)
            }

            override fun endOfStream() {
                // Marks ended, finalizes the WAV header, wakes the job to
                // run the pipeline; a repeat or a post-cancel call is a
                // no-op inside the session.
                session.endOfStream()
            }

            override fun cancel() {
                // The session refuses further writes and wakes the job,
                // which delivers CANCELLED. A no-op session cancel (the
                // stream is already past endOfStream) must still abort the
                // multi-minute processing pass, so the job itself is
                // cancelled too and orchestratedRun's cancellation path
                // delivers the terminal (review F4).
                session.cancel()
                // TASK-1074: the decision site cancels AND settles (join
                // first, so the settle never races the pipeline's writes).
                cancelClientRun(jobRef.get(), taskId)
            }
        }
    }

    /**
     * A direct terminal delivery outside the job lifecycle (the disabled
     * refusal, the dead-scope case): NOT used by the bridge's transport,
     * whose guarded delivery must see the binder failure to detect a dead
     * client; swallowing the exception here would hide exactly that.
     */
    private fun deliverError(callback: ITranscriptionCallback, type: Byte, message: String?) {
        runCatching {
            val error = TranscriptionError()
            error.type = type
            error.message = message
            callback.onTranscriptionError(error)
        }
    }

    /**
     * Copies the client's descriptor into our cache. The streams are not
     * closed here: the authoritative close is the PFD's, in runJob's
     * finally (the binder handed us OUR dup; the client's close cannot
     * reach it).
     */
    private fun spool(audio: ParcelFileDescriptor, target: File): Boolean {
        val input = FileInputStream(audio.fileDescriptor)
        val output = FileOutputStream(target)
        return try {
            input.copyTo(output, SPOOL_BUFFER_BYTES)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Spooling the client audio failed", e)
            false
        } finally {
            runCatching { output.close() }
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, AppNotificationChannel.INFERENCE.id)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.opentranscribe_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .build()

    private fun callingPackageName(): String? = runCatching {
        packageManager.getPackagesForUid(Binder.getCallingUid())?.firstOrNull()
    }.getOrNull()

    /**
     * TASK-1074: the Open Transcribe CLIENT-cancel settle. The cancel
     * decision sites (the binder Stub.cancel, the dead-binder RemoteEmitter,
     * the stream cancel) cancel the run's job; this helper does the settle
     * from the provider's live scope AFTER cancelAndJoin, so the row close
     * no longer runs inside the cancelled coroutine (the pre-TASK-1074 bug:
     * an unmarked catch in the cancelled job, whose Room write was swallowed
     * and left the row PROCESSING on a deleted spool, TASK-1073). The origin
     * is session-ineligible, so no session is touched; the settle's
     * NonCancellable covers an onDestroy racing the join. Idempotent: repeat
     * cancel() calls land second settles whose row close is a no-op on the
     * already-terminal row.
     */
    private fun cancelClientRun(job: Job?, taskId: String) {
        serviceScope.launch {
            // The join stays cancellable (1074 review): a wedged run must
            // not pin the service teardown inside NonCancellable; a scope
            // cancel mid-join leaves the row to the cold-start sweep.
            job?.cancelAndJoin()
            withContext(NonCancellable) {
                runCatching { orchestrator.settleUserCancel(taskId, "Cancelled by the client", 0) }
            }
        }
    }

    private fun spoolExtension(request: TranscriptionRequest): String {
        // SharedAudioHandler owns the audio-format vocabulary (MimeMap plus
        // the manual table, parameter stripping, generic-"bin" rejection);
        // a private second table here would drift from the share path.
        val ext = SharedAudioHandler.resolveAudioExtension(request.mimeType, request.fileName)
        return ".${ext ?: "bin"}"
    }

    /**
     * The transport half of the bridge: every delivery is a guarded binder
     * call; a failure means the client died, and the contract's rule is to
     * stop the work, so the job is cancelled.
     */
    private class RemoteEmitter(
        private val callback: ITranscriptionCallback,
        private val onDeadClient: () -> Unit,
    ) : OpenTranscribeEmitter {

        override fun onProgress(text: String) {
            guarded { callback.onTranscriptionProgress(text) }
        }

        override fun onSegment(startMs: Long, endMs: Long, text: String) {
            guarded { callback.onTranscriptionSegment(startMs, endMs, text) }
        }

        override fun onResult(text: String) {
            guarded { callback.onTranscriptionResult(text) }
        }

        override fun onError(type: Byte, message: String?) {
            guarded {
                val error = TranscriptionError()
                error.type = type
                error.message = message
                callback.onTranscriptionError(error)
            }
        }

        private fun guarded(delivery: () -> Unit) {
            if (runCatching(delivery).isFailure) onDeadClient()
        }
    }

    companion object {
        private const val TAG = "OpenTranscribeProvider"

        /**
         * Reserved-range contract (see ResultNotificationFactory's base
         * table): the provider's foreground notification, next free fixed
         * id under 3000 after the 1009 model-switch confirmation.
         */
        const val NOTIFICATION_ID = 1011

        /** The API's source label for rows and logs; never "share", so no share UX applies.
         *  TASK-1037: internal so the session-eligibility gate (the
         *  orchestrator) excludes this origin by the same token, not a copy. */
        internal const val SOURCE_OPENTRANSCRIBE = "opentranscribe"

        private const val SPOOL_BUFFER_BYTES = 64 * 1024

        /**
         * Review F5: the openStream job's INACTIVITY bound, not a total
         * deadline (every write resets it). A recorder writes continuously,
         * and even a VAD-gated client pauses minutes at most between
         * utterances; a client that binds and then goes silent this long
         * without a finish is treated as gone, and the foreground
         * notification plus liveJobs release instead of pinning forever.
         */
        private const val SILENT_CLIENT_TIMEOUT_MS = 5 * 60 * 1000L
    }
}
