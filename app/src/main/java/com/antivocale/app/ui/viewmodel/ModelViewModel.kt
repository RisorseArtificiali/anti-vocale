package com.antivocale.app.ui.viewmodel

import android.content.Context
import android.util.Log
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.antivocale.app.data.ActiveModelRepository
import com.antivocale.app.data.AmbiguousSherpaSubtreeException
import com.antivocale.app.data.ModelBundleCodec
import com.antivocale.app.data.ModelBundleTransfer
import com.antivocale.app.data.HuggingFaceTokenManager
import com.antivocale.app.BuildConfig
import com.antivocale.app.data.ModelDownloader
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.data.ShareShortcutManager
import com.antivocale.app.data.ShareTargetManager
import com.antivocale.app.data.ExternalModelDeleter
import com.antivocale.app.data.ExternalImportRepairer
import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelImporter
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.testing.ExternalImportSpiBridge
import com.antivocale.app.data.ExternalCatalog
import com.antivocale.app.data.ExternalCatalogRepository
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.ExternalModelRecordsProvider
import com.antivocale.app.data.LinkedCatalogRef
import com.antivocale.app.data.LitertLmFile
import com.antivocale.app.data.LitertLmUrlImporter
import com.antivocale.app.data.ModelFamily
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.CatalogModelInfo
import com.antivocale.app.transcription.ModelFamilySupport
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.CatalogVariantUi
import com.antivocale.app.transcription.CohereVariantLanguages
import com.antivocale.app.transcription.standaloneVariantTitle
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.ModelFamilyDetector
import com.antivocale.app.transcription.SherpaModelDownloader
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.SilentModelDemoter
import com.antivocale.app.transcription.ModelActivator
import com.antivocale.app.transcription.ModelDirIntegrity
import com.antivocale.app.transcription.cleanOrphanedModelDirs
import com.antivocale.app.R
import com.antivocale.app.ui.components.RevisionNoticeUi
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.catalog.CatalogVariant
import com.antivocale.app.data.download.CatalogModelValidator
import com.antivocale.app.data.download.DownloadConfig
import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.data.download.RevisionAcceptanceStore
import com.antivocale.app.data.download.RevisionProbe
import com.antivocale.app.data.download.RevisionProbeClient
import com.antivocale.app.data.download.RevisionProbeResult
import com.antivocale.app.data.download.ResumeDownloadHelper
import com.antivocale.app.manager.LlmManager
import com.antivocale.app.receiver.WipedImportRepairReceiver
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.service.WipedImportRepairService
import com.antivocale.app.transcription.TranscriptionBackendManager
import com.antivocale.app.util.DeviceCompatibility
import com.antivocale.app.util.formatFileSize
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

/** TASK-965: the external cards' combined state (see
 * [ModelViewModel.externalModelState]); one emission carries both. */
data class ExternalModelsState(
    val records: List<ExternalModelRecord> = emptyList(),
    val wipedIds: Set<String> = emptySet(),
    /** TASK-1023: the display names of the records the recover-or-forget
     *  machinery sees (the notification's own predicate, the pure
     *  [ExternalImportRepairer.isRecoverCandidate] plus the dir stat): the
     *  recovery banner's list, count derived as size. Deliberately narrower
     *  than [wipedIds], which also carries folder imports and dead-marked
     *  records for their per-card lines. */
    val recoverableNames: List<String> = emptyList(),
)

/**
 * TASK-1159: the ONE derivation behind [ModelViewModel.externalModelState]
 * and the debug readback (op=models_state): records become the wiped-id set
 * and the recover-or-forget names in a single pass, one loadability stat per
 * record. The names apply the repairer's PURE candidate predicate, never
 * the public scan whose dead-set pruning WRITE does not belong in a
 * derivation (the externalModelState KDoc contract, moved here with the
 * body). [isLoadable] is the caller's own store predicate so this stays a
 * pure function of its inputs.
 */
internal fun deriveExternalModelsState(
    records: List<ExternalModelRecord>,
    deadSources: Set<String>,
    isLoadable: (ExternalModelRecord) -> Boolean,
): ExternalModelsState {
    val wiped = mutableSetOf<String>()
    val recoverableNames = mutableListOf<String>()
    for (record in records) {
        if (isLoadable(record)) continue
        if (!record.quarantined) wiped += record.id
        if (ExternalImportRepairer.isRecoverCandidate(record, deadSources)) {
            recoverableNames += record.displayName
        }
    }
    return ExternalModelsState(
        records = records,
        wipedIds = wiped,
        recoverableNames = recoverableNames,
    )
}

