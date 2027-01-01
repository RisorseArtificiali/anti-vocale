package com.antivocale.app.transcription

import com.antivocale.app.R
import android.content.Context
import androidx.annotation.ColorRes
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelRecordsProvider
import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.PreferencesManager
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogDisplay
import com.antivocale.app.data.catalog.CatalogStringKeys
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import com.antivocale.app.transcription.placeholderAwareString
import com.antivocale.app.transcription.variantTitle

/**
 * Immutable metadata about one transcription backend, tying together the two
 * independent identifier schemes the app currently dispatches on:
 *
 *  - the [backendId] string ([TranscriptionBackend.id] / the persisted
 *    `transcriptionBackend` preference),
 *  - the [shareAlias] manifest activity-alias used to route share targets
 *    (single source since TASK-323: ShareReceiverActivity and ShareTargetManager
 *    resolve it through the registry; the manifest activity-alias android:name
 *    attributes themselves stay literal strings).
 *
 * It also carries the saved-model-path preference accessors and the
 * display-name derivation, so the parallel `when` blocks can collapse into
 * registry lookups. The old bookkeeping [ExtractionService.ModelType] enum is
 * gone (consolidation): sherpa-onnx dispatch now keys on the [backendId] string
 * everywhere (service, orchestrator, view model).
 *
 * The five sherpa-onnx static descriptors are built from the bundled catalog
 * (share alias, streaming flag, fixed display-name resource and the path-derived
 * display name all come from the catalog entry), so the registry cannot drift
 * from the catalog; the LLM backend (LiteRT, not a catalog entry) and the
 * OmniVoice LAN-offload backend (TASK-681, a configured service, not a model)
 * stay hand-written here by design.
 *
 * Display-name contract: if [displayNameResId] is non-null the backend has a
 * fixed localized family name, which [variantAwareDisplayName] enriches with
 * the installed catalog variant (TASK-436: "Whisper" becomes "Whisper Small");
 * otherwise [deriveDisplayName] derives the name from the saved model path, a
 * variant title resolved from the catalog for entries without an explicit
 * display, else the model file name. [variantAwareDisplayName] is the one
 * implementation shared by every registered-backend consumer (the GH #45
 * log-row write; ActiveModelRepository since TASK-321).
 *
 * Backend-id VALIDATION site (TASK-394): the ONE shared predicate
 * BuiltInBackendIds.isSelectableBackendId accepts EXTRA_BACKEND_ID values
 * against "llm" + the catalog ids + the external: prefix; TaskerRequestReceiver
 * and the debug TestSpi both delegate to it (a second copy is how they briefly
 * accepted different id spaces). A new static backend outside the catalog must
 * land in BuiltInBackendIds.ALL or Tasker/SPI overrides will reject it as
 * unknown (ALL == catalog ids is pinned by BundledModelCatalogTest).
 */
data class BackendDescriptor(
    /** Value of the backend's `BACKEND_ID` companion constant (e.g. "sherpa-onnx"). */
    val backendId: String,

    /**
     * Share-target activity-alias for this backend: the manifest
     * activity-alias class name that routes shared audio to it. Single
     * source since TASK-323 (ShareReceiverActivity's backendIdForAlias and
     * ShareTargetManager resolve it here); the manifest android:name
     * attributes cannot reference runtime values and stay literal strings,
     * pinned by BackendRegistryTest. Blank is a valid sentinel: backends with
     * no share target carry "", and ShareTargetManager skips them during
     * component sync.
     */
    val shareAlias: String,

    /** True for the streaming recognizer backend (Nemotron); all others are batch. */
    val isStreaming: Boolean = false,

    /**
     * Cold-start speed estimate: audio-seconds processed per compute-second.
     * Used ONLY when TranscriptionCalibrator has fewer than 2 samples for this
     * model on this device (AudioDurationPolicy.resolveEstimateMsPerSec tiers).
     * The conservative default of 1f overestimates time, never underestimates.
     */
    val rtfEstimate: Float = 1f,

    /**
     * Per-family accent color (a [com.antivocale.app.R.color] resource) used by
     * the dynamic share-shortcut icons (ShareShortcutIcons draws the model
     * initial on it). Defaults to the primary tone (the LLM entry's color), the
     * same fallback unknown ids had before the mapping moved into descriptors.
     */
    @ColorRes val accentColorRes: Int = R.color.share_shortcut_llm,

    /**
     * False only for ASR models that emit unpunctuated text; the punctuation
     * pass (TASK-276) keys on this in AUTO mode. True for every bundled and
     * external family today: the e2e GigaAM variant punctuates natively too
     * (verified 2026-09-06, two 30s lecture windows with 10+5 and 2+9 marks;
     * the earlier false was an assumption from one truncated clip).
     */
    val punctuatesOutput: Boolean = true,

    /** Dedicated localized display name, or null when the name derives from the model path. */
    val displayNameResId: Int? = null,

    /**
     * Derives the user-visible model name from the saved model path.
     * Used when [displayNameResId] is null; the [Context] supplies localized
     * variant titles where the catalog resolves one.
     */
    val deriveDisplayName: (context: Context, path: String) -> String = { _, path -> File(path).name },

    /** Saved model-path preference flow for this backend. */
    val modelPathFlow: (PreferencesManager) -> Flow<String?>,

    /** Persists this backend's model path preference. */
    val saveModelPath: suspend (PreferencesManager, String) -> Unit,

    /** Clears this backend's model path preference. */
    val clearModelPath: suspend (PreferencesManager) -> Unit,
)

