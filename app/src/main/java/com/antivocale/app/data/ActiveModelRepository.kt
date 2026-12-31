package com.antivocale.app.data

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.transcription.BackendDescriptor
import com.antivocale.app.transcription.BackendRegistry
import com.antivocale.app.transcription.BuiltInBackendIds
import com.antivocale.app.transcription.LlmTranscriptionBackend
import com.antivocale.app.transcription.SherpaModelManager
import com.antivocale.app.transcription.TranscriptionLanguagePolicy
import com.antivocale.app.transcription.variantAwareDisplayName
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for the "currently active model" state.
 *
 * Reactively combines the selected transcription backend with the
 * corresponding per-backend model-path preference so that consumers
 * always see a consistent [ActiveModel].
 *
 * The per-backend dispatch lives in [BackendRegistry]: the backend id is
 * resolved to a [BackendDescriptor] whose model-path flow and display-name
 * derivation supply the emission. Backend ids without a registered
 * descriptor degrade to the generic [PreferencesManager.modelPath].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ActiveModelRepository @Inject constructor(
    private val preferencesManager: PreferencesManager,
    @ApplicationContext private val context: Context,
    private val backendRegistry: BackendRegistry,
    externalModelRecordsProvider: ExternalModelRecordsProvider,
) {
    private val externalRecords = externalModelRecordsProvider.records
    /**
     * The active backend plus its saved model path and display name, reactively
     * derived from the backend preference and the matching per-backend model-path
     * flow. Exposed as a cold [Flow]; consumers that want a current-value snapshot
     * can `.first()` it, and view models can `collect` it to stay in sync. Both
     * [ModelViewModel] and [SettingsViewModel] collect this instead of dispatching
     * per-backend themselves, so a model change in one tab is reflected in the
     * other without a manual reload.
     */
    val activeModelFlow: Flow<ActiveModel> =
        preferencesManager.transcriptionBackend.flatMapLatest { backend ->
            val descriptor = backendRegistry.byBackendId(backend)
            modelPathFlowFor(descriptor).map { path ->
                path.toActiveModel(backend, descriptor)
            }
        }

    /**
     * TASK-546 AC3: the language codes the ACTIVE backend conditions on
     * ([TranscriptionLanguagePolicy.offeredLanguages] over the active entry).
     * The ONE owner of this derivation: the Settings language picker and the
     * History chip's re-run picker both collect it, so which catalog lookup
     * and which path feed the offered set can never drift between surfaces.
     */
    val offeredLanguageCodes: Flow<Set<String>> =
        combine(activeModelFlow, externalRecords) { active, records ->
            when {
                // TASK-462: external backends have no catalog entry; the
                // RECORD's languages drive the offered set when its family
                // conditions on language, else the truthful empty set.
                active.backendId.startsWith(ExternalModelRecord.BACKEND_ID_PREFIX) -> {
                    val id = active.backendId.removePrefix(ExternalModelRecord.BACKEND_ID_PREFIX)
                    TranscriptionLanguagePolicy.offeredLanguagesForExternal(
                        records.firstOrNull { it.id == id }
                            ?: return@combine emptySet())
                }
                // TASK-1409 B1: TinyASR offers the UNION of its INSTALLED
                // packs' languages (a pin covered by any installed pack is
                // servable: the load resolves the covering pack), through
                // the ONE coverage owner the fast-arm rule shares. Every
                // other entry keeps the saved-variant derivation. The
                // coverage walk (a directory stat per pack, ~1-5 ms warm,
                // tinyasr-active pickers only) runs on the collector's
                // context by this repository's design: the synchronous
                // derivations are the contract every picker suite pins
                // (reviewed trade-off, /simplify round).
                active.backendId == BuiltInBackendIds.TINYASR ->
                    SherpaModelManager.tinyasrCoverage(context)
                else -> TranscriptionLanguagePolicy.offeredLanguages(
                    modelPath = active.modelPath,
                    entry = BundledCatalog.byId(active.backendId),
                )
            }
        }

    /**
     * TASK-740.1 (GH #127): every INSTALLED backend, reactively: the
     * bundled catalog entries whose saved model path is non-blank, the
     * external records, and the LLM backend when its model path is set
     * (the same installed test as the builtin loop and the retranscribe
     * picker). DELIBERATELY EXCLUDES the LAN-offload backend even when
     * enabled: the refine picker must not offer it (the policy excludes
     * remote as the accurate side), and any future picker that wants it
     * should derive from the retranscribe picker's source instead. The
     * reactive owner of "what is installed" for pickers; the Settings
     * refine-model dropdown collects this instead of re-probing disk
     * (the retranscribe picker keeps its on-demand derivation for its
     * badge flag).
     */
    val installedBackendsFlow: Flow<List<InstalledBackend>> =
        combine(
            combine(
                BuiltInBackendIds.ALL.map { id ->
                    preferencesManager.sherpaModelPath(id).map { path -> id to path }
                },
            ) { pairs -> pairs.toList() },
            preferencesManager.modelPath,
            externalRecords,
        ) { builtin: List<Pair<String, String?>>, llmPath: String?, records: List<ExternalModelRecord> ->
            buildList {
                // ONE installed test + ONE name derivation for both
                // registry-keyed arms (builtin entries and the LLM).
                fun addIfInstalled(id: String, path: String?) {
                    val effective = path?.takeUnless { it.isBlank() } ?: return
                    add(InstalledBackend(
                        backendId = id,
                        displayName = variantAwareDisplayName(
                            context, backendRegistry.byBackendId(id), effective),
                    ))
                }
                builtin.forEach { (id, path) -> addIfInstalled(id, path) }
                addIfInstalled(LlmTranscriptionBackend.BACKEND_ID, llmPath)
                records.forEach { record ->
                    add(InstalledBackend(record.backendId, record.displayName))
                }
            }
        }

    /**
     * The descriptor's saved-model-path flow, falling back to the generic
     * preference for backend ids the registry does not know.
     */
    private fun modelPathFlowFor(descriptor: BackendDescriptor?): Flow<String?> =
        when {
            descriptor != null -> descriptor.modelPathFlow(preferencesManager)
            else -> preferencesManager.modelPath
        }

    /**
     * Guards against a blank saved path and derives the [ActiveModel] fields:
     * the backend id passes through untouched, and the name comes from the
     * shared variant-aware display-name derivation (TASK-436: fixed family
     * label plus the installed catalog variant, else the descriptor's
     * path-derived name), falling back to the model file name for unregistered
     * backends.
     */
    private fun String?.toActiveModel(backendId: String, descriptor: BackendDescriptor?): ActiveModel {
        val effectivePath = this?.takeUnless { it.isBlank() }
        return ActiveModel(
            backendId = backendId,
            modelPath = effectivePath,
            modelName = effectivePath?.let { path ->
                when (descriptor) {
                    null -> File(path).name
                    else -> variantAwareDisplayName(context, descriptor, path)
                }
            }
        )
    }

}

data class ActiveModel(
    val backendId: String,
    val modelPath: String?,
    val modelName: String?
)

/**
 * TASK-740.1 (GH #127): one installed backend for the refine-model picker
 * (and any future picker): the backend id plus the same variant-aware
 * display name the Active Model card shows.
 */
data class InstalledBackend(
    val backendId: String,
    val displayName: String,
)