@HiltViewModel
class ModelViewModel @Inject constructor(
    private val preferencesManager: PreferencesManager,
    private val activeModelRepository: ActiveModelRepository,
    private val tokenManager: HuggingFaceTokenManager,
    private val backendManager: TranscriptionBackendManager,
    private val llmManager: LlmManager,
    private val shareTargetManager: ShareTargetManager,
    private val shareShortcutManager: ShareShortcutManager,
    @ApplicationContext private val ctx: Context,
    private val backendRegistry: BackendRegistry,
    private val externalModelStore: ExternalModelStore,
    // TASK-974: the shared delete semantics this class used to inline. The
    // default wires the SAME store+preferences pair so manual construction
    // (the view-model tests) needs no explicit argument; Hilt ignores
    // defaults and injects the AppModule singleton.
    private val externalModelDeleter: ExternalModelDeleter =
        ExternalModelDeleter(externalModelStore, preferencesManager),
    // TASK-801: the hot valid-records snapshot the registry already keeps
    // fresh; collecting it here adds no second decode of the records
    // preference and survives ViewModel re-creation for free.
    private val recordsProvider: ExternalModelRecordsProvider,
    private val externalModelImporter: ExternalModelImportOperations,
    private val litertLmUrlImporter: LitertLmUrlImporter,
    private val externalCatalogRepository: ExternalCatalogRepository,
    // TASK-675: the silent-model demotion seam (auto-selection skip, clear on
    // manual selection, the demoted set for the Model tab's honest line).
    private val silentModelDemoter: SilentModelDemoter,
    private val modelActivator: ModelActivator,
    // Process-lifetime scope for share-alias sync work (code review 2026-09-03):
    // on viewModelScope, a ViewModel clear mid-sync (DataStore reads + PackageManager
    // IPCs) killed the enablement and the affected model stayed MISSING from
    // share sheets until the next cold start. The application scope survives.
    @ApplicationScope private val applicationScope: CoroutineScope,
    // TASK-1012: the biasing supplement pass fires at external-import
    // completion (parity with the built-in download hook). Default-null so
    // the view-model tests construct without it; Hilt ignores defaults.
    private val biasingVocabSupplement: com.antivocale.app.data.download.BiasingVocabSupplement? = null,
    // TASK-1159: the Models tab's process-lifetime surface state (today the
    // device-fit chip selection). Defaulted at the END of the parameter list
    // so the existing manual test constructions stay unchanged; Hilt
    // ignores the default and injects the singleton.
    private val modelsSurfaceState: ModelsSurfaceState = ModelsSurfaceState(),
    // TASK-1346: the revision notices' storage, lifted out of the
    // ViewModel-private field so the debug SPI's plant op writes the SAME
    // state the gesture writes (the ModelsSurfaceState precedent: a
    // receiver cannot inject an activity-scoped HiltViewModel). Defaulted
    // so the manual test constructions stay unchanged; Hilt ignores the
    // default and injects the singleton.
    private val revisionNoticesState: RevisionNoticesState = RevisionNoticesState(),
    // TASK-1226 slice 3: the revision probe's executor seam. Defaulted LAST
    // so the existing manual test constructions stay unchanged; Hilt
    // ignores the default and injects the AppModule-provided singleton
    // (shared OkHttp pool and timeouts).
    private val revisionProbeClient: RevisionProbeClient = RevisionProbeClient(),
) : ViewModel() {

    // ==================== TASK-1226 slice 3: revision notices ====================

    /**
     * The probe verdicts the Models tab renders, keyed "$entryId/$variantName",
     * exposed from [RevisionNoticesState.notices], the ONE storage (written
     * by [checkCatalogRevisions], the update state machine, and the debug
     * SPI's TASK-1346 plant; see the holder's KDoc for why the storage is
     * process-lifetime). MEMORY-ONLY by contract (the slice-2 handoff: no
     * persisted trace of the probing; after a process restart the indicator
     * is gone until the user taps the gesture again); the acceptance
     * BASELINE (what keeps loading) lives in [RevisionAcceptanceStore],
     * never here.
     */
    val revisionNotices: StateFlow<Map<String, RevisionNoticeUi>> =
        revisionNoticesState.notices.asStateFlow()

    /** True while the gesture's sweep is in flight (drives the row's spinner). */
    private val _checkingUpdates = MutableStateFlow(false)
    val checkingUpdates: StateFlow<Boolean> = _checkingUpdates.asStateFlow()

    /**
     * TASK-1226 slice 3 (AC#4, ACCETTARE): the ONE probe trigger, the
     * explicit user gesture on the Models tab. Never at startup, never in
     * the background, never from a collector or init (the privacy
     * contract; RevisionProbeWiringTest pins the call sites by source
     * scan). For every INSTALLED, non-deprecated, not-downloading variant:
     * one HEAD per PINNED file against the branch url, with the acceptable
     * shas derived through the load gates' own composition
     * ([ModelDirIntegrity.healedAcceptablePinSets]), so the probe can
     * never offer what a gate would reject or hide what a gate accepts.
     * Gated repos short-circuit to silent Unknown with NO request (the
     * catalog's requiresAuth flag; no 401 round trip). Network failures
     * are silent Unknown (decision D8). The notice map is REBUILT each
     * gesture, so a stale offer drops. TASK-1352: a variant whose
     * transfer is in flight (the service signal, or the same-ViewModel
     * slot marker for the pre-claim window) is neither probed (never
     * read mid-swap) nor dropped: its existing InProgress notice is
     * CARRIED into the fresh map, so a ViewModel rebuilt mid-update
     * survives its first sweep with the update still showing. A stale
     * InProgress whose transfer is gone still drops: the carry requires
     * a live transfer, so the wedge heals at the first sweep in any
     * ViewModel instead of only at process death.
     */
    fun checkCatalogRevisions() {
        if (_checkingUpdates.value) return
        _checkingUpdates.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                RevisionAcceptanceStore.init(ctx.filesDir)
                val fresh = mutableMapOf<String, RevisionNoticeUi>()
                val carried = ArrayList<Pair<String, String>>()  // (entryId, variantName)
                for (entry in BundledCatalog.entries()) {
                    val storage = File(ctx.filesDir, entry.storageDir ?: entry.id)
                    for (variant in entry.variants) {
                        if (variant.deprecated || variant.dirName.isEmpty()) continue
                        if (!File(storage, variant.dirName).isDirectory) continue
                        val vkey = RevisionNoticeUi.key(entry.id, variant.name)
                        if (liveTransferSignal(entry.id, variant.name)) {
                            // The transfer owns this variant and its notice:
                            // carry the InProgress, never re-probe mid-swap.
                            (revisionNoticesState.notices.value[vkey]
                                    as? RevisionNoticeUi.InProgress)?.let {
                                fresh[vkey] = it
                                carried += entry.id to variant.name
                            }
                            continue
                        }
                        if (variant.requiresAuth) continue  // Unknown without a request
                        val verdict = probeVariant(variant)
                        if (verdict != null) {
                            fresh[vkey] = verdict
                        }
                    }
                }
                // TASK-1352 review gate: the carry's liveness holds at
                // COMMIT time too. The probes can take seconds; an update
                // that reached its terminal arm while the sweep was walking
                // the other variants must not re-enter the map (the
                // assignment would resurrect the InProgress the terminal
                // arm just removed, or hide its Failed follow-up, until
                // the next gesture).
                for ((carriedEntry, carriedVariant) in carried) {
                    if (!liveTransferSignal(carriedEntry, carriedVariant)) {
                        fresh.remove(RevisionNoticeUi.key(carriedEntry, carriedVariant))
                    }
                }
                revisionNoticesState.notices.value = fresh
            } finally {
                _checkingUpdates.value = false
            }
        }
    }

    /** One variant's probe: Available when any pinned file drifted, else null. */
    private suspend fun probeVariant(
        variant: com.antivocale.app.data.catalog.CatalogVariant,
    ): RevisionNoticeUi? {
        val pinSets = ModelDirIntegrity.healedAcceptablePinSets(variant)
        val drifted = LinkedHashMap<String, RevisionNoticeUi.Drift>()
        var sizeBytes: Long? = 0L
        for (file in variant.files) {
            val acceptable = pinSets[file.name] ?: continue  // unpinned: not comparable
            val branchUrl = RevisionProbe.branchUrlFor(variant, file) ?: continue
            val metadata = revisionProbeClient.fetchMetadata(branchUrl) ?: continue  // Unknown
            when (val verdict = RevisionProbe.evaluate(metadata, acceptable)) {
                is RevisionProbeResult.NewRevision -> {
                    drifted[file.name] = RevisionNoticeUi.Drift(verdict.contentId, verdict.sizeBytes)
                    val known = verdict.sizeBytes ?: file.size
                    sizeBytes = if (known == null) null else sizeBytes?.plus(known)
                }
                RevisionProbeResult.Unchanged -> {}
                RevisionProbeResult.Unknown -> {}
            }
        }
        if (drifted.isEmpty()) return null
        return RevisionNoticeUi.Available(drifted, sizeBytes)
    }

    /**
     * The Aggiorna tap. Writes the acceptance records FIRST (D14: a hard
     * kill after the swap must find them on disk), then marks the update
     * in flight (the InProgress notice in the shared holder, which the
     * gesture sweep carries while the transfer is live) and dispatches
     * the service intent carrying the probe-asserted shas. Refused while
     * a download of the same variant runs (the service job key is
     * shared; a dispatch would cancel the fresh download mid-flight).
     */
    fun startRevisionUpdate(entryId: String, variantName: String) {
        val key = RevisionNoticeUi.key(entryId, variantName)
        // The offer AND the failed notice both carry the tap's payload:
        // Riprova re-enters through this same function (F1: a Failed-only
        // cast made the retry button a silent no-op).
        val (drifted, sizeBytes) = when (val n = revisionNoticesState.notices.value[key]) {
            is RevisionNoticeUi.Available -> n.drifted to n.sizeBytes
            is RevisionNoticeUi.Failed -> n.drifted to n.sizeBytes
            else -> return
        }
        // A Failed notice born with no drift (the recreation arm builds it
        // from a missing InProgress entry) must not dispatch: the empty
        // extras payload is malformed at the service and would only land
        // back in the same Failed notice, a dead-end retry loop.
        if (drifted.isEmpty()) return
        val entry = BundledCatalog.byId(entryId) ?: return
        val variant = entry.variant(variantName) ?: return
        if (_catalogStates.value[entryId]?.variantDownloadStates
                ?.get(variantName)?.isDownloading == true) return
        // F2 (TASK-1352 shape): the double-tap guard is the notice read
        // above (a re-tap sees InProgress and returns) together with the
        // SYNCHRONOUS notice and slot writes below, which land in the same
        // Main block before any IO: a second tap during the record
        // persists cannot interleave them, so it still dispatches nothing
        // (the service restart's cancel of job A deleting the just-written
        // records while job B downloads is the TASK-1222 loop; the
        // exactly-once test pins it).
        revisionNoticesState.notices.update {
            it + (key to RevisionNoticeUi.InProgress(drifted, sizeBytes))
        }
        updateEntry(entryId) {
            it.copy(
                variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                    VariantDownloadState(
                        downloadState = DownloadState.Connecting(""),
                        downloadProgress = 0f,
                        isDownloading = true,
                        errorMessage = null,
                        partialDownload = null)
                })
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                RevisionAcceptanceStore.init(ctx.filesDir)
                // F4: the staging twin exists BEFORE the records persist,
                // so a kill in between always leaves a twin for the startup
                // recovery to prune against (the records-imply-a-twin
                // invariant; without it, rows written before any staging
                // byte outlived every sweep).
                val storage = File(ctx.filesDir, entry.storageDir ?: entry.id)
                File(storage, com.antivocale.app.data.download.UpdateDirNames
                    .stagingName(variant.dirName)).mkdirs()
                drifted.forEach { (name, drift) ->
                    RevisionAcceptanceStore.record(variant.dirName, name, drift.sha256)
                }
                val intent = ExtractionService.revisionUpdateIntent(
                    ctx, entryId, variantName,
                    drifted = drifted.mapValues { it.value.sha256 },
                    remoteSizes = drifted.mapValues { it.value.remoteSize })
                ContextCompat.startForegroundService(ctx, intent)
            }.onFailure { e ->
                Log.w(TAG, "revision-update dispatch failed for $key", e)
                revisionNoticesState.notices.update {
                    it + (key to RevisionNoticeUi.Failed(drifted, sizeBytes, e.message))
                }
                // TASK-1352: the tap's synchronous slot write must not
                // outlive a dispatch that never reached the service; the
                // transfer guard and the card would both read a download
                // that is not running until process death.
                updateEntry(entryId) {
                    it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(isDownloading = false)
                    })
                }
            }
        }
    }

    /**
     * The "keep the current revision" dismissal on a Failed notice: closes
     * the notice and re-removes the records (idempotent belt-and-braces;
     * the failure arm already removed them).
     */
    fun keepCurrentRevision(entryId: String, variantName: String) {
        val key = RevisionNoticeUi.key(entryId, variantName)
        // Captured BEFORE the async launch (finishRevisionUpdate's own
        // rule): a concurrent gesture sweep could otherwise swap the
        // notice between the tap and the IO body's read.
        val drifted = when (val n = revisionNoticesState.notices.value[key]) {
            is RevisionNoticeUi.Failed -> n.drifted
            is RevisionNoticeUi.Available -> n.drifted
            else -> emptyMap()
        }
        viewModelScope.launch(Dispatchers.IO) {
            removeRevisionRecords(entryId, variantName, drifted)
            revisionNoticesState.notices.update { it - key }
        }
    }

    /** P3: removes exactly the rows a failed/cancelled update's tap wrote. */
    private fun removeRevisionRecords(
        entryId: String,
        variantName: String,
        drifted: Map<String, RevisionNoticeUi.Drift>,
    ) {
        val dirName = BundledCatalog.byId(entryId)?.variant(variantName)?.dirName ?: return
        RevisionAcceptanceStore.init(ctx.filesDir)
        drifted.forEach { (name, drift) ->
            RevisionAcceptanceStore.remove(dirName, name, drift.sha256)
        }
    }

    /**
     * TASK-1345, narrowed by TASK-1356: a deleted variant leaves no
     * acceptance rows BEHIND ITS BYTES (a stale row would sit in the load
     * gate's accepted set and hide a re-offer from the probe baseline
     * after a re-download). Every delete arm spells the invariant through
     * this one discriminator: the rows clear only when the live disk no
     * longer holds bytes they describe, read at the arm's END OF WRITE
     * ORDERING (after the reclaim, after the twin sweep), never before
     * it. A surviving byte keeps its rows: the locked file a delete could
     * not remove, or a saved-path copy the reclaim failed on, still
     * answers the load gate's accepted set, and clearing rows whose bytes
     * ARE live is the NON ROMPERE class (a completed update keeps
     * loading, TASK-1226 slice 3). The check reads the live layouts and
     * the validating saved path only, never the linked records: a record
     * vouching presence over externally wiped bytes is exactly the shape
     * this guard exists to answer.
     */
    private suspend fun clearRevisionAcceptanceRowsWhenBytesGone(
        context: Context,
        entryId: String,
        variantName: String,
        savedPath: String? = null,
    ) {
        RevisionAcceptanceStore.init(context.filesDir)
        val entry = BundledCatalog.byId(entryId) ?: return
        val variant = entry.variant(variantName) ?: return
        if (variantBytesLive(context, entry, variant, savedPath)) return
        RevisionAcceptanceStore.removeAllFor(variant.dirName)
    }

    /**
     * Whether any byte this class's delete arms reach is still on disk:
     * the variant's files in the dir layout or the legacy flat layout
     * under the storage dir, or a saved path still validating as the
     * variant ([savedPathInfo]'s complete-file-set rule on a live dir).
     * One keep vote is enough; rows are all-or-nothing and the safe side
     * of a partial wipe is keep. [savedPath] is the caller's already-read
     * preference value (the shape-3 arm holds it); null self-reads.
     */
    private suspend fun variantBytesLive(
        context: Context,
        entry: CatalogEntry,
        variant: CatalogVariant,
        savedPath: String?,
    ): Boolean {
        // BOTH storage roots the lanes write: the manager's null fallback
        // is the entry id (SherpaModelManager.getModelStorageDir, the root
        // the sherpa delete arm empties), the ViewModel's sweep/gemma
        // convention is "models" (the root the gemma arm empties). An
        // entry without a declared storageDir gets judged on whichever
        // root actually holds its bytes, never on the wrong one's absence
        // (code-review 1356: the two fallbacks already diverge in this
        // file; judging one where the arm emptied the other is exactly
        // the false-absence clear this guard exists to refuse).
        val roots = LinkedHashSet<File>()
        roots.add(File(context.filesDir, entry.storageDir ?: entry.id))
        roots.add(File(context.filesDir, "models"))
        for (root in roots) {
            for (file in variant.files) {
                if (File(root, variant.dirName + File.separator + file.name).isFile) return true
                if (File(root, file.name).isFile) return true
            }
        }
        val path = savedPath ?: preferencesManager.sherpaModelPath(entry.id).firstOrNull()
        return savedPathInfo(entry.id, path)?.variantName == variant.name
    }

    /**
     * TASK-1159: the device-fit suggestion chip's selection, the tab's one
     * read of [ModelsSurfaceState.fitFilterOn] (see the holder's KDoc for
     * why the state moved there and the process-death delta it accepts).
     */
    val fitFilterOn: StateFlow<Boolean> = modelsSurfaceState.fitFilterOn.asStateFlow()

    /** The chip toggle's write side, the same storage the readback reads. */
    fun setFitFilterOn(on: Boolean) {
        modelsSurfaceState.fitFilterOn.value = on
    }

    // ---- External catalog (TASK-401 catalog-URL architecture) ----

    /** UI state of the "Import from catalog" dialog. */
    sealed interface CatalogUiState {
        data object Loading : CatalogUiState
        data class Ready(
            val entries: List<ExternalCatalog.CatalogEntry>,
            /** True when the source is a user override rather than the official index. */
            val isOverride: Boolean,
            /** Human hint about HOW the index was resolved (remote/cached/bundled). */
            val offline: Boolean,
        ) : CatalogUiState
        data class Error(val message: String) : CatalogUiState
    }

    private val _catalogUiState = MutableStateFlow<CatalogUiState>(CatalogUiState.Loading)
    val catalogUiState: StateFlow<CatalogUiState> = _catalogUiState.asStateFlow()

    private var catalogLoadedForUrl: String? = null

    /** Loads (or reloads) the catalog from the configured source url. */
    fun loadExternalCatalog(force: Boolean = false) {
        viewModelScope.launch {
            val url = preferencesManager.externalCatalogUrl.first()
            if (!force && catalogLoadedForUrl == url &&
                _catalogUiState.value is CatalogUiState.Ready) return@launch
            _catalogUiState.value = CatalogUiState.Loading
            externalCatalogRepository.load().fold(
                onSuccess = { state ->
                    catalogLoadedForUrl = url
                    _catalogUiState.value = CatalogUiState.Ready(
                        entries = state.entries,
                        isOverride = when (val source = state.source) {
                            is ExternalCatalogRepository.Source.Remote -> source.isOverride
                            is ExternalCatalogRepository.Source.Cached -> source.isOverride
                            ExternalCatalogRepository.Source.BundledAsset -> false
                        },
                        offline = state.source !is ExternalCatalogRepository.Source.Remote,
                    )
                },
                onFailure = { e ->
                    Log.e(TAG, "catalog load failed", e)
                    _catalogUiState.value = CatalogUiState.Error(e.message ?: "unknown error")
                })
        }
    }

    /** Validates and persists a catalog override; reloads on success. */
    fun saveExternalCatalogUrl(url: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            if (!externalCatalogRepository.validateOverride(url)) {
                onResult(false)
                return@launch
            }
            preferencesManager.saveExternalCatalogUrl(url)
            loadExternalCatalog(force = true)
            onResult(true)
        }
    }

    /** Restores the official index as the source. */
    fun resetExternalCatalogUrl() {
        viewModelScope.launch {
            preferencesManager.clearExternalCatalogUrl()  // TASK-643: reset removes the key; the default re-resolves per build
            loadExternalCatalog(force = true)
        }
    }

    companion object {
        private const val TAG = "ModelViewModel"

        /**
         * Test seam (TASK-1241), the NativeKeepAlive ForTest-counter shape:
         * bumped when a download-completion arm's resolve+write launch
         * finished (BOTH branches), so a JVM test can await the arm's real
         * Dispatchers.IO coroutine before asserting a NO-write outcome.
         * Production code never reads it.
         */
        @androidx.annotation.VisibleForTesting
        val completionArmsForTest = java.util.concurrent.atomic.AtomicInteger()
    }

    enum class ModelStatus {
        UNLOADED, LOADING, READY, ERROR
    }

    /**
     * Per-variant download state — isolates progress, errors, and downloading
     * flag so that concurrent downloads on different variants don't cross-contaminate.
     */
    data class VariantDownloadState(
        val downloadState: DownloadState = DownloadState.Idle,
        val downloadProgress: Float = 0f,
        val isDownloading: Boolean = false,
        val errorMessage: String? = null,
        val partialDownload: DownloadState.PartiallyDownloaded? = null
    )

    /**
     * Generic per-entry UI state for a bundled catalog model (Parakeet, Whisper,
     * Qwen3-ASR, Nemotron, GigaAM). Keyed by the catalog entry id, so the whole
     * sherpa-onnx family shares one code path; variant names are the catalog
     * variant names (strings), not per-model enums.
     */
    data class ModelEntryUiState(
        val downloadedVariants: Set<String> = emptySet(),
        val variantDownloadStates: Map<String, VariantDownloadState> = emptyMap(),
        val modelPath: String? = null,
        // Confirmation dialogs
        val showDownloadDialog: Boolean = false,
        val showDeleteDialog: Boolean = false,
        val selectedVariant: String? = null,
        val variantToDelete: String? = null,
        val variantsNeedingExtraction: Set<String> = emptySet(),
        val orphanedVariants: Set<String> = emptySet(),
        /** TASK-1409 B2-fix (rule 3): the variants the TinyASR set-aside
         *  store currently refuses (variant NAME keys). The card shows
         *  the set-aside banner and the retry affordance from this, and
         *  a retry tap (the Use path through the activator owner) clears
         *  it on the sweep the refresh runs. */
        val setAsideVariants: Set<String> = emptySet(),
        /** TASK-933: the variants a bundle restore is landing right now.
         *  The exclusivity slot the download start checks in the SAME
         *  atomic domain as isDownloading, so a restore claim and a
         *  download registration cannot interleave onto one variant dir.
         *  No UI reads it: the restore's progress lives in the external
         *  import state. */
        val restoringVariants: Set<String> = emptySet(),
        /** TASK-801: variant dirName -> the linked record's backendId, for the
         *  card's active dot when the record (not the catalog dir) is active. */
        val linkedVariantBackendIds: Map<String, String> = emptyMap()
    ) {
        val isAnyDownloading: Boolean get() = variantDownloadStates.values.any { it.isDownloading }

        /**
         * TASK-1222 (Fable F1): every variant with ANY footprint on disk:
         * fully downloaded, mid-download (a partial or an active download),
         * orphaned, or staged for extraction. The deprecation filter keys
         * on THIS set, never on downloadedVariants alone: a half-finished
         * or orphaned deprecated variant must keep its card, because the
         * card is the only Clear affordance (hiding it strands multi-GB
         * files with no surface to remove them).
         */
        val diskPresentVariantNames: Set<String>
            get() = downloadedVariants + orphanedVariants + variantsNeedingExtraction +
                variantDownloadStates
                    .filterValues { it.isDownloading || it.partialDownload != null }
                    .keys
    }

    data class UiState(
        val status: ModelStatus = ModelStatus.UNLOADED,
        val statusMessage: String = "",
        val modelPath: String = "",
        val modelName: String = "",
        // TASK-373: litert-lm HF url import (url field, repo candidates, busy flag)
        val litertLmUrlInput: String = "",
        val litertLmCandidates: List<LitertLmFile> = emptyList(),
        val litertLmImporting: Boolean = false
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /**
     * TASK-786: the active model's display name, for the "in use" line under
     * the Models tab's language filter. Published by the SAME repository
     * collector that maintains the saved path (one pipeline, no second
     * subscription); null while nothing is active or the saved path fails
     * the collector's file-existence validation (the line must never claim a
     * model is in use that cannot load). Deliberately not
     * [UiState.modelName], which other flows write optimistically.
     */
    private val _activeModelLabel = MutableStateFlow<String?>(null)
    val activeModelLabel: StateFlow<String?> = _activeModelLabel.asStateFlow()

    private val _filePickerEvent = MutableSharedFlow<Unit>()
    val filePickerEvent: SharedFlow<Unit> = _filePickerEvent.asSharedFlow()


    // Generic catalog model state (keyed by catalog entry id)
    private val _catalogStates = MutableStateFlow<Map<String, ModelEntryUiState>>(emptyMap())
    val catalogStates: StateFlow<Map<String, ModelEntryUiState>> = _catalogStates.asStateFlow()

    /** TASK-1271: publication order for the catalog sweeps. Three
     *  coroutines sweep the entries (the init refresh, the records
     *  collector, the saved-path collector) with no shared lock, and a
     *  fallback sweep's saved-path input is a live read at iteration
     *  time, so a sweep that read before a path write can publish after
     *  the write's own fresh sweep published; the write fires exactly one
     *  re-derivation, so without a guard that stale apply is terminal
     *  (the 2026-12-25 firing class, pinned by
     *  ModelViewModelSavedPathStragglerBytemanTest). The gate: each sweep
     *  takes a start epoch (sweepSequence) and the epoch check rides
     *  INSIDE the catalogStates CAS (the sweep overload of updateEntry),
     *  so a sweep preempted between its check and its write re-evaluates
     *  on the CAS retry against the winner's value; a superseded sweep
     *  publishes nothing. A younger sweep refreshes every entry, so a
     *  superseded sweep's remaining entries are already covered; the
     *  sherpa-path and records mutations each fire their own sweep, so no
     *  fresh input is dropped (TASK-1301: the generic llm path rides the
     *  same collector under the llm id, so its writes fire their own sweep
     *  too). TASK-1298 closed the residual the
     *  START ordering left: a records sweep beginning inside a path
     *  writer's commit-to-cache window carried the younger epoch while its
     *  fallback read still served the pre-write cached path; every arm
     *  without fresh input now rides the path collector's last combined
     *  emission ([lastCombinedSavedPaths], set before the sweep it
     *  triggers), so every sweep type publishes post-commit path values
     *  for every preference a sweep reads: the keyed sherpa paths and the
     *  generic llm path alike (TASK-1301, pinned by
     *  ModelViewModelLlmSavedPathWindowBytemanTest). TASK-1310 closed the
     *  last lane: the cohere entry's KEYED family rides the combine too
     *  (through [savedPathPreferenceFlow], the lane its fallback read
     *  serves; TASK-1164 slice 2 collapsed the dual-lane mapping that once
     *  needed a sweep-facing twin), so its writers (the orchestrator's
     *  corrupt-sibling heal, the Delete arm's keyed re-save/clear,
     *  ModelActivator's headless activateCatalog, the debug SPI op, and
     *  since slice 2 the completion and the Use action) are covered by the
     *  same mechanism, pinned by ModelViewModelCohereKeyedPathWindowBytemanTest.
     *  Declared above the init block that launches the sweeps: those
     *  coroutines run on Dispatchers.IO and must not see a
     *  half-constructed this. */
    private val sweepSequence = java.util.concurrent.atomic.AtomicLong()
    private val lastAppliedSweep = java.util.concurrent.atomic.AtomicLong()

    /** TASK-1298: the path collector's last combined emission, set at the
     *  top of the collector BEFORE the sweep it triggers. The sweeps
     *  without fresh input (the records collector and the
     *  refreshCatalogEntries entry the init and restore sites share)
     *  substitute it for their own saved-path reads: the
     *  fallback read is cache-served (the preference flow's onStart seeds
     *  from the writer's in-memory cache, which updates only AFTER the
     *  DataStore commit), so a sweep starting inside that commit-to-cache
     *  window would otherwise read the pre-write path while carrying a
     *  younger start epoch than the fresh publication (the terminal
     *  stale-pin ordering the epoch gate cannot rule out, pinned by
     *  ModelViewModelSavedPathWindowBytemanTest). Whenever a sweep's epoch
     *  is younger than the fresh sweep's, the collector already emitted,
     *  so this map is at least as fresh as the write for every entry it
     *  carries; TASK-1301: the generic llm path rides the combine under
     *  the llm id (the one entry whose sweep reads it), so the map carries
     *  post-commit generic values too (pinned by
     *  ModelViewModelLlmSavedPathWindowBytemanTest). TASK-1310: the
     *  cohere-transcribe id rides the combine under its KEYED lane (the
     *  one its card's sweep reads, through [savedPathPreferenceFlow] since
     *  TASK-1164 slice 2 collapsed the dual-lane mapping), so the
     *  map carries post-commit keyed cohere values as well (pinned by
     *  ModelViewModelCohereKeyedPathWindowBytemanTest).
     *  Membership-over-value,
     *  like the collector's own fresh map. Declared above the init block
     *  with the sweep counters: the collector coroutine runs on
     *  Dispatchers.IO. */
    private val lastCombinedSavedPaths =
        java.util.concurrent.atomic.AtomicReference<Map<String, String?>>(emptyMap())

    sealed class SnackbarEvent {
        data class Message(val text: String) : SnackbarEvent()
        data object AuthRequired : SnackbarEvent()
    }

    private val _snackbarEvent = MutableSharedFlow<SnackbarEvent>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val snackbarEvent: SharedFlow<SnackbarEvent> = _snackbarEvent.asSharedFlow()

    init {
        // TASK-989: the debug SPI's bridge to these affordances. Registered
        // here and cleared in onCleared; the bridge is a dumb handle bag the
        // debug receiver reads, so a scripted trial can dispatch, observe,
        // cancel and retry an import without touching the UI (the test
        // layer's no-tap requirement). Inert in release: nothing reads it.
        ExternalImportSpiBridge.renderState = {
            when (val s = externalImportState.value) {
                is ExternalImportState.Idle -> "idle"
                is ExternalImportState.Importing ->
                    "importing file=${s.fileIndex}/${s.fileCount}" +
                        " name=${s.fileName} bytes=${s.bytes}/${s.totalBytes}"
                is ExternalImportState.Error -> "error message=${s.message} retry=${s.retry != null}"
                is ExternalImportState.Cancelled -> "cancelled message=${s.message} retry=${s.retry != null}"
            }
        }
        ExternalImportSpiBridge.importInFlight =
            { externalImportState.value is ExternalImportState.Importing }
        ExternalImportSpiBridge.cancel = ::cancelExternalImport
        ExternalImportSpiBridge.wire(this)
        ExternalImportSpiBridge.retry = {
            externalImportState.value.retry?.let { it(); true } ?: false
        }
        ExternalImportSpiBridge.dispatchUrlImport =
            { url -> importExternalFromUrl(url, ModelFamily.TRANSDUCER) }
        // TASK-1315: the delete confirm's bridge handles (the same wire in
        // init / unwire in onCleared story). The arm derivation mirrors the
        // ModelTab call site's predicates: blocked = transcribing on the
        // active model variant, confirm arm otherwise. TASK-1338: the
        // wiring sits in one BuildConfig.DEBUG gate (the LogsViewModel
        // twin), so release carries no bridge reference.
        if (BuildConfig.DEBUG) {
            com.antivocale.app.testing.DialogSpiBridge.wireModels(this)
            fun pendingDelete() = _catalogStates.value.entries.firstOrNull { it.value.showDeleteDialog }
            com.antivocale.app.testing.DialogSpiBridge.deleteConfirm = {
                val pending = pendingDelete()
                if (pending == null) {
                    org.json.JSONObject().put("open", false)
                } else {
                    val transcribing = com.antivocale.app.service.InferenceService.isTranscribing.value
                    val variantActive = isDeleteVariantActive(pending.key, pending.value.variantToDelete)
                    org.json.JSONObject()
                        .put("open", true)
                        .put("entryId", pending.key)
                        .put("variantName", pending.value.variantToDelete ?: "")
                        .put("arm", if (transcribing && variantActive) "blocked" else "confirm")
                        .put("transcribing", transcribing)
                }
            }
            com.antivocale.app.testing.DialogSpiBridge.openDeleteConfirm = { entryId, variantName ->
                // TASK-1315 review F2: the ModelTab call site passes only variants of the
                // entry's offered list, so the gate is the catalog's own
                // declaration (built-ins and seeded externals), never the swept
                // UI-state map: a name the entry does not offer must not open a
                // dialog no card would ever show.
                if (BundledCatalog.byId(entryId)
                        ?.variant(variantName) != null) {
                    showDeleteDialog(entryId, variantName); true
                } else false
            }
            com.antivocale.app.testing.DialogSpiBridge.confirmDelete = {
                val pending = pendingDelete()
                if (pending == null) false else { confirmDelete(pending.key); true }
            }
            com.antivocale.app.testing.DialogSpiBridge.dismissDelete = {
                val pending = pendingDelete()
                if (pending == null) false else { dismissDeleteDialog(pending.key); true }
            }
        }
        // Set up auto-unload callback
        llmManager.setOnAutoUnloadCallback {
            onModelAutoUnloaded()
        }
        // Set up external load callback (e.g., from ModelPreloadReceiver)
        llmManager.setOnExternalLoadCallback { modelPath ->
            onModelExternallyLoaded(modelPath)
        }
        // Observe ExtractionService progress state. Dispatch keys on the catalog
        // entry id (modelKey); anything unknown falls through to the LLM backend.
        viewModelScope.launch {
            ExtractionService.progressState.collect { progress ->
                when {
                    // TASK-365: the llm id is a catalog key now (the Gemma
                    // fold); every dispatched model rides the catalog arm.
                    BundledCatalog.byId(progress.modelKey) != null -> handleCatalogProgress(progress.modelKey, progress)
                }
            }
        }
        // Load saved model path on initialization
        loadSavedModelPath()
        // Refresh all catalog-backed model entries
        refreshCatalogEntries()
        // TASK-801: the catalog cards re-derive presence whenever the valid
        // external records change: a linked bundle import marks the variant
        // present, and deleting or quarantining the record reverts the card
        // with no per-site code (deleteExternalModel needs none). The
        // conflated StateFlow coalesces record-mutation bursts into one
        // sweep, and the sweep runs inline in the collector (serialized).
        viewModelScope.launch(Dispatchers.IO) {
            recordsProvider.records.collect { refreshAllCatalogEntries() }
        }
        // TASK-1156: presence now also derives from the saved model path (the
        // legacy-layout join in refreshCatalogEntry), so a path write
        // re-derives the cards exactly like a records write. The sweeps run
        // inline in this collector (serialized among themselves; the
        // pre-existing records collector remains a separate coroutine: two
        // sweeps can interleave, but the sweep-epoch gate on publication
        // keeps an older sweep's stale input from outliving a younger
        // sweep's result, TASK-1271).
        // combine, not merge, and NO drop(1) (TASK-1271): the per-entry
        // flow's first emission is the cache-served onStart warm-up
        // (PreferencesManagerImpl.sherpaModelPath), which carries any path
        // write that landed between ViewModel construction and this
        // collector's subscription. drop(1) discarded exactly that emission,
        // and the flow's own distinctUntilChanged then suppressed the
        // identical DataStore re-emission, so the write never re-emitted and
        // the cards kept stale presence until the next trigger; a slow host
        // can lose the subscription race to a fast first write (the CI
        // forensics sit in the TASK-1271 notes). combine closes the window
        // with one combined snapshot: its first emission reads every entry's
        // current value at subscription (a pre-subscription write is
        // captured, not swallowed), and every later write re-emits the whole
        // map, so each sweep carries ALL entries as fresh inputs. Cold-start
        // cost stays near the pre-change baseline (the old drop(1) still let
        // each entry's first DataStore value through to a sweep once the
        // cache started empty), and distinctUntilChanged keeps an equal-map
        // re-emission from paying another sweep.
        // The emission's values ride into the sweep as the entries' fresh
        // inputs AND, one line earlier, into lastCombinedSavedPaths for
        // every other sweep type: the writer's in-memory cache updates
        // only AFTER the DataStore commit that fired this collector, so a
        // cache-served re-read inside any sweep could still see the
        // pre-write path and pin stale presence (TASK-1298).
        // TASK-1301: the llm entry rides the GENERIC model-path preference
        // (a file path) under its own id, so its writes fire this collector
        // too and refreshGemmaEntry reads post-commit values like the keyed
        // arm. TASK-1310 gave the cohere entry this keyed-lane ride while
        // its pill still read the generic lane; TASK-1164 slice 2 collapsed
        // that split: cohere's saved lane IS the keyed family through
        // [savedPathPreferenceFlow], so every keyed write for it (the
        // orchestrator's corrupt-sibling heal, deleteModel's keyed arm,
        // ModelActivator's headless activateCatalog, the debug SPI op, and
        // since this slice the completion and the Use action too) fires
        // this collector and the card re-derives from post-commit values
        // like every other entry.
        viewModelScope.launch(Dispatchers.IO) {
            val savedPathFlows: List<Flow<Pair<String, String?>>> = BuiltInBackendIds.ALL
                .map { entryId ->
                    savedPathPreferenceFlow(entryId).map { path -> entryId to path }
                }
            combine(*savedPathFlows.toTypedArray()) { pairs -> pairs.toMap() }
                .distinctUntilChanged()
                .collect { fresh ->
                    // TASK-1298: publish the emission BEFORE the sweep it
                    // triggers, so any concurrently starting records or
                    // init sweep (younger epoch) reads post-commit values
                    // here instead of the writer's lagging cache.
                    lastCombinedSavedPaths.set(fresh)
                    refreshAllCatalogEntries(freshSavedPaths = fresh)
                }
        }
        // Detect partial downloads
        detectPartialDownloads()
        // Reclaim disk space from stranded old-version model directories left by
        // format/variant pivots (e.g. fp32 Nemotron dir superseded by int8). Safe because
        // it is name-based: only deletes subdirs whose name is NOT a current variant.
        cleanOrphanedModelDirs()
    }

    /**
     * All bundled catalog entries in catalog order — the sections rendered by the
     * Model tab come from the catalog, never from hard-coded per-model code.
     */
    val catalogEntries: List<CatalogEntry> get() = BundledCatalog.entries()

    /**
     * Sweeps each catalog model's storage directory and deletes subdirectories whose name
     * is not a currently-known variant dir-name. Runs once at startup, off the main thread.
     * See [com.antivocale.app.transcription.cleanOrphanedModelDirs] for the safety contract.
     */
    private fun cleanOrphanedModelDirs() {
        viewModelScope.launch(Dispatchers.IO) {
            val context = ctx
            var total = 0L
            val perEntry = mutableMapOf<String, Long>()
            // The external-import root lives under files/models, the llm entry's
            // storage dir: it is never an orphan of any built-in entry.
            val externalImportsRoot = java.io.File(
                context.filesDir, com.antivocale.app.data.EXTERNAL_MODELS_DIR_NAME)
            for (entryId in BuiltInBackendIds.ALL) {
                val manager = SherpaModelManager.of(entryId)
                // TASK-1223: the retired dir names join EVERY entry's valid
                // set FOREVER (RetiredModelDirs is append-only). With the 3n
                // variants gone from the catalog, validModelDirNames alone
                // would classify every installed 3n dir as an orphan and the
                // first post-upgrade sweep would delete a working multi-GB
                // model. The names are gemma-3n-specific, so the
                // unconditional union cannot shield anything but the retired
                // installs, and SherpaModelManager stays purely
                // catalog-derived.
                // TASK-1226 slice 3 (P2): the update staging/old twins join
                // the valid set so the name-based sweep (which has NO grace
                // period) can never eat them mid-update or mid-swap; the
                // startup recovery owns their lifecycle.
                val validNames = com.antivocale.app.data.download.UpdateDirNames.guarded(
                    manager.validModelDirNames +
                        com.antivocale.app.data.catalog.RetiredModelDirs.retiredDirNames)
                val reclaimed = cleanOrphanedModelDirs(
                    manager.getModelStorageDir(context),
                    validNames,
                    protectedDirs = setOf(externalImportsRoot),
                )
                perEntry[entryId] = reclaimed
                total += reclaimed
            }
            if (total > 0L) {
                Log.i(
                    TAG,
                    "Reclaimed ${formatFileSize(total)} of orphaned model dirs " +
                        "(${perEntry.map { "${it.key}=${formatFileSize(it.value)}" }.joinToString(", ")})"
                )
            }
        }
    }

    // ==================== Service progress handlers ====================

    /** Updates a single variant's download state in the map, merging with existing state. */
    private fun <V> Map<V, VariantDownloadState>.updateVariant(
        variant: V,
        block: VariantDownloadState.() -> VariantDownloadState
    ): Map<V, VariantDownloadState> =
        this + (variant to (this[variant] ?: VariantDownloadState()).block())

    /**
     * TASK-1352: the ONE payload-to-slot rule both lanes ride. A service
     * progress emission is the evidence the transfer runs, so an ACTIVE
     * state re-marks isDownloading (a slot re-derived by a rebuilt
     * ViewModel, or by a transfer this ViewModel never started, renders
     * and guards honestly), while a terminal state leaves isDownloading
     * to the terminal arm that clears it explicitly. [progress] defaults
     * to keeping the slot's current value.
     */
    private fun VariantDownloadState.withActiveTransfer(
        state: DownloadState,
        progress: Float? = null,
    ): VariantDownloadState = copy(
        downloadState = state,
        downloadProgress = progress ?: downloadProgress,
        isDownloading = isDownloading || state.isActiveTransfer)

    /** Removes a variant's download state from the map if the variant is non-null. */
    private fun <V> Map<V, VariantDownloadState>.removeVariant(variant: V?): Map<V, VariantDownloadState> =
        if (variant != null) this - variant else this

    /** Merges detected partials into the variant map, preserving existing partials. */
    private fun <V> Map<V, VariantDownloadState>.mergePartials(
        partials: Map<V, DownloadState.PartiallyDownloaded>
    ): Map<V, VariantDownloadState> {
        val updated = mapValues { (v, vds) ->
            vds.copy(partialDownload = partials[v] ?: vds.partialDownload)
        }.toMutableMap()
        for ((v, partial) in partials) {
            if (v !in updated) {
                updated[v] = VariantDownloadState(partialDownload = partial)
            }
        }
        return updated
    }

    /**
     * Shared skeleton for all model progress handlers.
     * Updates the given [stateFlow] with progress, then dispatches terminal states.
     */
    private fun handleServiceProgress(
        state: DownloadState,
        updateFlow: (DownloadState, Float?) -> Unit,
        onError: (String, Throwable?) -> Unit,
        onComplete: (File) -> Unit,
        onCancelled: () -> Unit = { detectPartialDownloads() }
    ) {
        when (state) {
            is DownloadState.Downloading -> {
                val progress = state.progressPercent / 100f
                updateFlow(state, progress)
            }
            is DownloadState.Error -> {
                updateFlow(state, null)
                onError(state.message, state.throwable)
                viewModelScope.launch { _snackbarEvent.tryEmit(SnackbarEvent.Message(state.message)) }
            }
            is DownloadState.Complete -> {
                updateFlow(state, 1f)
                onComplete(state.file)
            }
            is DownloadState.Cancelled -> {
                onCancelled()
            }
            else -> {
                updateFlow(state, null)
            }
        }
    }

    /**
     * Generic progress handler for the catalog-backed models. The variant name is
     * the catalog variant name (from [ExtractionService.ExtractionProgress.variant]),
     * resolved from progress (not ViewModel state) so auto-selection works even after
     * ViewModel recreation during download.
     */
    private fun handleCatalogProgress(entryId: String, progress: ExtractionService.ExtractionProgress) {
        val variantName = progress.variant
        // TASK-1226 slice 3: an in-flight revision update owns its own
        // terminal arms - the download completion arm would rewrite the
        // entry's saved path (stealing the active model's lane) and
        // auto-select; an update of variant B while variant A is active
        // must do neither. The discriminator is the PAYLOAD's flag and
        // nothing else (the service outlives this ViewModel; a recreation
        // mid-update must keep routing to the update arms; TASK-1352
        // removed the per-instance latch backstop and the service's catch
        // arms now flag update-job emissions too, so every emission of an
        // update job carries the flag).
        if (variantName != null && progress.isRevisionUpdate) {
            handleRevisionUpdateProgress(entryId, variantName, progress)
            return
        }
        handleServiceProgress(
            state = progress.downloadState,
            updateFlow = { state, prog ->
                if (variantName != null) {
                    updateEntry(entryId) { it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        withActiveTransfer(state, prog)
                    }) }
                }
            },
            onError = { msg, throwable ->
                if (variantName != null) {
                    updateEntry(entryId) { it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(isDownloading = false, errorMessage = msg)
                    }) }
                }
                // TASK-365 parity: the typed pre-flight error carries the
                // add-token snackbar (the bespoke Gemma flow's contract).
                if (throwable is com.antivocale.app.data.download.DownloadException.AuthRequired) {
                    viewModelScope.launch { _snackbarEvent.tryEmit(SnackbarEvent.AuthRequired) }
                }
                detectPartialDownloads()
            },
            onComplete = { file ->
                updateEntry(entryId) { it.copy(
                    modelPath = file.absolutePath,
                    downloadedVariants = if (variantName != null) it.downloadedVariants + variantName else it.downloadedVariants,
                    variantDownloadStates = it.variantDownloadStates.removeVariant(variantName),
                    variantsNeedingExtraction = it.variantsNeedingExtraction - (variantName ?: ""),
                    orphanedVariants = it.orphanedVariants - (variantName ?: "")
                ) }
                applicationScope.launch {
                    // TASK-738: the alias sync stays ordered BEFORE the shortcut
                    // refresh here (suspend form, same block), by design.
                    shareTargetManager.syncAllNow()
                    shareShortcutManager.refresh()
                }
                if (variantName != null) {
                    // Persist the freshly downloaded variant as the saved
                    // preference. TASK-365: the llm entry owns the GENERIC
                    // model-path preference (a file path), not the keyed
                    // sherpa family. Dispatchers.IO: the llm arm walks the
                    // completed directory for its bundle (the 1.19.1
                    // no-disk-read-on-Main class).
                    viewModelScope.launch(Dispatchers.IO) {
                        if (com.antivocale.app.transcription.BuiltInBackendIds.isLlm(entryId)) {
                            // TASK-365: the Gemma entry owns the GENERIC
                            // model-path preference. TASK-1241:
                            // Complete(modelDir) carries the variant
                            // DIRECTORY, and this preference is a FILE path
                            // (LlmManager's size gate reads it directly, and
                            // a directory answers 4096 bytes). Resolve
                            // through the shared bundle resolver (the same
                            // walk the orchestrator's llm loads and the
                            // benchmark coordinator use); a completion that
                            // finds no bundle writes NOTHING rather than an
                            // unloadable directory. TASK-1164 slice 2: the
                            // Cohere entry left this arm for the keyed
                            // family below (one identity: its completion,
                            // activation and load all ride the keyed variant
                            // directory now, so a Gemma selection survives a
                            // Cohere one and the reverse).
                            val bundle = LlmTranscriptionBackend.litertlmBundleIn(file)
                            if (bundle != null) {
                                preferencesManager.saveModelPath(bundle.absolutePath)
                            } else {
                                Log.w(TAG, "Download completion for $entryId saved no model path: " +
                                    "no .litertlm bundle in ${file.absolutePath}")
                            }
                        } else {
                            preferencesManager.saveSherpaModelPath(entryId, file.absolutePath)
                            // TASK-1409 B2 (review residual 2): the download
                            // IS the user's explicit choice of this pack, so
                            // any armed healed-path drift tell is spent here.
                            // Without this clear, a takeover that armed the
                            // flag while the chosen pack was broken kept
                            // stamping "switched to another installed copy"
                            // on the FIRST row after the user re-downloaded
                            // the chosen pack, a note decoding on exactly
                            // the pack they asked for.
                            // TASK-1409 B2-fix2 (rule C): the set-aside LIFT
                            // moved into the download's own owner
                            // (CatalogModelDownloader's completion seam), so
                            // every driver of a pack download inherits it.
                            preferencesManager.clearHealedPathDrift(entryId)
                        }
                        // Test seam (see completionArmsForTest): the arm's
                        // resolve+write is done, both branches included.
                        completionArmsForTest.incrementAndGet()
                    }
                    // TASK-675: the first-run auto-selection skips demoted models.
                    if (_uiState.value.modelName.isBlank()) {
                        autoSelectIfNotDemoted(entryId) { useModel(entryId, variantName) }
                    }
                    // TASK-1225: the standalone snackbar title rides the
                    // shared resolver (a cohere variant title alone is a
                    // bare language name).
                    val displayName = ctx.standaloneVariantTitle(entryId, variantName)
                    viewModelScope.launch { _snackbarEvent.tryEmit(SnackbarEvent.Message(ctx.getString(R.string.catalog_model_downloaded, displayName))) }
                }
            },
            onCancelled = {
                if (variantName != null) {
                    updateEntry(entryId) { it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(isDownloading = false, errorMessage = null)
                    }) }
                }
                detectPartialDownloads()
            }
        )
    }

    /**
     * TASK-1226 slice 3: the update's own progress handling. Progress rides
     * the same per-variant download state the card renders; the terminal
     * arms are update-specific: Complete clears the notice and keeps every
     * saved path untouched (the records SURVIVE - they are the baseline
     * keeping the new bytes loading); Error and Cancelled remove the tap's
     * records (P3) and surface the Failed notice (with Riprova/Mantieni)
     * or return to the offerable Available one.
     */
    private fun handleRevisionUpdateProgress(
        entryId: String,
        variantName: String,
        progress: ExtractionService.ExtractionProgress,
    ) {
        val key = RevisionNoticeUi.key(entryId, variantName)
        when (val state = progress.downloadState) {
            is DownloadState.Downloading -> updateEntry(entryId) {
                it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                    withActiveTransfer(state, state.progressPercent / 100f)
                })
            }
            is DownloadState.Error -> {
                val cause = state.message
                finishRevisionUpdate(
                    entryId, variantName, key,
                    followUp = { drifted, sizeBytes ->
                        RevisionNoticeUi.Failed(drifted, sizeBytes, cause) },
                    detectPartial = false)
            }
            is DownloadState.Complete -> {
                revisionNoticesState.notices.update { it - key }
                updateEntry(entryId) {
                    it.copy(
                        downloadedVariants = it.downloadedVariants + variantName,
                        variantDownloadStates = it.variantDownloadStates.removeVariant(variantName),
                        variantsNeedingExtraction = it.variantsNeedingExtraction - variantName,
                        orphanedVariants = it.orphanedVariants - variantName,
                    )
                }
            }
            is DownloadState.Cancelled -> finishRevisionUpdate(
                entryId, variantName, key,
                followUp = { drifted, sizeBytes -> RevisionNoticeUi.Available(drifted, sizeBytes) },
                detectPartial = true)
            else -> updateEntry(entryId) {
                it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                    withActiveTransfer(state)
                })
            }
        }
    }

    /**
     * The shared terminal shape of a FAILED or CANCELLED update (P3): the
     * tap's records are removed (captured BEFORE the async launch, so the
     * notice flip cannot race the read), the follow-up notice lands
     * ([followUp]: Failed for an error, Available again for a cancel),
     * and the variant's download slot clears. The cancel arm additionally
     * re-detects partials like every other cancel path in this class.
     */
    private fun finishRevisionUpdate(
        entryId: String,
        variantName: String,
        key: String,
        followUp: (Map<String, RevisionNoticeUi.Drift>, Long?) -> RevisionNoticeUi,
        detectPartial: Boolean,
    ) {
        val previous = revisionNoticesState.notices.value[key] as? RevisionNoticeUi.InProgress
        val drift = previous?.drifted ?: emptyMap()
        viewModelScope.launch(Dispatchers.IO) {
            removeRevisionRecords(entryId, variantName, drift)
        }
        revisionNoticesState.notices.update {
            it + (key to followUp(drift, previous?.sizeBytes))
        }
        updateEntry(entryId) {
            it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                copy(isDownloading = false, errorMessage = null)
            })
        }
        if (detectPartial) detectPartialDownloads()
    }

    /** Applies a block to one catalog entry's UI state, creating the default when absent. */
    private fun updateEntry(entryId: String, block: (ModelEntryUiState) -> ModelEntryUiState) {
        _catalogStates.update { it + (entryId to block(it[entryId] ?: ModelEntryUiState())) }
    }

    /** TASK-1271: the sweep publication choke point. The epoch gate lives
     *  INSIDE the map CAS's lambda, not before it: a sweep preempted after
     *  a pre-check could still land its write after a younger sweep's (the
     *  post-gate window, pinned red by the straggler2 Byteman rule),
     *  while the CAS retry re-runs this lambda against the winner's value
     *  and the re-read watermark makes the superseded sweep publish
     *  nothing (it returns the current map). The max-claim is idempotent,
     *  so the lambda's re-runs are safe. */
    private fun updateEntry(
        entryId: String,
        sweepEpoch: Long,
        block: (ModelEntryUiState) -> ModelEntryUiState,
    ) {
        _catalogStates.update { current ->
            if (sweepEpoch < lastAppliedSweep.get()) current
            else {
                lastAppliedSweep.updateAndGet { maxOf(it, sweepEpoch) }
                current + (entryId to block(current[entryId] ?: ModelEntryUiState()))
            }
        }
    }

    /**
     * Unified cancel for catalog models. Stops the service, then on IO
     * detects any partial download and atomically transitions from
     * Downloading → PartiallyDownloaded (or removes the variant if clean).
     * The variant stays in the map until the IO work finishes, so the UI
     * never renders an intermediate Idle frame.
     */
    private fun cancelVariantDownload(
        entryId: String,
        variantName: String,
        cancelAction: () -> Unit,
        detectPartial: (Context, String) -> DownloadState.PartiallyDownloaded?,
        getCurrentStates: () -> Map<String, VariantDownloadState>,
        applyUpdatedStates: (Map<String, VariantDownloadState>) -> Unit,
    ) {
        cancelAction()
        stopExtractionService(entryId, variantName)
        viewModelScope.launch(Dispatchers.IO) {
            val partial = detectPartial(ctx, variantName)
            val current = getCurrentStates()
            val updated = if (partial != null) {
                current + (variantName to VariantDownloadState(partialDownload = partial))
            } else {
                current - variantName
            }
            applyUpdatedStates(updated)
        }
    }

    // ==================== Service helpers ====================

    /**
     * Sends a cancel intent to [ExtractionService].
     * When [modelKey] and [variant] are provided, only that specific
     * download is cancelled; otherwise all active downloads are cancelled.
     */
    private fun stopExtractionService(
        modelKey: String? = null,
        variant: String? = null
    ) {
        val context = ctx
        val intent = Intent(context, ExtractionService::class.java).apply {
            action = ExtractionService.ACTION_CANCEL
            modelKey?.let { putExtra(ExtractionService.EXTRA_MODEL_KEY, it) }
            variant?.let { putExtra(ExtractionService.EXTRA_CANCEL_VARIANT, it) }
        }
        ContextCompat.startForegroundService(context, intent)
    }

    /**
     * Maps an enum variant to the lowercase string key used by [ExtractionService].
     */
    private fun <T : Enum<*>> variantKey(variant: T): String = variant.name.lowercase()

    /**
     * Detects partial downloads across all downloaders and updates state.
     */
    private fun detectPartialDownloads() {
        viewModelScope.launch(Dispatchers.IO) {
            val context = ctx

            // Check catalog model entries generically (all variants of every entry)
            for (entryId in BuiltInBackendIds.ALL) {
                val entry = BundledCatalog.byId(entryId) ?: continue
                val downloader = SherpaModelDownloader.of(entryId)
                val manager = SherpaModelManager.of(entryId)
                val current = _catalogStates.value[entryId] ?: ModelEntryUiState()
                val activeDownloads = current.variantDownloadStates
                    .filter { it.value.isDownloading }.keys
                val partials = mutableMapOf<String, DownloadState.PartiallyDownloaded>()
                val needsExtraction = mutableSetOf<String>()
                val orphaned = mutableSetOf<String>()
                for (variant in entry.variants) {
                    val vName = variant.name
                    if (!downloader.isModelDownloaded(context, vName)) {
                        if (vName !in activeDownloads) {
                            val partial = downloader.detectPartialDownload(context, vName)
                            if (partial != null) {
                                partials[vName] = partial
                            }
                        }
                        if (downloader.needsExtraction(context, vName)) {
                            needsExtraction.add(vName)
                        }
                        // Check for orphaned model directory
                        if (File(manager.getModelStorageDir(context), variant.dirName).exists()) {
                            orphaned.add(vName)
                        }
                    }
                }
                updateEntry(entryId) {
                    it.copy(
                        variantDownloadStates = it.variantDownloadStates.mergePartials(partials),
                        variantsNeedingExtraction = needsExtraction,
                        orphanedVariants = orphaned
                    )
                }
            }
        }
    }

    // ==================== Catalog model state refresh ====================

    /** Refreshes download/path state for every catalog entry, off the main thread. */
    fun refreshCatalogEntries() {
        viewModelScope.launch(Dispatchers.IO) { refreshAllCatalogEntries() }
    }

    /**
     * TASK-365: the Gemma (litertlm) entry's state. Both on-disk layouts
     * count as downloaded: the catalog convention (files/models/<dirName>/
     * <file>, what new downloads write) and the pre-fold flat layout
     * (files/models/<file>, what legacy installs and the URL importer
     * write). The active path is the generic llm preference (a FILE path,
     * unlike the sherpa dirs).
     */
    private suspend fun refreshGemmaEntry(
        entry: com.antivocale.app.data.catalog.CatalogEntry,
        sweepEpoch: Long,
        freshSavedPaths: Map<String, String?>,
    ) {
        val context = ctx
        val modelsDir = File(context.filesDir, entry.storageDir ?: "models")
        val downloadedVariants = entry.variants
            .filter { v ->
                val fileName = v.files.firstOrNull()?.name ?: return@filter false
                File(modelsDir, v.dirName + File.separator + fileName).isFile ||
                    File(modelsDir, fileName).isFile
            }
            .map { it.name }
            .toSet()
        // TASK-1301: membership-over-value, the keyed arm's contract (a
        // fresh null means the write CLEARED the path and must override,
        // not fall through to the cache-served read).
        val activePath = if (entry.id in freshSavedPaths) freshSavedPaths[entry.id]
            else preferencesManager.modelPath.firstOrNull()
        updateEntry(entry.id, sweepEpoch) {
            it.copy(
                downloadedVariants = downloadedVariants,
                modelPath = activePath,
            )
        }
    }

    private suspend fun refreshAllCatalogEntries(freshSavedPaths: Map<String, String?> = emptyMap()) {
        // One records snapshot per sweep (not per entry); the provider's
        // conflated snapshot is the same freshness class the registry's own
        // descriptors derive from. freshSavedPaths: post-commit path values
        // the init-block path collector already holds; they override the
        // cache-served read for their entries (a cache lag there would pin
        // stale presence, the class the collector exists to close).
        // TASK-1298: every arm without freshSavedPaths (the records
        // collector and the refreshCatalogEntries entry the init and
        // restore sites share) rides the path collector's last combined
        // emission instead of the fallback read: the writer updates the
        // preference cache only
        // after the DataStore commit, and a sweep starting in that gap
        // reads the pre-write path while carrying a younger epoch than the
        // fresh publication (the window the 1298 Byteman pin opens). The
        // path arm passes the same map the collector just cached, so the
        // substitution is a no-op there.
        // The start epoch (captured before the first read) orders this
        // sweep's publications against the concurrent sweeps: see
        // lastAppliedSweep.
        val sweepEpoch = sweepSequence.incrementAndGet()
        val records = recordsProvider.records.value
        val savedPaths = freshSavedPaths.ifEmpty { lastCombinedSavedPaths.get() }
        for (entryId in BuiltInBackendIds.ALL) {
            // Superseded mid-sweep: the younger sweep already covers the
            // remaining entries, so their disk work is skippable too. The
            // premise is the younger sweep COMPLETES; if it dies mid-loop
            // (an exception in one entry), the tail keeps its last state
            // until the next trigger, the pre-existing sweep-abort class.
            if (lastAppliedSweep.get() > sweepEpoch) return
            refreshCatalogEntry(entryId, records, sweepEpoch, savedPaths)
        }
    }

    /**
     * TASK-801: the valid record linked to a catalog variant, or null. The
     * single matching rule for both card-presence and Use dispatch; two
     * records claiming the same variant can only exist as a hand-built
     * re-bundle (the import's pins guard rejects byte-different copies), and
     * then the store's first wins deterministically.
     */
    private fun linkedRecordFor(
        records: List<ExternalModelRecord>,
        ref: LinkedCatalogRef,
    ): ExternalModelRecord? = records.firstOrNull { it.linkedCatalog == ref }

    /**
     * Discovers downloaded variants and resolves the active model path for one
     * catalog entry (auto-fallback semantics live in [SherpaModelManager]).
     */
    private suspend fun refreshCatalogEntry(
        entryId: String,
        records: List<ExternalModelRecord>,
        sweepEpoch: Long,
        freshSavedPaths: Map<String, String?>,
    ) {
        val context = ctx
        val entry = BundledCatalog.byId(entryId) ?: return
        if (com.antivocale.app.transcription.BuiltInBackendIds.isLlm(entryId)) {
            refreshGemmaEntry(entry, sweepEpoch, freshSavedPaths)
            return
        }
        val downloader = SherpaModelDownloader.of(entryId)
        val manager = SherpaModelManager.of(entryId)
        // TASK-801: a valid linked record (a bundle imported from this entry)
        // marks its variant present exactly like a disk download. Validity is
        // the provider's loadability predicate at its last preference write:
        // a quarantined record reverts the card on that write's emission,
        // while a dir deleted outside the app keeps the card present until
        // the next records write or restart (the registry's own descriptors
        // share this freshness class).
        val linkedVariantBackendIds = entry.variants.mapNotNull { v ->
            linkedRecordFor(records, LinkedCatalogRef(entryId, v.dirName))
                ?.let { v.dirName to it.backendId }
        }.toMap()
        val linkedVariantDirs = linkedVariantBackendIds.keys
        // TASK-1156 (AC#1): presence also derives from the SAVED model path,
        // a third source beside the storage dir and the linked records. A
        // legacy install outside the entry's storage dir (the pre-1.18.1
        // GigaAM v3 slot, files/gigaam-v3/gigaam-v3) validates, loads and
        // transcribes through resolveActiveModelPath's fallback arm, but no
        // storage-dir scan can see it, so the card offered a Download over
        // the active backend. The join disk-checks the saved path ONCE with
        // the SAME validation the fallback arm trusts ([savedPathInfo]:
        // exact variant dirName plus the complete file set), so a null,
        // dangling or non-validating preference joins nothing (the TASK-743
        // stale-preference class); the validated path doubles as the card's
        // active-path fallback without re-reading the dir.
        // AC#2: the legacy dir IS manageable - deleteModel's TASK-1156 arm
        // reclaims this same validated dir, so the card's Delete vouches for
        // exactly what its presence vouched for.
        // AC#3 recorded decision: the startup orphan sweep stays
        // storage-dir-scoped BY DESIGN (it keys the catalog live set), so a
        // legacy dir stranded by a later switch - no storage copy, no saved
        // path pointing at it - is NOT reclaimed by any sweep. The reclaim
        // path is this card's Delete while the saved path still resolves;
        // extending the sweep to arbitrary parents under files/ is a
        // separate sweep policy this task deliberately does not open.
        // The map membership (not the value) selects the source: a fresh
        // null (the write CLEARED the path) must override, not fall through
        // to the cache-served read.
        val savedPath = if (entryId in freshSavedPaths) freshSavedPaths[entryId]
        else preferencesManager.sherpaModelPath(entryId).firstOrNull()
        val savedInfo = savedPathInfo(entryId, savedPath)
        val downloadedVariants = entry.variants
            .filter {
                downloader.isModelDownloaded(context, it.name) ||
                    it.dirName in linkedVariantDirs ||
                    it.name == savedInfo?.variantName
            }
            .map { it.name }
            .toSet()
        // Review round (pre-existing class, fixed with the join): the
        // ORCHESTRATOR prefers the saved path whenever it validates
        // (loadCatalogBackend); the card's path slot must describe the
        // model the engine actually loads, so savedInfo wins here too.
        val activePath = savedInfo?.path ?: manager.resolveActiveModelPath(context)
        val needsExtraction = mutableSetOf<String>()
        val orphaned = mutableSetOf<String>()
        for (variant in entry.variants) {
            val vName = variant.name
            if (vName !in downloadedVariants) {
                if (downloader.needsExtraction(context, vName)) needsExtraction.add(vName)
                if (File(manager.getModelStorageDir(context), variant.dirName).exists()) orphaned.add(vName)
            }
        }
        // TASK-1409 B2-fix (rule 3): the set-aside variants, computed in
        // the SAME sweep the presence join runs (a lifted pack loses its
        // banner on the next refresh, never through a ViewModel-lived
        // memory).
        val setAsideVariants = if (entryId == BuiltInBackendIds.TINYASR) {
            entry.variants.filter { v ->
                val dir = File(manager.getModelStorageDir(context), v.dirName)
                dir.isDirectory &&
                    com.antivocale.app.transcription.TinyAsrPackQuarantine
                        .isQuarantined(context, dir.absolutePath)
            }.map { it.name }.toSet()
        } else {
            emptySet()
        }
        updateEntry(entryId, sweepEpoch) {
            it.copy(
                downloadedVariants = downloadedVariants,
                modelPath = activePath,
                variantsNeedingExtraction = needsExtraction,
                orphanedVariants = orphaned,
                setAsideVariants = setAsideVariants,
                linkedVariantBackendIds = linkedVariantBackendIds,
            )
        }
    }

    /**
     * TASK-1156: the catalog info the SAVED model path validates as, or null.
     * ONE predicate, three consumers: the presence join in
     * [refreshCatalogEntry], the legacy-copy reclaim in [deleteModel], and
     * Use's tapped-variant affinity. [SherpaModelManager.getModelInfo]
     * demands the exact variant dirName plus the complete file set (sidecar
     * completeness included) - the same shape resolveActiveModelPath's
     * fallback arm trusts, never a bare existence check, so a hand-corrupted
     * or dangling preference can never make the app act on a dir it cannot
     * identify.
     */
    private fun savedPathInfo(entryId: String, path: String?): CatalogModelInfo? =
        path?.let { SherpaModelManager.of(entryId).getModelInfo(it) }

    /** The saved-path preference lane an entry's path lives in: the Gemma
     *  entry (the llm id) owns the GENERIC model-path preference (a FILE
     *  path; TASK-365), every other entry its keyed sherpa path. The
     *  MAPPING itself is the registry descriptors' ([BackendDescriptor
     *  .modelPathFlow] owns the same lane per id); this is the ONE
     *  ViewModel-side consumer of it, serving the pill's [savedModelPath]
     *  and the path collector below so the two can never disagree, and
     *  the next generic-lane entry adding one more inline copy is the
     *  missed-one class [BuiltInBackendIds]'s KDoc warns about. TASK-1164
     *  slice 2: the Cohere entry joined the keyed family (its completion,
     *  activation and load all ride the keyed variant directory),
     *  retiring the TASK-1310 dual-lane split whose sweep-facing twin
     *  this mapping absorbed. */
    private fun savedPathPreferenceFlow(entryId: String): Flow<String?> =
        if (BuiltInBackendIds.isLlm(entryId)) {
            preferencesManager.modelPath
        } else {
            preferencesManager.sherpaModelPath(entryId)
        }

    /** Saved model-path preference flow for a catalog entry (survives restarts). */
    fun savedModelPath(entryId: String): StateFlow<String?> =
        savedPathPreferenceFlow(entryId)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * TASK-685 (GH #112): the Models-tab language filter's persisted
     * selection (the first-run favorite-seed target). The stored "" (an
     * explicit clear) maps to null here: the UI speaks "no filter", the
     * preference keeps the cleared-vs-untouched distinction the seed guards
     * on. Starts null; the first DataStore emission carries the seed or the
     * saved choice.
     */
    val modelFilterLanguage: StateFlow<String?> = preferencesManager.modelFilterLanguage
        .map { it?.takeIf(String::isNotEmpty) }
        // Review R1: the synchronous cache read seeds the initial value, so
        // a re-entered Models tab never flashes "All languages" over the
        // persisted favorite (the in-repo pattern at currentSummaryPrompt).
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            kotlinx.coroutines.runBlocking {
                preferencesManager.modelFilterLanguage.first()
                    ?.takeIf(String::isNotEmpty)
            },
        )

    /** TASK-685: a null selection records the explicit clear (""), never the untouched state. */
    fun setModelFilterLanguage(code: String?) {
        viewModelScope.launch { preferencesManager.saveModelFilterLanguage(code ?: "") }
    }

    private fun loadSavedModelPath() {
        viewModelScope.launch {
            activeModelRepository.activeModelFlow.collect { active ->
                val path = active.modelPath
                val name = active.modelName
                if (path.isNullOrBlank()) {
                    // No model selected for this backend: clear the active model display.
                    // Also clear statusMessage so a stale "ready" message from the previously
                    // active backend does not linger after a backend switch.
                    _activeModelLabel.value = null
                    _uiState.update { it.copy(modelPath = "", modelName = "", statusMessage = "") }
                } else {
                    // File-existence validation is backend-specific (directory vs file vs custom
                    // check). This when-block stays here because it drives the statusMessage, not
                    // because it dispatches preferences (that is now the repository's job).
                    // TASK-324: key on the registry descriptor instead of the backend-id strings,
                    // mirroring TranscriptionOrchestrator.ensureBackendLoaded. The registered LLM
                    // backend ("llm") and unknown ids (null descriptor) both fall to
                    // validateModelPath; catalog backends need an existing directory.
                    val descriptor = backendRegistry.byBackendId(active.backendId)
                    val isValid = when {
                        descriptor == null || BuiltInBackendIds.isLlm(active.backendId) -> validateModelPath(path)
                        else -> {
                            val dir = File(path)
                            dir.exists() && dir.isDirectory
                        }
                    }
                    // TASK-1164 slice 2: the display name comes from the
                    // repository's variant-aware derivation alone (the
                    // registry descriptor titles family plus variant, so a
                    // cohere row reads "Cohere Transcribe 2 Nano Italiano",
                    // the same form the History row renders). The
                    // TASK-1179 display mapper that composed the interim's
                    // llm-id state is deleted: the carry-over heals that
                    // state at every start, and a mid-session hand-copied
                    // bundle through the Gemma door keeps the llm id and
                    // the Gemma name by the accepted out-of-scope class.
                    val displayName = name ?: path.substringAfterLast("/")
                    val isLlm = BuiltInBackendIds.isLlm(active.backendId)
                    // The "in use" line only claims a model the files back:
                    // a saved path whose directory is gone must not assert
                    // itself above the very cards reporting it missing.
                    _activeModelLabel.value = if (isValid) displayName else null
                    _uiState.update {
                        it.copy(
                            modelPath = path,
                            modelName = displayName,
                            statusMessage = if (isValid) {
                                if (isLlm) ctx.getString(R.string.saved_model_found)
                                else ctx.getString(R.string.backend_model_ready, displayName)
                            } else {
                                if (isLlm) ctx.getString(R.string.saved_model_not_found)
                                else ctx.getString(R.string.backend_model_not_found, displayName)
                            }
                        )
                    }
                }
            }
        }
    }

    fun openFilePicker() {
        viewModelScope.launch {
            _filePickerEvent.emit(Unit)
        }
    }

    fun onModelSelected(context: Context, uri: Uri) {
        viewModelScope.launch {
            // Crashlytics (1.18.2 field sample, Samsung A73/Android 16):
            // viewModelScope.launch defaults to Main, and every resolver
            // touch below is I/O (the query is a cross-process round trip
            // for a cloud provider; the copy streams hundreds of MB), so
            // the whole import body runs on Dispatchers.IO and only the
            // uiState updates hop back to Main.
            val result: Pair<String?, String?> = withContext(Dispatchers.IO) {
                // TASK-304: cheap import-time gate before the copy work: only
                // the LiteRT-LM container formats load here, and anything
                // under the 1 MB floor the engine also enforces at load time
                // is a stub or a truncated download. Rejecting fast beats
                // failing deep in the native stack (LlmManager.kt's "model
                // is null"). moveToFirst + isNull discipline (code review):
                // without moveToFirst every pick crashes at position -1, and
                // SIZE is null-when-unknown (getLong would coerce it to 0 and
                // falsely reject a valid model from a size-unknown provider).
                val size = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (!c.moveToFirst()) return@use -1L
                    val sizeIdx = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    when {
                        sizeIdx < 0 -> -1L
                        c.isNull(sizeIdx) -> -1L
                        else -> c.getLong(sizeIdx)
                    }
                } ?: -1L
                if (size in 0 until 1L * 1024 * 1024) {
                    return@withContext null to ctx.getString(
                        R.string.model_import_invalid_file, "under 1 MB")
                }
                // Copy file to app-specific storage for reliable access.
                copyModelToAppStorage(context, uri) to null
            }
            val (path, reject) = result
            if (reject != null) {
                _uiState.update { it.copy(
                    status = ModelStatus.ERROR,
                    statusMessage = reject
                )}
                return@launch
            }
            if (path != null) {
                // TASK-552: path + backend persist together (the GH #23
                // rationale lives in ModelActivator.activateLlm now).
                modelActivator.activateLlm(File(path))

                val fileName = extractFileName(path)
                _uiState.update { it.copy(
                    modelPath = path,
                    modelName = fileName,
                    status = ModelStatus.UNLOADED,
                    statusMessage = ctx.getString(R.string.model_selected, fileName)
                )}
            } else {
                _uiState.update { it.copy(
                    status = ModelStatus.ERROR,
                    statusMessage = ctx.getString(R.string.model_copy_failed)
                )}
            }
        }
    }

    // ==================== LiteRT-LM URL import (TASK-373) ====================

    fun updateLitertLmUrl(url: String) {
        _uiState.update { it.copy(litertLmUrlInput = url) }
    }

    /** Lists the repo's .litertlm candidates; failures surface via snackbar, prefs untouched. */
    // Dispatchers.IO is mandatory here: listModels does a synchronous OkHttp call
    // and Robolectric does not enforce the main-thread network policy that turns
    // this into NetworkOnMainThreadException on a real device.
    fun listLitertLmModels(url: String) = viewModelScope.launch(Dispatchers.IO) {
        _uiState.update { it.copy(litertLmImporting = true) }
        runCatching { litertLmUrlImporter.listModels(url) }
            .fold(
                onSuccess = { candidates ->
                    _uiState.update {
                        it.copy(litertLmCandidates = candidates, litertLmImporting = false)
                    }
                },
                onFailure = { e ->
                    _uiState.update { it.copy(litertLmImporting = false) }
                    _snackbarEvent.tryEmit(
                        SnackbarEvent.Message(e.message ?: ctx.getString(R.string.litertlm_no_models)))
                })
    }

    fun dismissLitertLmCandidates() {
        _uiState.update { it.copy(litertLmCandidates = emptyList(), litertLmUrlInput = "") }
    }

    /**
     * Downloads the chosen .litertlm file and activates it: same persistence tail
     * as onModelSelected (GH #23 route 3), model_path + backend "llm".
     */
    fun importLitertLmFile(url: String, file: LitertLmFile) =
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(
                litertLmImporting = true,
                // Cleared at START, not completion: keeps the auto-import
                // LaunchedEffect (keyed on candidates.size) from re-firing on
                // tab switches mid-download and double-starting the transfer.
                litertLmCandidates = emptyList()) }
            val modelsDir = File(ctx.filesDir, "models")
            val token = tokenManager.getEffectiveToken()
            val result = litertLmUrlImporter.importFromUrl(
                url, file.fileName, file.sizeBytes,
                modelsDir = modelsDir,
                freeBytes = { modelsDir.usableSpace },
                token = token,
                download = { dlUrl, target, sizeBytes, authHeader ->
                    ResumeDownloadHelper.downloadWithResume(
                        DownloadConfig(
                            url = dlUrl,
                            tempFile = File(target.path + ".tmp"),
                            targetFile = target,
                            estimatedSizeBytes = sizeBytes,
                            authHeader = authHeader))
                })
            _uiState.update { it.copy(
                litertLmImporting = false,
                litertLmUrlInput = "") }
            result.fold(
                onSuccess = { downloaded ->
                    // TASK-552: the paired write lives in ModelActivator.activateLlm.
                    modelActivator.activateLlm(downloaded)
                    _uiState.update { it.copy(
                        modelPath = downloaded.absolutePath,
                        modelName = downloaded.name,
                        status = ModelStatus.UNLOADED,
                        statusMessage = ctx.getString(R.string.model_selected, downloaded.name)) }
                    _snackbarEvent.tryEmit(
                        SnackbarEvent.Message(ctx.getString(R.string.model_selected, downloaded.name)))
                },
                onFailure = { e ->
                    _snackbarEvent.tryEmit(
                        SnackbarEvent.Message(e.message ?: ctx.getString(R.string.litertlm_no_models)))
                })
        }

    private fun copyModelToAppStorage(context: Context, uri: Uri): String? {
        return try {
            val fileName = getFileNameFromUri(context, uri)
            val destFile = File(context.filesDir, "models/$fileName")
            destFile.parentFile?.mkdirs()

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }

            destFile.absolutePath
        } catch (e: Exception) {
            null
        }
    }

    private fun getFileNameFromUri(context: Context, uri: Uri): String {
        val cursor = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val nameIndex = it.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    return it.getString(nameIndex)
                }
            }
        }
        return "model_${System.currentTimeMillis()}.litertlm"
    }

    fun loadModel(context: Context) {
        val modelPath = _uiState.value.modelPath

        if (modelPath.isBlank()) {
            _uiState.update { it.copy(
                status = ModelStatus.ERROR,
                statusMessage = ctx.getString(R.string.no_model_selected)
            )}
            return
        }

        if (!validateModelPath(modelPath)) {
            _uiState.update { it.copy(
                status = ModelStatus.ERROR,
                statusMessage = ctx.getString(R.string.model_file_not_found, modelPath)
            )}
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(
                status = ModelStatus.LOADING,
                statusMessage = ctx.getString(R.string.model_loading)
            )}

            val result = llmManager.initialize(context, modelPath)

            result.fold(
                onSuccess = {
                    _uiState.update { it.copy(
                        status = ModelStatus.READY,
                        statusMessage = ctx.getString(R.string.model_ready_inference)
                    )}
                },
                onFailure = { error ->
                    _uiState.update { it.copy(
                        status = ModelStatus.ERROR,
                        statusMessage = ctx.getString(R.string.model_load_failed, error.message ?: "")
                    )}
                }
            )
        }
    }

    fun unloadModel() {
        backendManager.unloadAll()

        _uiState.update { it.copy(
            modelName = "",
            modelPath = "",
            status = ModelStatus.UNLOADED,
            statusMessage = ctx.getString(R.string.model_unloaded)
        )}
        Log.i(TAG, "Model unloaded manually")
    }

    fun clearError() {
        if (_uiState.value.status == ModelStatus.ERROR) {
            _uiState.update { it.copy(
                status = ModelStatus.UNLOADED,
                statusMessage = ""
            )}
        }
    }

    private fun validateModelPath(path: String): Boolean {
        val file = File(path)
        return file.exists() && file.isFile && file.length() > 0
    }

    private fun extractFileName(path: String): String {
        return File(path).name
    }

    /**
     * Called when the model is automatically unloaded due to inactivity timeout.
     */
    private fun onModelAutoUnloaded() {
        _uiState.update { it.copy(
            modelName = "",
            modelPath = "",
            status = ModelStatus.UNLOADED,
            statusMessage = ctx.getString(R.string.model_auto_unloaded)
        )}
    }

    /**
     * Called when the model is loaded externally (e.g., via ModelPreloadReceiver).
     * Updates the UI state to reflect the model is ready for inference.
     */
    private fun onModelExternallyLoaded(modelPath: String) {
        val modelName = extractFileName(modelPath)
        _uiState.update { it.copy(
            modelPath = modelPath,
            modelName = modelName,
            status = ModelStatus.READY,
            statusMessage = ctx.getString(R.string.model_externally_loaded)
        )}
    }

    /**
     * Starts a download for one catalog entry's variant via [ExtractionService].
     * The whole sherpa-onnx family (Parakeet, Whisper, Qwen3-ASR, Nemotron, GigaAM)
     * shares this single path; everything model-specific comes from the catalog.
     *
     * TASK-933: the registration and the restore-marker check share one
     * atomic update (the claimRestoreVariant invariant): a bundle restore
     * holding the variant refuses the download right here, with the error
     * slot carrying the reason and no service dispatched.
     */
    fun startDownload(entryId: String, variantName: String, dismissDialog: Boolean = false, initialState: DownloadState = DownloadState.Connecting("")) {
        var restoreInProgress = false
        var deprecated = false
        // TASK-1226 slice 3: an update owns the same service job key
        // (modelKey:variant); a fresh download dispatched now would cancel
        // it mid-flight. The card cannot offer the tap while the update
        // shows Downloading; this is the enforcement for the paths that
        // still reach here (a lingering confirm dialog). TASK-1352: the
        // refusal reads the shared holder's InProgress notice, written
        // synchronously at the tap and carried by the gesture sweep while
        // the transfer is live, so it holds for a rebuilt ViewModel too; a
        // plain double dispatch keeps its restart semantics (the service
        // cancels and restarts the job) and is deliberately NOT refused.
        if (revisionNoticesState.notices.value[RevisionNoticeUi.key(entryId, variantName)]
                is RevisionNoticeUi.InProgress) return
        // TASK-1222: the ONE enforcement point for retired variants. Every
        // download lane funnels here (the card button, the confirm dialog,
        // resumeDownload after a partial), so the refusal at this seam is
        // what actually closes the lane; the UI hiding is presentation.
        val refused = BundledCatalog.byId(entryId)?.variant(variantName)?.deprecated == true
        updateEntry(entryId) {
            if (variantName in it.restoringVariants) {
                restoreInProgress = true
                it.copy(
                    showDownloadDialog = if (dismissDialog) false else it.showDownloadDialog,
                    selectedVariant = variantName,
                    variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(errorMessage = ctx.getString(R.string.model_download_restore_active))
                    },
                )
            } else if (refused) {
                deprecated = true
                it.copy(
                    showDownloadDialog = if (dismissDialog) false else it.showDownloadDialog,
                    selectedVariant = variantName,
                    variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(errorMessage = ctx.getString(R.string.model_download_deprecated))
                    },
                )
            } else {
                it.copy(
                    showDownloadDialog = if (dismissDialog) false else it.showDownloadDialog,
                    selectedVariant = variantName,
                    variantDownloadStates = it.variantDownloadStates + (variantName to VariantDownloadState(
                        downloadState = initialState,
                        downloadProgress = 0f,
                        isDownloading = true,
                        errorMessage = null,
                        partialDownload = null
                    ))
                )
            }
        }
        if (restoreInProgress || deprecated) return

        val context = ctx
        val intent = ExtractionService.downloadIntent(context, entryId, variantName)
        // TASK-1352 (the update lane's onFailure, mirrored here): the
        // tap's synchronous slot write must not outlive a dispatch that
        // never reached the service; an unwound claim would keep the
        // card and the transfer guard reading a download that is not
        // running until process death. The slot's errorMessage is the
        // plain lane's error surface (the deprecated and restore
        // refusals use it).
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { e ->
                Log.w(TAG, "download dispatch failed for $entryId/$variantName", e)
                updateEntry(entryId) {
                    it.copy(variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                        copy(isDownloading = false, errorMessage = e.message)
                    })
                }
            }
    }

    /**
     * Resumes a partial catalog download.
     */
    fun resumeDownload(entryId: String, variantName: String) {
        updateEntry(entryId) { it.copy(
            variantDownloadStates = it.variantDownloadStates.updateVariant(variantName) {
                copy(partialDownload = null)
            }
        ) }
        startDownload(entryId, variantName)
    }

    /**
     * Clears a partial catalog download: the variant's dir (and any update
     * twins beside it, TASK-1351) goes, so the Models tab re-offers a clean
     * download.
     */
    fun clearPartialDownload(entryId: String, variantName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (refuseIfTransferActive(entryId, variantName,
                R.string.model_clear_transfer_active)) return@launch
            SherpaModelDownloader.of(entryId).clearPartialDownload(ctx, variantName)
            updateEntry(entryId) { it.copy(
                variantDownloadStates = it.variantDownloadStates - variantName,
                variantsNeedingExtraction = it.variantsNeedingExtraction - variantName,
            ) }
            detectPartialDownloads()
        }
    }

    /**
     * Clears an orphaned catalog model directory (partial extraction leftovers).
     * The partial download file is preserved so extraction can be retried.
     */
    fun clearOrphanedFiles(entryId: String, variantName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (refuseIfTransferActive(entryId, variantName,
                R.string.model_clear_transfer_active)) return@launch
            SherpaModelDownloader.of(entryId).deleteModel(ctx, variantName)
            updateEntry(entryId) { it.copy(orphanedVariants = it.orphanedVariants - variantName) }
            detectPartialDownloads()
        }
    }

    /**
     * TASK-1351 (condition a) / TASK-1355 (AC#1): the delete and clear
     * lanes' shared transfer-refusal seam - ONE predicate (a dir an
     * update or fresh download is actively writing is the transfer's,
     * and the twins beside it are the rollback's bytes) with each lane's
     * OWN message: the delete string's tail tells the user to delete
     * again, an instruction with no meaning on a Clear tap. True =
     * refused.
     */
    private fun refuseIfTransferActive(entryId: String, variantName: String, messageRes: Int): Boolean {
        if (!variantTransferInFlight(entryId, variantName)) return false
        _snackbarEvent.tryEmit(SnackbarEvent.Message(ctx.getString(messageRes)))
        return true
    }

    /**
     * Cancels a catalog model download.
     */
    fun cancelDownload(entryId: String, variantName: String) = cancelVariantDownload(
        entryId = entryId,
        variantName = variantName,
        cancelAction = { SherpaModelDownloader.of(entryId).cancel(variantName) },
        detectPartial = { context, v -> SherpaModelDownloader.of(entryId).detectPartialDownload(context, v) },
        getCurrentStates = { _catalogStates.value[entryId]?.variantDownloadStates ?: emptyMap() },
        applyUpdatedStates = { states -> updateEntry(entryId) { it.copy(variantDownloadStates = states) } }
    )

    /**
     * Uses a catalog model variant (switches the transcription backend to the entry id).
     */
    /**
     * TASK-365: activating a Gemma variant: resolve the FILE (the catalog
     * dir form first, the legacy flat form second) and activate the llm
     * backend on it (the generic model-path preference + the explicit llm
     * backend id, the pre-fold useDownloadedModel contract).
     */
    private suspend fun useGemmaVariant(context: android.content.Context, entryId: String, variantName: String?) {
        val entry = BundledCatalog.byId(entryId) ?: return
        val variant = entry.variant(variantName) ?: entry.defaultVariant
        val fileName = variant.files.firstOrNull()?.name
        val modelsDir = File(context.filesDir, entry.storageDir ?: "models")
        val file = fileName?.let {
            listOf(File(modelsDir, variant.dirName + File.separator + it), File(modelsDir, it))
                .firstOrNull(File::isFile)
        }
        if (file == null) {
            // TASK-1225: standalone snackbar titles ride the shared resolver
            // (a cohere variant title alone is a bare language name).
            val displayName = context.standaloneVariantTitle(entryId, variant.name)
            _snackbarEvent.tryEmit(SnackbarEvent.Message(
                context.getString(R.string.model_use_missing_files, displayName)))
            return
        }
        modelActivator.activateLlm(file)
        val displayName = context.standaloneVariantTitle(entryId, variant.name)
        val message = context.getString(R.string.model_selected_message, displayName)
        _uiState.update {
            it.copy(modelPath = file.absolutePath, modelName = displayName,
                status = ModelStatus.UNLOADED, statusMessage = message)
        }
        _snackbarEvent.tryEmit(SnackbarEvent.Message(message))
    }

    fun useModel(entryId: String, variantName: String) {
        viewModelScope.launch {
            val context = ctx
            // TASK-801: a variant present ONLY through a linked bundle import
            // (no on-disk catalog copy) activates THAT record via the external
            // path; a real download keeps the catalog ladder below, which also
            // keeps precedence when both exist. The record lookup runs first
            // (a StateFlow read): the disk probe only happens for variants a
            // record actually claims, so plain catalog taps stay IO-free up
            // to the ladder (B2, TASK-342).
            val linkedDir = BundledCatalog.byId(entryId)?.variant(variantName)?.dirName
            if (linkedDir != null) {
                val linked = linkedRecordFor(recordsProvider.records.value, LinkedCatalogRef(entryId, linkedDir))
                if (linked != null && !SherpaModelDownloader.of(entryId).isModelDownloaded(context, variantName)) {
                    activateExternalModel(linked)
                    return@launch
                }
            }
            // The catalog-state fallback is STALE (populated by an earlier scan), so its
            // path is disk-checked inside the activator; the first two resolutions read
            // the disk fresh and must stay free of extra IO (B2, TASK-342 device verification).
            // TASK-552: the activation core lives in ModelActivator (the
            // shortcut trampoline shares it); resolution ladder, the
            // backend+path writes, and the demotion clear are ONE
            // implementation.
            if (com.antivocale.app.transcription.BuiltInBackendIds.isLlm(entryId)) {
                // TASK-365: the Gemma entry rides its own activation lane
                // (the generic model-path preference + the llm backend id).
                // TASK-1164 slice 2: the Cohere entry left this lane for
                // the catalog activation below (one identity: backend id
                // cohere-transcribe plus the keyed variant directory, the
                // same pair the shortcut and the SPI already wrote); the
                // load side accepts the id and the slice-1 header probe
                // routes the speech2text bundle to the omni_runner exec
                // lane before any engine work.
                useGemmaVariant(context, entryId, variantName)
                return@launch
            }
            // TASK-1156: the tapped variant's SAVED copy wins when it still
            // validates (the ladder's range-review intent, extended to
            // legacy-layout copies). Without the preferred slot, a Use tap on
            // a legacy v3 card with a v4 storage copy would silently resolve
            // to v4 through the ladder's any-variant arm. One dir-stat set,
            // the same cost class as the linked arm's isModelDownloaded just
            // above (B2's budget tolerates the lane's own fresh reads).
            val savedPath = preferencesManager.sherpaModelPath(entryId).firstOrNull()
            val modelPath = modelActivator.activateCatalog(
                context, entryId, variantName, _catalogStates.value[entryId]?.modelPath,
                preferredPath = savedPath.takeIf { savedPathInfo(entryId, it)?.variantName == variantName })
            if (modelPath != null) {
                // TASK-1225: the same snackbar surface class as the cohere
                // arm rides the shared standalone title (byte-identical
                // here today, one derivation if a language-named family
                // ever joins the sherpa lane).
                val displayName = context.standaloneVariantTitle(entryId, variantName)
                val message = context.getString(R.string.model_selected_message, displayName)
                _uiState.update {
                    it.copy(
                        modelName = displayName,
                        status = ModelStatus.UNLOADED,
                        statusMessage = message
                    )
                }

                _snackbarEvent.tryEmit(SnackbarEvent.Message(message))
                llmManager.resetKeepAliveTimer()
                // TASK-1409 B2-fix2 (rule C): the set-aside banner's state
                // is sweep-derived, and the activator's explicit-choice
                // lift commits synchronously inside activateCatalog; the
                // re-derivation is what makes the banner disappear AT THE
                // TAP instead of surviving until the next unrelated sweep
                // (the device dump still showed it right after Retry).
                if (entryId == BuiltInBackendIds.TINYASR) {
                    refreshCatalogEntries()
                }
            } else {
                // No valid model directory resolved: previously a SILENT no-op, which
                // left the previous backend preference (possibly a dangling external id)
                // active while the user believed they had switched (TASK-342 defect 1).
                val displayName = context.standaloneVariantTitle(entryId, variantName)
                _snackbarEvent.tryEmit(SnackbarEvent.Message(
                    context.getString(R.string.model_use_missing_files, displayName)))
            }
        }
    }

    /**
     * Deletes a catalog model variant. When the deleted variant is the saved active one,
     * re-resolves the active path (auto-fallback) or clears the saved path and backend.
     */
    fun deleteModel(entryId: String, variantName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = ctx
            // TASK-1345: a delete confirmed while THIS variant is
            // downloading or its revision update is running corrupts the
            // transfer. On a fresh download it kills the install
            // mid-write; in the update's swap window (live renamed to
            // its -old twin, staging not yet renamed in) the
            // downloader's dir-gone postcondition answers TRUE, the
            // success arm below strips the card and clears the saved
            // path, and the staging rename plus the completion arm
            // resurrect the variant with its acceptance rows. Refused
            // BEFORE any file or record is touched; cancel stays the
            // way to stop the transfer.
            if (refuseIfTransferActive(entryId, variantName, R.string.model_delete_transfer_active)) {
                return@launch
            }
            // TASK-801 review (slice 2b): the linked-record arm precedes the
            // llm arm so a bundle import linked to the gemma dirName deletes
            // (or quarantines) the RECORD, not the file below it.
            val linkedDir = BundledCatalog.byId(entryId)?.variant(variantName)?.dirName
            if (linkedDir != null && !SherpaModelDownloader.of(entryId).isModelDownloaded(context, variantName)) {
                val linked = linkedRecordFor(recordsProvider.records.value, LinkedCatalogRef(entryId, linkedDir))
                if (linked != null) {
                    deleteExternalModel(linked)
                    // Review round: the linked arm's early return never
                    // touched the saved-path join, so a legacy-layout saved
                    // path validating as this same variant kept the card
                    // "installed" after the record delete. The reclaim is
                    // idempotent (no validating save = a plain no-op), so
                    // run it on this arm too before returning.
                    reclaimSavedPathVariant(context, entryId, variantName,
                        preferencesManager.sherpaModelPath(entryId).firstOrNull())
                    // TASK-1356 shape 1: the linked record vouched presence over
                    // externally wiped bytes; the discriminator judges the disk,
                    // not the record.
                    clearRevisionAcceptanceRowsWhenBytesGone(context, entryId, variantName)
                    return@launch
                }
            }
            if (com.antivocale.app.transcription.BuiltInBackendIds.isLlm(entryId)) {
                deleteGemmaVariant(context, entryId, variantName)
                return@launch
            }
            val downloader = SherpaModelDownloader.of(entryId)
            val success = downloader.deleteModel(context, variantName)
            if (success) {
                // TASK-1156 (AC#2): also reclaim a legacy-layout copy. When
                // the saved path validates as the deleted variant - the SAME
                // predicate the presence join used to vouch for the card -
                // that dir is this entry's this variant by exact name and
                // complete file set, so deleting it is the storage-dir
                // contract extended to the one location outside the storage
                // dir the app itself saved. The storage copy, when one
                // existed, is already gone above, so the validation cannot
                // re-delete it. One preference read serves this check and
                // the fallback arm below (nothing writes it in between).
                val savedPath = preferencesManager.sherpaModelPath(entryId).firstOrNull()
                reclaimSavedPathVariant(context, entryId, variantName, savedPath)
                val variant = BundledCatalog.byId(entryId)?.variant(variantName)
                // TASK-1356 shape 3: AFTER the reclaim, so a failed reclaim
                // (the live copy the delete could not remove) keeps its rows.
                clearRevisionAcceptanceRowsWhenBytesGone(context, entryId, variantName, savedPath)
                updateEntry(entryId) { it.copy(
                    downloadedVariants = it.downloadedVariants - variantName,
                    variantsNeedingExtraction = it.variantsNeedingExtraction - variantName,
                    orphanedVariants = it.orphanedVariants - variantName,
                ) }
                // Re-resolve the active path; if the deleted variant was the saved one, fall back.
                // TASK-1156 review: the join's fallback applies here too -
                // deleting a variant that was NOT the saved one (a storage
                // copy beside a legacy-layout save) must leave the card's
                // path slot pointing at the still-valid saved copy.
                val activePath = SherpaModelManager.of(entryId).resolveActiveModelPath(context)
                    ?: savedPathInfo(entryId, savedPath)?.path
                // The saved-variant predicate, hoisted (TASK-1319): one
                // spelling for the guard and the arm below.
                val deletedVariantWasSaved =
                    variant != null && savedPath != null && savedPath.contains(variant.dirName)
                // TASK-1319: the fallback above answers catalog order with no
                // language check, and every Cohere variant is a distinct
                // single-language bundle, so saving it unchanged would decode
                // the user's language with the wrong model. The rule judges a
                // SIBLING TAKEOVER only (the deleted variant WAS the saved
                // one): when the deleted variant was not the saved one, the
                // resolved path may be the incumbent saved variant itself,
                // which the rule has no business judging and the card slot
                // keeps its plain re-resolution. A takeover on the COHERE
                // entry is accepted only through the SAME shared-language
                // rule the orchestrator's corrupt-bundle heal rides
                // (CohereVariantLanguages, TASK-1177 born, ONE copy); an
                // incompatible sibling means NO fallback, and the arm below
                // takes its no-model branch exactly as a null resolution
                // does. Every other entry keeps the plain fallback.
                val fallbackPath = if (variant != null && deletedVariantWasSaved &&
                    BuiltInBackendIds.isCohereTranscribe(entryId)) {
                    // deletedVariantWasSaved already implies variant != null;
                    // the re-check exists for the smart cast.
                    activePath?.takeIf { candidate ->
                        CohereVariantLanguages.siblingSharesLanguage(
                            variant.dirName, File(candidate).name)
                    }
                } else {
                    activePath
                }
                if (deletedVariantWasSaved) {
                    if (fallbackPath != null) {
                        preferencesManager.saveSherpaModelPath(entryId, fallbackPath)
                        // TASK-1358 (review F3): the user-initiated delete
                        // supersedes any heal debt: the visible model change
                        // was their own action, and a stale flag would stamp
                        // the NEXT row naming the deleted variant's drift.
                        preferencesManager.clearHealedPathDrift(entryId)
                    } else {
                        preferencesManager.clearSherpaModelPath(entryId)
                        _uiState.update { it.copy(modelPath = "", modelName = "") }
                        // TASK-738 review: suspend form, ordered before the
                        // shortcut refresh below (same contract as the LLM site).
                        shareTargetManager.onModelDeletedNow(entryId)
                        shareShortcutManager.refresh()
                        // TASK-761: the entry has no loadable variant left;
                        // a pin on it would dead-end every two-pass refine
                        // load (the accurate side resolves to nothing).
                        preferencesManager.clearRefinementPinIfNaming(entryId)
                        // TASK-1358: the entry's deletion drops its drift
                        // flag too (a deleted entry keeps no warning debt).
                        preferencesManager.clearHealedPathDrift(entryId)
                    }
                }
                updateEntry(entryId) { it.copy(modelPath = fallbackPath) }
                // TASK-1225: the standalone delete snackbar rides the shared
                // resolver (a cohere variant title alone is a bare language name).
                val displayName = context.standaloneVariantTitle(entryId, variantName)
                _snackbarEvent.tryEmit(SnackbarEvent.Message(context.getString(R.string.catalog_model_deleted, displayName)))
            }
        }
    }

    /**
     * The LIVE-transfer signals the sweep's carry and the delete guard
     * share (TASK-1352): the ONE owner ([ExtractionService.isTransferInFlight],
     * process lifetime, both lanes) plus the same-ViewModel pre-claim
     * marker (the slot's isDownloading). [variantTransferInFlight] adds
     * the notice leg on top; the sweep must NOT (a stale notice whose
     * transfer is gone is what the carry's liveness requirement heals).
     */
    private fun liveTransferSignal(entryId: String, variantName: String): Boolean =
        ExtractionService.isTransferInFlight(entryId, variantName) ||
            _catalogStates.value[entryId]?.variantDownloadStates
                ?.get(variantName)?.isDownloading == true

    /**
     * TASK-1345: the ONE delete-lane transfer guard. Every confirm path
     * funnels through [deleteModel] (the card dialog, a dialog lingering
     * from before the transfer started, and the debug SPI's dialog
     * confirm through [com.antivocale.app.testing.DialogSpiBridge]), so
     * this predicate is the single refusal seam. TASK-1352 named the ONE
     * owner of the in-flight signal and demoted the rest to pre-claim
     * markers:
     * - the OWNER is [ExtractionService.isTransferInFlight], the
     *   service's own active-jobs map lifted to its companion: process
     *   lifetime, BOTH lanes (fresh download and revision update, which
     *   share the job key), and readable without this ViewModel having
     *   started the transfer (a download crossing a ViewModel
     *   recreation, the debug SPI's direct dispatch: the 2026-12-29
     *   device finding where an SPI-started download was deleted
     *   mid-flight and died as a misleading verification failure). It
     *   holds from the service job's launch until after its terminal
     *   emission;
     * - the variant slot's isDownloading is the PRE-CLAIM marker, set
     *   synchronously by [startDownload] and [startRevisionUpdate], and
     *   RE-DERIVED true by every active-state progress emission in both
     *   lanes (the payload is the evidence the transfer runs), so a
     *   rebuilt ViewModel's replayed progress keeps it honest after a
     *   recreation;
     * - the shared holder's InProgress notice (survives ViewModel
     *   recreation since TASK-1346) is the update lane's other
     *   pre-claim marker; the gesture sweep now CARRIES it while the
     *   service signal says the transfer is live, so the rebuilt
     *   ViewModel's first sweep no longer drops it.
     * Boundary, stated: a ViewModel recreated inside the pre-dispatch
     * window (tap to service claim) plus a gesture sweep in that same
     * instant can still drop the notice before the service claims the
     * key; before TASK-1352 a plain download started outside the
     * ViewModel had no guard there at all. A stale InProgress (service
     * died without a terminal emission) fails CLOSED for the delete and
     * now heals at the FIRST gesture sweep in any ViewModel (the carry
     * requires a live service signal, so a dead transfer's notice
     * drops), where the per-instance-latch design healed only at
     * process death.
     * The slot's downloadState is deliberately NOT a signal: the
     * terminal cancel/error arms clear isDownloading but leave the last
     * active state in the slot, so a state-based leg would refuse every
     * legitimate post-cancel delete (the cancel-path test pins this).
     */
    private fun variantTransferInFlight(entryId: String, variantName: String): Boolean =
        liveTransferSignal(entryId, variantName) ||
            (revisionNoticesState.notices.value[RevisionNoticeUi.key(entryId, variantName)]
                is RevisionNoticeUi.InProgress)

    /**
     * TASK-1156 (AC#2): deletes the saved-path copy of [variantName] when it
     * validates as exactly that variant (see [savedPathInfo]), plus the
     * parent when the variant delete leaves it empty - the pre-swap storage
     * root (files/gigaam-v3), never the entry's live storage dir or files/
     * itself. No-ops on a null, dangling or non-validating preference, so a
     * stale preference (the TASK-743 class) deletes nothing.
     */
    private fun reclaimSavedPathVariant(context: Context, entryId: String, variantName: String, savedPath: String?) {
        val path = savedPath ?: return
        if (savedPathInfo(entryId, path)?.variantName != variantName) return
        val manager = SherpaModelManager.of(entryId)
        if (!manager.deleteModel(path)) return
        File(path).parentFile?.takeIf { parent ->
            // list() answers null on an IO error, not empty: only an
            // OBSERVED-empty listing may reclaim the parent.
            parent.isDirectory && parent.list()?.isEmpty() == true &&
                parent != manager.getModelStorageDir(context) &&
                parent != context.filesDir
        }?.delete()
    }

    /**
     * TASK-365: deleting a Gemma variant. Both layouts are deleted (the
     * catalog dir form and the legacy flat file), and when the deleted file
     * was the ACTIVE model path the generic preference clears and the
     * share/shortcut/refinement cleanup runs, exactly the sherpa arm's
     * no-dangling-preference contract.
     */
    private suspend fun deleteGemmaVariant(
        context: android.content.Context,
        entryId: String,
        variantName: String,
    ) {
        val entry = BundledCatalog.byId(entryId) ?: return
        val variant = entry.variant(variantName) ?: return
        val fileName = variant.files.firstOrNull()?.name ?: return
        val modelsDir = File(context.filesDir, entry.storageDir ?: "models")
        val candidates = listOf(
            File(modelsDir, variant.dirName + File.separator + fileName),
            File(modelsDir, fileName))
        val activePath = preferencesManager.modelPath.firstOrNull()
        val activeFile = activePath?.let { File(it) }
        var deletedAny = false
        var wasActive = false
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            // The delete must SUCCEED to count: a locked/fused file reports
            // failure and the card keeps its Downloaded state (a confirmed
            // delete that deleted nothing is the class this arm exists to
            // avoid). Canonical compare: other flows may have written a
            // non-canonically spelled path.
            val removed = candidate.delete()
            if (removed) deletedAny = true
            if (activeFile != null && sameFile(candidate, activeFile)) wasActive = true
        }
        updateEntry(entryId) { it.copy(
            downloadedVariants = it.downloadedVariants - variantName,
            modelPath = if (wasActive) null else it.modelPath,
        ) }
        // The deleted variant was the ACTIVE one: fall back to another
        // downloaded Gemma variant when one exists, otherwise deactivate the
        // llm lane entirely (path cleared, backend to the default: no
        // auto-fallback ladder exists here, unlike sherpa).
        if (wasActive) {
            val remaining = entry.variants.firstOrNull { v ->
                v.name != variantName && v.name in (
                    _catalogStates.value[entryId]?.downloadedVariants ?: emptySet())
            }?.let { v ->
                val fname = v.files.firstOrNull()?.name
                fname?.let { fname ->
                    listOf(File(modelsDir, v.dirName + File.separator + fname), File(modelsDir, fname))
                        .firstOrNull(File::isFile)
                }
            }
            if (remaining != null) {
                modelActivator.activateLlm(remaining)
            } else {
                modelActivator.deactivateLlm()
                _uiState.update { it.copy(modelPath = "", modelName = "") }
                shareTargetManager.onModelDeletedNow(entryId)
                shareShortcutManager.refresh()
                preferencesManager.clearRefinementPinIfNaming(entryId)
            }
        }
        // TASK-1351 (condition a): the dir-form delete consumes its update
        // twins (the downloader's deleteModel arms do this themselves; this
        // lane deletes files by hand), even when the file was already gone
        // and only the twins remain (code-review F7).
        com.antivocale.app.data.download.UpdateDirNames.deleteTwinsOf(
            File(modelsDir, variant.dirName))
        // TASK-1356 shape 2: AFTER the twin sweep, so consumed twins count
        // as bytes gone.
        clearRevisionAcceptanceRowsWhenBytesGone(context, entryId, variantName)
        if (deletedAny) {
            // TASK-1225: the standalone delete snackbar rides the shared
            // resolver (a cohere variant title alone is a bare language name).
            val displayName = context.standaloneVariantTitle(entryId, variantName)
            _snackbarEvent.tryEmit(SnackbarEvent.Message(context.getString(R.string.catalog_model_deleted, displayName)))
        }
    }

    private fun sameFile(a: File, b: File): Boolean = try {
        a.canonicalPath == b.canonicalPath
    } catch (_: Exception) {
        a.absolutePath == b.absolutePath
    }

    // ==================== Catalog Confirmation Dialogs ====================

    fun showDownloadDialog(entryId: String, variantName: String) {
        updateEntry(entryId) { it.copy(showDownloadDialog = true, selectedVariant = variantName) }
    }

    fun dismissDownloadDialog(entryId: String) {
        updateEntry(entryId) { it.copy(showDownloadDialog = false) }
    }

    fun confirmDownload(entryId: String) {
        val state = _catalogStates.value[entryId] ?: return
        val variant = state.selectedVariant ?: return
        // TASK-395 follow-up: per-model RAM warning on the CATALOG path too (the
        // Gemma-only wiring left the heaviest sherpa models unwarned).
        val catalogVariant = com.antivocale.app.data.catalog.BundledCatalog
            .byId(entryId)?.variant(variant)
        if (catalogVariant != null &&
            !DeviceCompatibility.hasRamForModel(ctx, catalogVariant.estimatedSizeMB)) {
            Log.w(TAG, "Device RAM below the estimated budget for $variant " +
                "(${catalogVariant.estimatedSizeMB}MB * headroom); proceeding with warning")
            _snackbarEvent.tryEmit(SnackbarEvent.Message(
                ctx.getString(R.string.model_ram_warning, variant)))
        }
        val needsExtraction = state.variantsNeedingExtraction.contains(variant)
        startDownload(
            entryId,
            variant,
            dismissDialog = true,
            initialState = if (needsExtraction) DownloadState.Extracting(0, 0) else DownloadState.Connecting("")
        )
    }

    fun showDeleteDialog(entryId: String, variantName: String) {
        updateEntry(entryId) { it.copy(showDeleteDialog = true, variantToDelete = variantName) }
    }

    /**
     * TASK-1315: the delete-confirm dialog's active-model predicate, the
     * ONE derivation (the ModelTab render site and the debug SPI's dialog
     * op both read it, so the SPI's arm readback cannot drift from what
     * the user sees). Blocked = transcribing on the ACTIVE model's
     * variant: the saved-path arm requires the ENTRY to own the active
     * model, the linked external-record arm keys on the variant's backend
     * id, exactly the two conjuncts the render site ran.
     */
    fun isDeleteVariantActive(entryId: String, variantName: String?): Boolean {
        val variant = variantName?.takeIf { it.isNotBlank() }
            ?.let { CatalogVariantUi.of(entryId, it) } ?: return false
        val isEntryActive = activeBackendId.value == entryId
        val savedPath = lastCombinedSavedPaths.get()[entryId]
        return (isEntryActive && savedPath?.endsWith(variant.dirName) == true) ||
            activeBackendId.value == _catalogStates.value[entryId]
                ?.linkedVariantBackendIds?.get(variant.dirName)
    }

    fun dismissDeleteDialog(entryId: String) {
        updateEntry(entryId) { it.copy(showDeleteDialog = false, variantToDelete = null) }
    }

    fun confirmDelete(entryId: String) {
        val state = _catalogStates.value[entryId] ?: return
        val variant = state.variantToDelete ?: return
        updateEntry(entryId) { it.copy(showDeleteDialog = false) }
        deleteModel(entryId, variant)
    }

    // ==================== External models (v2a) ====================

    /** Import progress for the external-models section (one import at a time). */
    sealed class ExternalImportState {
        /** The retry closure when THIS state carries one (Error, Cancelled);
         *  null everywhere else. One accessor instead of two parallel when
         *  mappings re-extracting the same property (simplify round). */
        open val retry: (() -> Unit)? get() = null

        data object Idle : ExternalImportState()

        /** TASK-398: URL imports report per-file download progress; the folder path
         *  stays on the no-arg shape (no download to report). */
        data class Importing(
            val fileName: String = "",
            val fileIndex: Int = 0,
            val fileCount: Int = 0,
            val bytes: Long = 0,
            val totalBytes: Long = 0,
            val progress: Float = 0f,
        ) : ExternalImportState()

        /**
         * TASK-969 level 2: [retry] re-dispatches the URL import that died
         * (the ladder is exhausted at this point) with the SAME params the
         * dialog passed, captured as a lambda AT DISPATCH TIME: the closure
         * is compiler-forced complete, so a future param added to
         * importExternalFromUrl can never be silently dropped from the
         * retry the way a mirrored params data class was twice caught
         * doing (options and ctcModelType both fell to defaults in review
         * of the first draft). A retried import that fails again attaches
         * a fresh closure of the same params, so the affordance re-arms.
         * Null when the failure was not a URL import (folder, bundle).
         * Session-scoped: the state dies with the ViewModel and any later
         * import overwrites it.
         */
        data class Error(val message: String, override val retry: (() -> Unit)? = null) : ExternalImportState()

        /**
         * TASK-979: the user-chosen stop. Same retry closure contract as
         * [Error], but it is NOT a failure: the renderer shows the bare
         * message, not the "Import failed: ..." wrapper, and without the
         * error color (a cancel the user picked must not read as something
         * breaking). The retry RE-DISPATCHES the same import from scratch:
         * the cancel's cleanup deletes the partial dir, so this is not a
         * byte-level resume (review finding; the Range machinery only
         * resumes within one ladder's attempts). Folder/bundle cancels
         * (no closure) go straight to [Idle] instead of this state.
         */
        data class Cancelled(val message: String, override val retry: (() -> Unit)? = null) : ExternalImportState()
    }

    private val _externalImportState = MutableStateFlow<ExternalImportState>(ExternalImportState.Idle)
    val externalImportState: StateFlow<ExternalImportState> = _externalImportState.asStateFlow()

    /**
     * Full external inventory for the section cards: TASK-640 quarantined
     * records must stay listed and deletable (the notification points here),
     * so this reads recordsFlow, not the loadability-filtered
     * validRecordsFlow.
     */
    /** TASK-965/TASK-1023: the imported cards' ONE state: the record list,
     *  the wiped-id set, and the recover-or-forget names all derive from a
     *  SINGLE emission (two independent stateIn chains on the same
     *  DataStore key update out of order). The names apply the repairer's
     *  PURE candidate predicate, never the public scan whose dead-set
     *  pruning WRITE does not belong in a UI derivation. Stats run off-main
     *  (flowOn Default, the records provider's own discipline). */
    val externalModelState: StateFlow<ExternalModelsState> =
        combine(
            externalModelStore.recordsFlow,
            preferencesManager.wipedRepairDeadSources,
        ) { records, dead ->
            // TASK-1159: the body lives in deriveExternalModelsState, the
            // one derivation the debug readback shares.
            deriveExternalModelsState(records, dead, externalModelStore::isLoadable)
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ExternalModelsState())

    /**
     * The Models-tab active backend id, for card active-state keyed on
     * identity (not display name). The RAW persisted id: TASK-1164 slice 2
     * made the persisted id the card identity for every door (a Cohere
     * selection persists cohere-transcribe through the Models tab too, the
     * pair the shortcut already wrote), retiring the TASK-1179 display
     * mapper that re-derived the cohere id from the llm lane's path.
     */
    val activeBackendId: StateFlow<String> =
        preferencesManager.transcriptionBackend
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000),
                PreferencesManager.DEFAULT_TRANSCRIPTION_BACKEND)

    /**
     * TASK-675: the demoted set (backend ids that decoded empty while speech
     * was present). The Model tab renders the honest one-line reason on these
     * cards and the curated recommendations skip them; it never gates manual
     * selection.
     */
    val demotedBackendIds: StateFlow<Set<String>> =
        silentModelDemoter.demotedBackends
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /**
     * TASK-675: the first-run auto-selection arm (a download or import that
     * lands while nothing is active) must skip demoted models; the user's
     * explicit pick is the only thing that re-enables one. One internal seam
     * so the skip rule is pinned by a unit test (the service progress flow
     * itself is not emittable from tests).
     */
    internal fun autoSelectIfNotDemoted(backendId: String, select: suspend () -> Unit) {
        viewModelScope.launch {
            if (!silentModelDemoter.isDemoted(backendId)) select()
        }
    }

    /**
     * TASK-681: the LAN-offload service card's state, collected from the
     * registry descriptor's path flow (the ONE owner of the
     * enabled-and-configured rule; null while off, so no card, no selection
     * surface). The endpoint doubles as the card's service line.
     */
    val remoteOmnivoiceEndpoint: StateFlow<String?> =
        (backendRegistry.byBackendId(com.antivocale.app.transcription.RemoteOmnivoiceBackend.BACKEND_ID)
            ?.modelPathFlow(preferencesManager)
            ?: kotlinx.coroutines.flow.flowOf(null))
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * TASK-681: selects the LAN-offload backend (the Use action on the
     * service card). The card only renders while the service is enabled and
     * configured, so no guard is duplicated here.
     */
    fun useRemoteOmnivoice() {
        viewModelScope.launch {
            modelActivator.activateRemote()
            _uiState.update {
                it.copy(
                    modelName = ctx.getString(R.string.remote_omnivoice_name),
                    status = ModelStatus.UNLOADED,
                    statusMessage = ctx.getString(
                        R.string.model_selected_message, ctx.getString(R.string.remote_omnivoice_name)),
                )
            }
        }
    }
    /**
     * TASK-925 (GH #124 reopen 2): every .zip child of the picked folder,
     * full list. Binder work on IO inside the importer; the UI branch
     * decides (none = folder import, one = that bundle, several = the
     * one-tap chooser). Replaces TASK-796 round 3's singleOrNull gate,
     * which left a several-zips folder to the misleading folder-import
     * error.
     */
    suspend fun zipChildren(context: Context, treeUri: Uri): List<Uri> =
        externalModelImporter.bundleZipChildren(context, treeUri)

    /**
     * TASK-925: the chooser row's label for one bundle candidate. The
     * DocumentFile query swallows provider failures, so the fallbacks keep
     * this never-throw (an unresolvable row must not kill the chooser).
     */
    suspend fun bundleZipDisplayName(context: Context, uri: Uri): String =
        withContext(Dispatchers.IO) {
            DocumentFile.fromSingleUri(context, uri)?.name
                ?: uri.lastPathSegment ?: uri.toString()
        }


    /** TASK-513: lists a picked SAF folder and detects the family, so the
     *  import dialog can prefill it instead of failing a transducer-shaped
     *  validation on a valid Canary/Whisper/CTC/SenseVoice set. */
    suspend fun detectExternalFamily(context: Context, treeUri: Uri): ModelFamilyDetector.Result =
        withContext(Dispatchers.IO) {
            ModelFamilyDetector.detect(externalModelImporter.listTreeFileNames(context, treeUri))
        }

    /**
     * Folder import (SAF): the primary v2a entry. modelType is NOT passed for
     * non-CTC families: the importer's family-aware resolveModelType governs
     * (a stale UI string persisted on a non-transducer record is the bug that
     * rule prevents). CTC has no safe default, so its subtype is explicit.
     */
    fun importExternalFromFolder(
        context: Context,
        treeUri: Uri,
        family: ModelFamily,
        ctcModelType: String = ModelFamilySupport.CTC_TYPE_NEMO,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
    ) = runExternalImport("External folder", onProgress = null) {
        ModelBundleTransfer.Outcome.Imported(externalModelImporter.importFromTreeUri(
            context, treeUri,
            modelType = ctcModelType(family, ctcModelType),
            family = family, options = options, languages = languages))
    }

    /**
     * TASK-933: atomically refuses-and-claims [variantName] for a bundle
     * restore. The in-flight-download check and the restore marker flip
     * inside ONE _catalogStates update, the same domain the download
     * start registers in: whichever side moves second sees the other's
     * marker and loses, so no download can start on the variant dir
     * between the restore's check and its landing (and vice versa). The
     * returned handle clears the marker; restoreBuiltin closes it when
     * the landing ends either way. internal for the restore/ordering
     * test, like the service's notification-band constant.
     */
    internal fun claimRestoreVariant(entryId: String, variantName: String): AutoCloseable {
        var downloadActive = false
        updateEntry(entryId) { state ->
            if (state.variantDownloadStates[variantName]?.isDownloading == true) {
                downloadActive = true
                state
            } else {
                state.copy(restoringVariants = state.restoringVariants + variantName)
            }
        }
        if (downloadActive) {
            throw ModelBundleTransfer.DownloadActiveException(entryId, variantName)
        }
        return AutoCloseable {
            updateEntry(entryId) { state ->
                state.copy(restoringVariants = state.restoringVariants - variantName)
            }
        }
    }

    /**
     * TASK-742 (GH #124): the offline-transfer bundle import. The codec
     * verifies every sha256 into a staging dir under cacheDir (outside the
     * orphan sweep's filesRoot), the parsed record params come from the
     * codec (ONE owner of the manifest vocabulary). TASK-924: a bundle
     * whose bytes match this device's catalog variant restores onto the
     * built-in card (no record); every other bundle rides the SAME
     * importFromDirectory core as a folder import, so residency/records
     * stay coherent and the startup sweep cannot eat the result. A failure
     * surfaces through the same error channel as every external import.
     */
    fun importExternalFromBundle(context: Context, bundleUri: Uri) =
        runExternalImport("Bundle", onProgress = null) {
            // TASK-761/796: since round 3 the bundle arrives through the
            // FOLDER picker; the caller releases the persisted read grant
            // before invoking this, so the one-shot read rides the
            // picker's transient grant again (nothing persists).
            // TASK-931: staging, the identity pass, and the restore/external
            // routing live in the shared transfer core; this stays the SAF
            // shell plus the UI-state wiring.
            val input = context.contentResolver.openInputStream(bundleUri)
                ?: error("cannot open the selected bundle")
            input.use {
                com.antivocale.app.data.ModelBundleTransfer.importBundle(
                    context, it, externalModelImporter,
                    claimRestoreVariant = ::claimRestoreVariant,
                    noFamilyError = ctx.getString(R.string.bundle_restore_unsupported),
                )
            }
        }

    /**
     * TASK-761 (review triage): the offline-transfer bundle export (GH
     * #124). Streams up to ~1GB through SAF, so it runs on
     * viewModelScope + IO like the import arm (a compose scope would
     * cancel it mid-zip when the tab leaves composition). Errors surface
     * as a log and a toast-free no-op: the share can be retried, the
     * model is untouched.
     */
    fun exportBundle(
        uri: Uri,
        dir: File,
        entry: CatalogEntry,
        variant: CatalogVariantUi,
    ) = viewModelScope.launch(Dispatchers.IO) {
        try {
            ctx.contentResolver.openOutputStream(uri)?.use { out ->
                // TASK-931: the metadata rules and the zip live in the
                // shared transfer core (the debug SPI exports the same
                // bytes through the same code).
                com.antivocale.app.data.ModelBundleTransfer.export(
                    dir, entry, variant.variantName,
                    // TASK-1225: the transfer metadata's standalone title
                    // rides the shared resolver (a cohere variant title
                    // alone is a bare language name).
                    displayName = ctx.standaloneVariantTitle(entry.id, variant.variantName),
                    variantDirName = variant.dirName,
                    appVersion = BuildConfig.VERSION_NAME, out = out)
            } ?: error("cannot open export target $uri")
            Log.i(TAG, "Model bundle exported: ${dir.name} -> $uri")
        } catch (e: Exception) {
            Log.w(TAG, "Model bundle export failed", e)
        }
    }

    /** Catalog-pick import: the ONE entry point both dialog sites use. The
     *  entry's metadata rides the import for BOTH dialects: languages reach a
     *  schema-1 manifest record from the index (the manifest has none) and a
     *  legacy entry-JSON record from its own document (TASK-820), while the
     *  name, licence, and streaming flag merge over whatever the fetched
     *  document declares. */
    fun importExternalFromCatalogEntry(entry: ExternalCatalog.CatalogEntry) =
        importExternalFromUrl(
            entry.entryUrl, entry.family, languages = entry.languages,
            displayName = entry.name, licence = entry.licence,
            streaming = entry.streaming)

    /** URL import: a HuggingFace repo URL, a catalog-entry JSON URL, or a
     *  schema-1 CDN manifest URL. [displayName], [licence] and [streaming]
     * carry the community-index metadata of an index pick; they merge over
     * the manifest-derived values and mean nothing to the repo arm. */
    fun importExternalFromUrl(
        url: String,
        family: ModelFamily,
        ctcModelType: String = ModelFamilySupport.CTC_TYPE_NEMO,
        options: Map<String, String> = emptyMap(),
        languages: List<String> = emptyList(),
        displayName: String? = null,
        licence: String? = null,
        streaming: Boolean = false,
    ): Unit = runExternalImport("External URL",
        // The explicit Unit breaks the inference recursion the retry
        // closure creates (the closure calls this function, whose return
        // type the closure's own type would depend on).
        onProgress = { index, count, name, bytes, total ->
            _externalImportState.value = ExternalImportState.Importing(
                fileName = name, fileIndex = index, fileCount = count,
                bytes = bytes, totalBytes = total,
                progress = if (total > 0) bytes.toFloat() / total else 0f)
        },
        // TASK-969 level 2: a failed URL import leaves no record and no
        // partial dir (the cleanup), so the Retry affordance re-dispatches
        // through this closure, captured at the one site that holds the
        // params (see Error.retry for why a lambda, not a params copy).
        retry = {
            importExternalFromUrl(
                url, family, ctcModelType, options,
                languages = languages, displayName = displayName,
                licence = licence, streaming = streaming)
        }) { onProgress ->
        ModelBundleTransfer.Outcome.Imported(externalModelImporter.importFromUrlWithMetadata(
            url,
            displayName = displayName,
            licence = licence,
            modelType = ctcModelType(family, ctcModelType),
            options = options,
            family = family, languages = languages,
            streaming = streaming,
            onProgress = onProgress))
    }

    /** Only CTC takes an explicit modelType (it selects the sherpa config subtype);
     *  every other family passes null so the importer default applies. */
    private fun ctcModelType(family: ModelFamily, ctcModelType: String): String? =
        if (family == ModelFamily.CTC) ctcModelType else null

    /** Serializes external imports: the progress slot is a single StateFlow,
     *  so two overlapping imports would mask each other's state; a second
     *  import waits its turn and re-arms the indicator when its turn comes
     *  (the write happens inside the lock, after the predecessor's terminal
     *  state). The store's own mutation lock (ExternalModelStore.mutate)
     *  covers record safety against deletes and updateDir. */
    private val externalImportMutex = Mutex()

    /** TASK-979: the in-flight import's Job (the cancel handle; null when
     *  idle). Written ONLY by dispatch (main) and cancelExternalImport
     *  (main); the terminal arms deliberately never write it (a queued
     *  import may already hold the field). @Volatile anyway: the IO
     *  coroutine's cancel machinery reads the job's state cross-thread. */
    @Volatile
    private var externalImportJob: kotlinx.coroutines.Job? = null

    /** Shared import scaffolding: progress state, IO dispatching, and the failure tail.
     *  [onProgress] is handed to the block so URL imports can stream download telemetry
     *  into the state (TASK-398); null for the folder path (nothing to report).
     *  [retry] (TASK-969 level 2) rides a URL import's re-dispatch closure
     *  onto the terminal Error state; null for the non-URL paths.
     *  TASK-924: the success payload is the [ModelBundleTransfer.Outcome] pair:
     *  an external record, or a builtin restore that wrote no record. */
    private fun runExternalImport(
        label: String,
        onProgress: ((Int, Int, String, Long, Long) -> Unit)?,
        retry: (() -> Unit)? = null,
        block: suspend ((Int, Int, String, Long, Long) -> Unit) -> ModelBundleTransfer.Outcome,
    ) {
        val noop: (Int, Int, String, Long, Long) -> Unit = { _, _, _, _, _ -> }
        viewModelScope.launch(Dispatchers.IO) {
            externalImportMutex.withLock {
                _externalImportState.value = ExternalImportState.Importing()
                runCatching { block(onProgress ?: noop) }
                    .fold(
                        onSuccess = { outcome ->
                            // TASK-979 review round 2: a cancel landing in the
                            // suspension-free tail (the multi-GB sha256 pass)
                            // races a block that COMPLETED and REGISTERED the
                            // record. Reporting that as cancelled (an earlier
                            // draft did) hides an installed model behind a
                            // Retry that would re-download it whole; success
                            // is the truthful terminal state, at worst a
                            // "Imported" snackbar the user did not expect.
                            _externalImportState.value = ExternalImportState.Idle
                            // TASK-979: the job field is deliberately NOT
                            // cleared by the terminal arms: a queued import
                            // may already have overwritten it (a fast
                            // double-dispatch before the buttons' Importing
                            // gate recomposes), and clearing here would
                            // wipe the live handle; a stale handle is
                            // harmless (cancelling a completed job is a
                            // no-op). Known corner, documented (code-review
                            // round): with A running on the mutex and B
                            // queued, the handle points at B, so cancel
                            // stops B and nulls the field; A then runs to
                            // its natural end with no remaining cancel
                            // affordance. Reachable only through that
                            // double-dispatch window (every UI entry is
                            // disabled while Importing), and the terminal
                            // states still land correctly; a per-job cancel
                            // set would close it at the cost of bookkeeping
                            // the gate already makes unreachable.
                            // Called from a non-suspend fold callback; TASK-738:
                            // the manager's fire-and-forget entry point is
                            // exactly for scope-less callers.
                            shareTargetManager.onModelDownloaded()
                            when (outcome) {
                                is ModelBundleTransfer.Outcome.Imported -> {
                                    _snackbarEvent.tryEmit(SnackbarEvent.Message(
                                        ctx.getString(R.string.external_imported, outcome.record.displayName)))
                                    // TASK-1012: the supplement pass parity the
                                    // built-in download hook has: an entry whose
                                    // supplements are missing lands them THIS
                                    // session, so biasing arms on the first
                                    // transcription after the import.
                                    biasingVocabSupplement?.let { supplement ->
                                        applicationScope.launch {
                                            runCatching { supplement.run(ctx) }
                                                .onFailure { Log.w("ModelViewModel", "supplement pass failed", it) }
                                        }
                                    }
                                    // First-run behavior: auto-select when nothing
                                    // is active. TASK-675: a demoted external model
                                    // is skipped by that auto-selection.
                                    if (_uiState.value.modelName.isBlank()) {
                                        autoSelectIfNotDemoted(outcome.record.backendId) {
                                            activateExternalModel(outcome.record)
                                        }
                                    }
                                }
                                is ModelBundleTransfer.Outcome.Restored -> {
                                    // No record exists to name or activate; the
                                    // card flips via the disk-truth refresh.
                                    _snackbarEvent.tryEmit(SnackbarEvent.Message(
                                        ctx.getString(R.string.bundle_restored_builtin, outcome.displayName)))
                                    refreshCatalogEntries()
                                }
                            }
                        },
                        onFailure = { e ->
                            // TASK-979: a user cancel is not a failure to
                            // report. The cooperative seam (971) makes the
                            // cancel prompt on the DOWNLOAD loop (~1s); the
                            // post-download tail (the sha256 pass over a
                            // multi-GB file, the registration) has no
                            // suspension points, so a cancel landing there
                            // takes effect at the next suspension (review
                            // finding: the button looks dead for that
                            // window; the state is still correct after it).
                            // A cancelled URL import lands in the dedicated
                            // Cancelled state carrying the retry closure
                            // (which re-dispatches from scratch; see the
                            // Cancelled KDoc), without the failure wrapper
                            // a real error renders through (review finding:
                            // "Import failed: Download cancelled" reads as
                            // breakage the user chose). Folder/bundle
                            // cancels (no closure) return to Idle with no
                            // line at all. The exception is rethrown after
                            // the state write: swallowing it would complete
                            // the coroutine "normally" inside a cancelled
                            // scope (review finding; the coroutine rule).
                            if (e is kotlinx.coroutines.CancellationException) {
                                if (retry != null) {
                                    _externalImportState.value = ExternalImportState.Cancelled(
                                        ctx.getString(R.string.external_import_cancelled), retry)
                                } else {
                                    _externalImportState.value = ExternalImportState.Idle
                                }
                                throw e
                            }
                            Log.e(TAG, "$label import failed", e)
                            // The typed restore refusal comes from the shared
                            // transfer core, whose exceptions carry no
                            // resources; re-localize it at this UI boundary
                            // (the 16-locale string the TASK-931 move
                            // orphaned). The ambiguity refusal (TASK-1181)
                            // rides the same rule: its count arg needs the
                            // plurals resource, so it re-localizes here too.
                            val message =
                                if (e is ModelBundleTransfer.DownloadActiveException)
                                    ctx.getString(R.string.bundle_restore_download_active)
                                else if (e is AmbiguousSherpaSubtreeException)
                                    ctx.resources.getQuantityString(
                                        R.plurals.external_import_ambiguous_sherpa_subtree,
                                        e.subtreeCount, e.subtreeCount)
                                else e.message ?: "unknown error"
                            _externalImportState.value = ExternalImportState.Error(message, retry)
                            _snackbarEvent.tryEmit(SnackbarEvent.Message(
                                ctx.getString(R.string.external_import_failed, message)))
                        },
                    )
            }
        }.also { externalImportJob = it }
    }

    /**
     * TASK-979: cancels the in-flight external import. Prompt on the
     * download path (the 971 cooperative seam checks the job at every
     * throttled progress tick, ~1s); the post-download hash/registration
     * tail and a folder copy between files are the slower bounds (no
     * suspension points; documented in the task). The partial dir is
     * cleaned by the import's own failure tail; a URL import's Cancelled
     * state carries the Retry closure, which re-dispatches the same import
     * FROM SCRATCH (the cleanup deleted the partial files; review finding).
     * The handle is nulled HERE rather than in the terminal arms: a queued
     * import may already hold the field (the double-dispatch race), and a
     * stale completed-job handle is a harmless cancel no-op either way.
     */
    fun cancelExternalImport(): Boolean {
        // Boolean (review round): the caller can distinguish a real abort
        // from a no-op on a null or already-terminal handle.
        val job = externalImportJob
        externalImportJob = null
        job?.cancel()
        return job != null
    }


    fun useExternalModel(record: ExternalModelRecord) {
        viewModelScope.launch { activateExternalModel(record) }
    }

    private suspend fun activateExternalModel(record: ExternalModelRecord) {
        // TASK-552: backend write, demotion clear, and the Canary VAD flip
        // live in ModelActivator (TASK-408/675 rationale there).
        modelActivator.activateExternal(record)
        val message = ctx.getString(R.string.model_selected_message, record.displayName)
        _uiState.update {
            it.copy(
                modelPath = record.dir,
                modelName = record.displayName,
                status = ModelStatus.UNLOADED,
                statusMessage = message
            )
        }
        _snackbarEvent.tryEmit(SnackbarEvent.Message(message))
        llmManager.resetKeepAliveTimer()
    }

    /**
     * Deletes a record through the shared [ExternalModelDeleter] semantics
     * (store row, files, selection resets); this function keeps only the UI
     * follow-ups: clear the shown model when the active backend was reset,
     * resync the share aliases, confirm with a snackbar.
     */
    fun deleteExternalModel(record: ExternalModelRecord) {
        viewModelScope.launch(Dispatchers.IO) {
            val outcome = externalModelDeleter.delete(record)
            if (outcome.resetActiveBackend) {
                _uiState.update { it.copy(modelPath = "", modelName = "") }
            }
            shareTargetManager.syncAll()
            _snackbarEvent.tryEmit(SnackbarEvent.Message(
                ctx.getString(R.string.external_deleted, record.displayName)))
        }
    }

    /** TASK-1023: the banner's Forget button rides the SAME broadcast the
     *  notification's Forget PendingIntent carries (the receiver's
     *  forgetIntent factory): one pipeline, no second orchestration. The
     *  in-app origin extra makes the outcome stay on screen (the banner
     *  disappearing) instead of posting a system notification. */
    fun forgetWipedImports() {
        ctx.sendBroadcast(
            WipedImportRepairReceiver.forgetIntent(ctx)
                .putExtra(WipedImportRepairReceiver.EXTRA_IN_APP_ORIGIN, true))
    }

    /** TASK-1023: the banner's Recover button rides the notification's
     *  Recover action (the service's repairIntent factory). ContextCompat
     *  form per the ExtractionService download-start convention. */
    fun recoverWipedImports() {
        ContextCompat.startForegroundService(
            ctx, WipedImportRepairService.repairIntent(ctx))
    }

    /**
     * Sets a downloaded File as the active model.
     * Used internally after successful download.
     */
    private fun setDownloadedModel(file: File) {
        viewModelScope.launch {
            // TASK-552: path + backend persist together (GH #23 rationale in
            // ModelActivator.activateLlm).
            modelActivator.activateLlm(file)
            val modelPath = file.absolutePath
            _uiState.update { it.copy(
                modelPath = modelPath,
                modelName = file.name,
                status = ModelStatus.UNLOADED,
                statusMessage = ctx.getString(R.string.downloaded_model_selected)
            )}
        }
    }

    override fun onCleared() {
        super.onCleared()
        // TASK-1340: this twin bridge's own gate is still pending.
        ExternalImportSpiBridge.unwire(this)
        if (BuildConfig.DEBUG) {
            com.antivocale.app.testing.DialogSpiBridge.unwireModels(this)
        }
        llmManager.setOnAutoUnloadCallback(null)
        llmManager.setOnExternalLoadCallback(null)
    }
}