/**
 * The ONE display-name derivation for a REGISTERED backend: the GH #45 log-row
 * write in [TranscriptionOrchestrator] and the modelName of
 * [com.antivocale.app.data.ActiveModelRepository] both resolve through it
 * (TASK-436). Fixed-label backends get the family label plus the installed
 * catalog variant; path-derived backends keep the descriptor's own
 * [BackendDescriptor.deriveDisplayName]. Callers keep their null-descriptor
 * fallbacks (backend.displayName / the model file name), which is why
 * [descriptor] is nullable (null is the empty derivation; the caller falls back).
 *
 * Fixed-label rule: when the catalog entry has multiple variants and the saved
 * path's directory is one of them, the localized variant title replaces the
 * family label if the title already contains it ("Whisper Small", "Parakeet
 * TDT (SmoothQuant)"); otherwise the two join with a space ("Whisper Distil
 * Italian"). Single-variant entries (Qwen3-ASR, Nemotron), the LLM
 * backend (no catalog entry) and blank or unresolvable paths keep the plain
 * family label: a display name must never throw and break the metadata-only
 * log write.
 */
internal fun variantAwareDisplayName(
    context: Context,
    descriptor: BackendDescriptor?,
    savedPath: String?,
): String {
    // TASK-442: a null descriptor (unregistered backend) is the empty
    // derivation; the caller's fallback name wins.
    if (descriptor == null) return ""
    val familyResId = descriptor.displayNameResId
        ?: return descriptor.deriveDisplayName(context, savedPath ?: "")
    val entry = BundledCatalog.byId(descriptor.backendId)
    // TASK-760: a placeholder-bearing display formats the entry's language
    // count (the same derivation the Model tab card uses). An entry without
    // a catalog record keeps the ORIGINAL precedence: the family label wins
    // (the llm backend's fixed localized name must not fall to the file
    // name), so the entry checks below stay gated on it.
    val family = context.placeholderAwareString(familyResId, entry?.titleFormatArgs().orEmpty())
    if (entry == null || entry.variants.size <= 1) return family
    val dirName = savedPath?.takeUnless { it.isBlank() }?.let { File(it).name } ?: return family
    // Strict dir-name match (SherpaModelManager.isValidModelDir's scan idiom):
    // variantForDirName's default-variant fallback would label an unresolvable
    // path with the wrong variant.
    val variant = entry.variants.firstOrNull { it.dirName == dirName } ?: return family
    val variantUi = CatalogVariantUi.of(entry.id, variant.name)
    val variantTitle = context.variantTitle(variantUi)
    // TASK-1409 B1: a variant title that already LEADS with the family's
    // name must not be prefixed with the family label again, but only when
    // the family label's parenthetical is a SIZE note ("TinyASR (37 MB)"),
    // never when it qualifies the engine ("Gemma (LiteRT-LM)", whose
    // qualifier must survive the composition).
    val familyName = family.substringBefore(" (").trim()
    val parentheticalIsSize = family.substringAfter(" (", "")
        .let { it.isNotEmpty() && it.first().isDigit() }
    return if (variantTitle.contains(family, ignoreCase = true) ||
        (parentheticalIsSize && familyName.isNotBlank() &&
            variantTitle.startsWith(familyName, ignoreCase = true))
    ) variantTitle else "$family $variantTitle"
}

/**
 * Single source of truth for transcription-backend metadata: the ordered list
 * of [BackendDescriptor]s plus lookups by backend-id and share alias.
 *
 * The list is the static eight plus dynamic descriptors derived from the
 * external model store (spec: external models platform v2a): every valid
 * [ExternalModelRecord] yields one descriptor appended after the static
 * backends. The registry is therefore NO LONGER STATELESS, and the
 * construction assumptions built on statelessness are retired: consumers
 * must use the injected singleton (or resolve it via an entry point), never
 * a privately constructed or companion-held instance. Only DI assembles the
 * store+provider pair; extra instances would add duplicate records
 * collectors and split store mutations across racing read-modify-write
 * domains that can lose updates.
 *
 * Dispatch-site status (the sherpa-onnx consolidation removed the bookkeeping
 * [ExtractionService.ModelType] enum; all sites now key on backend-id strings):
 *  - id-keyed display-name wrappers ([OomBreadcrumbRecorder],
 *    [com.antivocale.app.ui.viewmodel.LogsViewModel],
 *    [com.antivocale.app.ui.viewmodel.SettingsViewModel] share icons,
 *    [com.antivocale.app.benchmark.BenchmarkManager]) resolve through
 *    [resolveDisplayName] (TASK-957 consolidation; each keeps its own
 *    fallback at the call site)
 *  - [com.antivocale.app.data.ActiveModelRepository] — descriptor's model-path
 *    flow + display-name derivation; unknown ids keep the generic-modelPath
 *    fallback locally
 *  - [com.antivocale.app.transcription.TranscriptionOrchestrator] — backend
 *    load keys on the [backendId]; its calibration display name rides the
 *    shared [variantAwareDisplayName] (TASK-442 closed the local fork)
 *  - the share-target sites ([ShareReceiverActivity].backendIdForAlias via
 *    byShareAlias, [ShareTargetManager] component sync + has-model check)
 *  - [com.antivocale.app.ui.viewmodel.LogsViewModel] (re-transcribe picker)
 *  - [com.antivocale.app.ui.viewmodel.SettingsViewModel].loadCurrentModel
 *    (via ActiveModelRepository's activeModelFlow)
 *  - [com.antivocale.app.ui.viewmodel.ModelViewModel] (generic catalog layer)
 *  - [com.antivocale.app.service.ExtractionService] (downloads keyed by entry id)
 *  - [OomBreadcrumbRecorder] (TASK-679: display-name derivation for the
 *    resident engines the breadcrumb and the memory panel name)
 *  - [com.antivocale.app.benchmark.BenchmarkManager] (TASK-955: busy/init
 *    failure messages name the backend through variantAwareDisplayName)
 */
@Singleton
class BackendRegistry @Inject constructor(
    private val externalModelStore: ExternalModelStore,
    private val recordsProvider: ExternalModelRecordsProvider,
) {

    private companion object {
        /**
         * Static-backend accent colors for [BackendDescriptor.accentColorRes]
         * (the dynamic share-shortcut icon backgrounds). Keyed on
         * [BuiltInBackendIds], so the mapping cannot drift from the registered
         * id space; ids missing here (none today) keep the descriptor default.
         */
        private val accentColorByBackendId = mapOf(
            BuiltInBackendIds.PARAKEET to R.color.share_shortcut_parakeet,
            BuiltInBackendIds.WHISPER to R.color.share_shortcut_whisper,
            BuiltInBackendIds.QWEN3_ASR to R.color.share_shortcut_qwen3,
            BuiltInBackendIds.NEMOTRON to R.color.share_shortcut_nemotron,
            BuiltInBackendIds.GIGAAM to R.color.share_shortcut_gigaam,
            // TASK-853: no dedicated shortcut color (no share alias); the
            // LLM accent reads as the neutral "engine" tone.
            BuiltInBackendIds.WHISTLE to R.color.share_shortcut_llm,
        )
    }

    /** The ten enabled static backends in canonical order (default backend first). */
    private val staticBackends: List<BackendDescriptor> by lazy {
        buildList {
            for (entryId in BuiltInBackendIds.ALL) {
                // TASK-853: whistle HAS a catalog entry (download, storage,
                // display) but its descriptor is hand-written: the sherpa
                // descriptor's path accessors and display derivation are
                // sherpa-specific (SherpaModelManager, CatalogVariantUi).
                // TASK-1409: tinyasr joins the same shape (own engine,
                // catalog download, saved path = the variant DIR).
                add(
                    when (entryId) {
                        BuiltInBackendIds.WHISTLE -> whistleDescriptor()
                        BuiltInBackendIds.TINYASR -> tinyAsrDescriptor()
                        LlmTranscriptionBackend.BACKEND_ID -> llmDescriptor()
                        else -> catalogDescriptor(entryId)
                    })
            }
            add(remoteOmnivoiceDescriptor())
        }
    }

    /**
     * The five sherpa-onnx backends are built from their bundled catalog entries so
     * the registry cannot drift from the catalog: the share alias, the streaming
     * flag (catalog `runtime`), the fixed display-name resource (the catalog
     * `display` resource-key resolved via [CatalogStringKeys]) and the
     * path-derived variant title (the catalog variant titles) all come from the
     * entry. The saved-path preference is the generic keyed accessor
     * ([PreferencesManager.sherpaModelPath]).
     *
     * Lazy because the registry is constructed before
     * [com.antivocale.app.BridgeApplication] calls BundledCatalog.attach(); the
     * catalog is only read on the first [backends] access, which in the app always
     * happens after attach.
     */
    private fun catalogDescriptor(entryId: String): BackendDescriptor {
        val entry = requireNotNull(BundledCatalog.byId(entryId)) {
            "catalog missing entry '$entryId' for backend registry"
        }
        // Cold-start RTF: Parakeet TDT is roughly 15x real time on a mid-range SoC;
        // the other offline sherpa families cluster around 4x. Calibrator samples
        // replace these after two runs on the actual device.
        val rtf = if (entry.id == BuiltInBackendIds.PARAKEET) 15f else 4f
        return BackendDescriptor(
            backendId = entry.id,
            shareAlias = entry.shareAlias,
            isStreaming = entry.isStreaming,
            rtfEstimate = rtf,
            accentColorRes = accentColorByBackendId[entry.id] ?: R.color.share_shortcut_llm,
            displayNameResId = when {
                entry.hasExplicitDisplay && entry.display is CatalogDisplay.Resource ->
                    CatalogStringKeys.resolve(entry.display.key)
                else -> null
            },
            deriveDisplayName = { context, path ->
                SherpaModelManager.of(entry.id).detectVariant(File(path).name)
                    ?.let { variantName ->
                        val variantUi = CatalogVariantUi.of(entry.id, variantName)
                        // TASK-947: a slotted title formats its catalog args.
                        context.variantTitle(variantUi)
                    }
                    ?: File(path).name
            },
            modelPathFlow = { it.sherpaModelPath(entry.id) },
            saveModelPath = { prefs, path -> prefs.saveSherpaModelPath(entry.id, path) },
            clearModelPath = { it.clearSherpaModelPath(entry.id) },
        )
    }

    /**
     * TASK-853: the Cactus Whistle engine. The catalog entry owns the
     * download (one .cact file) and the display strings; the descriptor
     * is hand-written because the generic catalog descriptor assumes a
     * sherpa multi-file directory. The saved path is the keyed sherpa
     * preference family holding the variant DIR (every backend's
     * convention; the .cact file is derived at config time). RTF from
     * the device probe: decode is ~50x real time
     * (0.18s for 10s audio), so 50f overestimates the wait safely.
     */
    private fun whistleDescriptor(): BackendDescriptor = BackendDescriptor(
        backendId = BuiltInBackendIds.WHISTLE,
        shareAlias = "",
        displayNameResId = R.string.whistle_name,
        rtfEstimate = 50f,
        modelPathFlow = { it.sherpaModelPath(BuiltInBackendIds.WHISTLE) },
        saveModelPath = { prefs, path -> prefs.saveSherpaModelPath(BuiltInBackendIds.WHISTLE, path) },
        clearModelPath = { it.clearSherpaModelPath(BuiltInBackendIds.WHISTLE) },
        accentColorRes = accentColorByBackendId[BuiltInBackendIds.WHISTLE]
            ?: R.color.share_shortcut_llm,
    )

    /**
     * TASK-1409: Telegram's TinyASR, the whistle shape (own engine,
     * hand-written descriptor, no share alias). RTF from the 1408 phone
     * probe: 81 s of Italian audio decoded in 1.70 s on the RMX3853
     * (~48x real time) but 8.75 s pinned to three slow cores (~9x), the
     * cheap-phone stand-in; 15f keeps the cold-start estimate safely
     * pessimistic without pinning the app to Parakeet's band. The saved
     * path is the keyed sherpa preference family holding the variant
     * DIR (every backend's convention).
     */
    private fun tinyAsrDescriptor(): BackendDescriptor = BackendDescriptor(
        backendId = BuiltInBackendIds.TINYASR,
        shareAlias = "",
        displayNameResId = R.string.tinyasr_name,
        rtfEstimate = 15f,
        modelPathFlow = { it.sherpaModelPath(BuiltInBackendIds.TINYASR) },
        saveModelPath = { prefs, path -> prefs.saveSherpaModelPath(BuiltInBackendIds.TINYASR, path) },
        clearModelPath = { it.clearSherpaModelPath(BuiltInBackendIds.TINYASR) },
        accentColorRes = R.color.share_shortcut_llm,
    )

    private fun llmDescriptor(): BackendDescriptor = BackendDescriptor(
        backendId = LlmTranscriptionBackend.BACKEND_ID,
        shareAlias = "com.antivocale.app.ShareGemma",
        // Fixed localized label for parity with the other static backends: without
        // it, path-derived labels leak file names into the retranscribe picker.
        displayNameResId = R.string.llm_backend_name,
        // LLM decoding is near-real-time at best on device: 1f overestimates the
        // wait, which is the safe direction for a cold-start dialog estimate.
        rtfEstimate = 1f,
        // The LLM backend stores its model path in the generic preference.
        modelPathFlow = { it.modelPath },
        saveModelPath = { prefs, path -> prefs.saveModelPath(path) },
        clearModelPath = { it.clearModelPath() },
        accentColorRes = R.color.share_shortcut_llm,
    )

    /**
     * TASK-681: the opt-in LAN-offload backend, hand-written like the LLM's
     * (no catalog entry). No share alias: the descriptor is reachable only
     * through the Models-tab service card, which the tab renders only while
     * the preference is enabled, so the backend "exists" only after the user
     * turns it on in Settings. The PATH identity is the endpoint URL, and it
     * reads as blank while the gate is off so every has-model consumer
     * (retranscribe picker, share sync) treats the backend as not installed;
     * an endpoint edit must reload the warm backend (the variantChanged
     * convention). The Settings card owns the write, so the save/clear
     * accessors are deliberately inert.
     */
    private fun remoteOmnivoiceDescriptor(): BackendDescriptor = BackendDescriptor(
        backendId = RemoteOmnivoiceBackend.BACKEND_ID,
        shareAlias = "",
        displayNameResId = R.string.remote_omnivoice_name,
        // A LAN box with a GPU is at least Parakeet-fast; 15f matches the
        // fastest band the cold-start dialog knows (the wall-clock budget,
        // not this estimate, is the real ceiling).
        rtfEstimate = 15f,
        modelPathFlow = { prefs ->
            kotlinx.coroutines.flow.combine(
                prefs.remoteOmnivoiceEnabled, prefs.remoteOmnivoiceEndpoint) { enabled, endpoint ->
                endpoint.trim().takeIf { enabled && it.isNotBlank() }
            }
        },
        saveModelPath = { _, _ -> /* Settings owns the endpoint field (TASK-681) */ },
        clearModelPath = { /* Settings owns the endpoint field (TASK-681) */ },
        accentColorRes = R.color.share_shortcut_llm,
    )

    /** Static backends first (canonical order), then one descriptor per valid external record. */
    val backends: List<BackendDescriptor>
        get() = staticBackends + recordsProvider.records.value.map(::descriptorFor)

    /**
     * Derives one dynamic descriptor per imported record. Identity is the
     * record's uuid (backendId `external:<id>`), not a path preference:
     * saving a model path redirects the record's dir, clearing it deletes
     * the record.
     */
    private fun descriptorFor(record: ExternalModelRecord): BackendDescriptor = BackendDescriptor(
        backendId = record.backendId,
        shareAlias = "",  // spec: the ShareExternal family alias is synced separately
        // External families get the conservative cluster default: the catalog
        // Parakeet exception cannot be detected from ModelFamily alone.
        rtfEstimate = 4f,
        deriveDisplayName = { _, _ -> record.displayName },
        // The store (not the registry) owns the records JSON: the path flow derives
        // from its decoded list instead of a second raw-preference decoder here.
        modelPathFlow = { _ ->
            externalModelStore.recordsFlow.map { records ->
                records.firstOrNull { it.id == record.id }?.dir } },
        saveModelPath = { _, path ->
            // Identity is the uuid, not a path preference: a save redirects the record's
            // dir via a targeted update, so the captured snapshot reverts nothing else.
            externalModelStore.updateDir(record.id, path) },
        clearModelPath = { externalModelStore.delete(record.id) },
    )

    // The lookups recompute over backends per call: the lists are tiny and the
    // dynamic set can change between calls, so caching a map would go stale.

    /** Returns the descriptor for [backendId], or null if unknown (including null/blank). */
    fun byBackendId(backendId: String?): BackendDescriptor? =
        backendId?.let { id -> backends.firstOrNull { it.backendId == id } }

    /**
     * TASK-1409 B2-fix (rule 2): the DECLARED language coverage of one
     * backend id, the ONE coverage source the fallback owner reads. A
     * built-in answers its catalog entry's languages; an external import
     * answers the record's declared list; an unknown id answers an EMPTY
     * set (unknown coverage never claims a language). The fallback walk
     * filters candidates through this, so a fallback engine that cannot
     * serve the note's language is never chosen (the wrong-language
     * SUCCESS the rule bans).
     */
    fun languagesFor(backendId: String): Set<String> {
        if (backendId.startsWith("external:")) {
            val record = recordsProvider.records.value
                .firstOrNull { it.backendId == backendId }
            return record?.languages?.toSet().orEmpty()
        }
        return com.antivocale.app.data.catalog.BundledCatalog
            .byId(backendId)?.languages?.toSet().orEmpty()
    }

    /**
     * Returns the descriptor for a share-target [alias], or null if unknown
     * (including null/blank). Blank is "no alias given", never a lookup key:
     * TASK-681 made a static backend (the OmniVoice service) carry the blank
     * no-share-target sentinel, so honoring the documented blank-rejection
     * here is what keeps that sentinel internal.
     */
    fun byShareAlias(alias: String?): BackendDescriptor? =
        alias?.takeIf { it.isNotBlank() }?.let { a -> backends.firstOrNull { it.shareAlias == a } }

    /**
     * The ONE display-name resolve for an id the caller has NOT already
     * turned into a descriptor: the registry lookup plus the shared
     * [variantAwareDisplayName] derivation in one suspend call. Returns ""
     * when the id is unregistered or the derivation comes back blank; each
     * caller keeps its own fallback string at the call site (they differ by
     * design: the backend displayName, the raw backendId, the engine name).
     *
     * Consumers (TASK-957; the class KDoc's dispatch-site checklist above
     * is the ONE list - do not duplicate it here): OomBreadcrumbRecorder,
     * LogsViewModel (re-transcribe picker), SettingsViewModel (share
     * icons), BenchmarkManager. ModelActivator is a documented carve-out
     * (comments only): its arms capture the ACTIVATED path before/around
     * activation, not a fresh registry preference read.
     *
     * Sites holding a descriptor with the saved path already in hand (the
     * shortcut eligibility check, ActiveModelRepository's flow, the
     * orchestrator's log write, LogsViewModel's fast-backend label at the
     * deliberate null-path pick) keep calling [variantAwareDisplayName]
     * directly to avoid a second preference read.
     */
    suspend fun resolveDisplayName(
        context: Context,
        preferencesManager: PreferencesManager,
        backendId: String,
    ): String {
        val descriptor = byBackendId(backendId) ?: return ""
        return variantAwareDisplayName(
            context, descriptor, descriptor.modelPathFlow(preferencesManager).first())
    }
}
