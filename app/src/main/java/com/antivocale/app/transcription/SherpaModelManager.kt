package com.antivocale.app.transcription

import android.content.Context
import com.antivocale.app.data.catalog.BundledCatalog
import com.antivocale.app.data.catalog.CatalogEntry
import com.antivocale.app.data.download.CatalogModelValidator
import com.antivocale.app.util.formatFileSize
import kotlinx.coroutines.flow.first
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Catalog-driven model manager for a built-in sherpa-onnx model (the consolidated
 * replacement for the deleted per-model managers). One cached instance per
 * [entryId]; discovery, validation and cleanup all derive from the bundled
 * catalog entry, so no per-model metadata lives in code anymore.
 */
class SherpaModelManager private constructor(val entryId: String) {

    companion object {
        /**
         * GH #43 / TASK-603: the installed streaming catalog entry id, when one
         * resolves locally. ONE owner: the orchestrator's runtime two-pass gate
         * and the Settings toggle's availability both derive from this, so the
         * advertised state can never drift from the enforced one.
         * TASK-1167: [fallbackPathFor] threads the entry's SAVED path through
         * the same validating fallback arm [resolveActiveModelPath] already
         * owns, so a legacy-layout install (saved path validates, no storage
         * copy) counts as installed here too; null keeps the storage-only
         * probe (tests, callers without preferences). The manager stays
         * preference-free: the caller owns the preference read. Production
         * callers use the PreferencesManager overload below, which makes the
         * saved-path-aware form the path of least resistance.
         */
        suspend fun installedStreamingEntryId(
            context: android.content.Context,
            fallbackPathFor: (suspend (String) -> String?)? = null,
        ): String? =
            runCatching {
                com.antivocale.app.data.catalog.BundledCatalog.entries()
                    .firstOrNull { it.isStreaming }
                    ?.takeIf { entry ->
                        SherpaModelManager.of(entry.id).resolveActiveModelPath(
                            context, fallbackPath = fallbackPathFor?.invoke(entry.id)) != null
                    }
                    ?.id
            }.getOrNull()

        /**
         * TASK-932 (GH #176): the fast first-pass backend id. The installed
         * streaming entry (instant preview) when one resolves, else the
         * smallest installed built-in catalog entry by default-variant size.
         * [excludeBackendId] removes one candidate from BOTH arms: the
         * accurate side (the refinement pin, else the selected backend)
         * can never come back as the fast arm, or the gate would lock a
         * two-model setup as degenerate (the GH #176 report). The exclusion
         * is BUILT-IN-CATALOG-SCOPED: an id that matches no candidate arm
         * (an external:, LLM, or remote-offload id) excludes nothing and
         * resolves the plain fast arm. Callers pass built-in sherpa ids
         * because the accurate side for the two-pass policy is a built-in
         * sherpa backend. The LLM is
         * never a fast arm, and a stubbed-engine backend (F-Droid whistle)
         * cannot load, so neither qualifies. Null when nothing qualifies:
         * every caller degrades to single-model. ONE owner: the
         * orchestrator's runtime two-pass gate and the Settings toggle's
         * availability both derive from this (the
         * installedStreamingEntryId drift-prevention pattern).
         */
        suspend fun installedFastEntryId(
            context: android.content.Context,
            excludeBackendId: String?,
            /** TASK-1409 A2 (review): the per-entry fast-arm eligibility.
             *  Default: everything installed is eligible. The preferences
             *  overload wires the TinyASR language gate (suspend: it reads
             *  the preference flow). Placed BEFORE [fallbackPathFor] so the
             *  existing trailing-lambda callers keep binding the fallback
             *  seam. */
            fastEligible: (suspend (com.antivocale.app.data.catalog.CatalogEntry) -> Boolean) = { true },
            fallbackPathFor: (suspend (String) -> String?)? = null,
        ): String? =
            runCatching {
                installedStreamingEntryId(context, fallbackPathFor)
                    ?.takeIf { it != excludeBackendId }
                    ?: com.antivocale.app.data.catalog.BundledCatalog.entries()
                        .let { entries ->
                            // Loop-invariant probe, hoisted out of the chain.
                            val runnerPresent = OmniRunnerExecutor.runnerPresent(context)
                            entries.filterNot { it.isStreaming }
                                .filterNot { BuiltInBackendIds.isLlm(it.id) }
                                .filterNot { BuiltInBackendIds.hiddenOnThisBuild(it.id, runnerPresent) }
                        }
                        .filter { entry -> entry.id != excludeBackendId }
                        .filter { entry ->
                            SherpaModelManager.of(entry.id).resolveActiveModelPath(
                                context, fallbackPath = fallbackPathFor?.invoke(entry.id)) != null
                        }
                        .filter { entry -> fastEligible(entry) }
                        .minByOrNull { it.defaultVariant.estimatedSizeMB }
                        ?.id
            }.getOrNull()

        /**
         * TASK-1167 (simplify round): the RUNTIME entry points. Taking
         * [preferences] as a plain parameter keeps this companion DI-free
         * while making the saved-path-aware probe the compile-clean default
         * for production callers: the storage-only bug this task fixed is
         * no longer reachable by forgetting a lambda. Tests and callers
         * without preferences keep the lambda seam above.
         */
        suspend fun installedStreamingEntryId(
            context: android.content.Context,
            preferences: com.antivocale.app.data.PreferencesManager,
        ): String? = installedStreamingEntryId(context) { entryId ->
            preferences.sherpaModelPath(entryId).first()
        }

        suspend fun installedFastEntryId(
            context: android.content.Context,
            excludeBackendId: String?,
            preferences: com.antivocale.app.data.PreferencesManager,
            /** TASK-1409 B1: the per-run language override; when present it
             *  IS the language the tinyasr arm would serve, so it wins over
             *  the preference in the eligibility rule. */
            languageOverride: String? = null,
        ): String? {
            // ONE preference read for the whole candidate chain (the
            // fastEligible closure captures the raw string; the TinyASR
            // rule resolves it per candidate, pure CPU, no DataStore read).
            val languagePreference = languageOverride
                ?: preferences.transcriptionLanguage.first()
            // Loop-invariant: the union of the INSTALLED packs' languages
            // (TASK-1409 B1: any installed pack counts; the load resolves
            // the covering one). One walk per fast-arm resolution.
            val tinyasrCoverage = tinyasrCoverage(context)
            return installedFastEntryId(
                context, excludeBackendId,
                fallbackPathFor = { entryId -> preferences.sherpaModelPath(entryId).first() },
                fastEligible = { entry ->
                    tinyasrFastArmEligible(entry.id, languagePreference, tinyasrCoverage)
                })
        }

        /**
         * TASK-1409 B1: the union of the INSTALLED TinyASR packs' catalog
         * languages (valid dirs only). One directory stat answers the
         * nothing-installed case (every user without a tinyasr pack).
         */
        internal fun tinyasrInstalledLanguages(
            context: android.content.Context,
        ): Set<String> = tinyasrLanguagesFor(context, quarantined = false)

        /**
         * TASK-1409 B2-fix2 (rule A): the languages of the installed
         * TinyASR packs the store SET ASIDE (the same walk with the
         * quarantine filter INVERTED). The below-threshold choice refuses
         * on this coverage too, so a heard language only a set-aside pack
         * covers reaches the pack-switch owner instead of a wrong-language
         * decode under the loaded pack's default.
         */
        internal fun tinyasrSetAsideLanguages(
            context: android.content.Context,
        ): Set<String> = tinyasrLanguagesFor(context, quarantined = true)

        /**
         * TASK-1409 B2-fix2 (/simplify round): the ONE variant walk both
         * coverage sets ride. Dir validity, the storage guard and the
         * quarantine filter cannot drift between the installed and the
         * set-aside vocabularies; [quarantined] only flips WHICH side of
         * the set-aside store a variant must sit on.
         */
        private fun tinyasrLanguagesFor(
            context: android.content.Context,
            quarantined: Boolean,
        ): Set<String> {
            val entry = com.antivocale.app.data.catalog.BundledCatalog
                .byId(BuiltInBackendIds.TINYASR) ?: return emptySet()
            val manager = of(BuiltInBackendIds.TINYASR)
            // runCatching: an unreadable filesDir (a Context double without
            // one) answers NO coverage, never poisons the collectors that
            // derive from this on a dispatcher.
            return runCatching {
                val storage = manager.getModelStorageDir(context)
                if (!storage.isDirectory) return@runCatching emptySet<String>()
                entry.variants
                    .filter { variant ->
                        val dir = java.io.File(storage, variant.dirName)
                        manager.isValidModelDir(dir) &&
                            com.antivocale.app.transcription.TinyAsrPackQuarantine
                                .isQuarantined(context, dir.absolutePath) == quarantined
                    }
                    // TASK-1409 B2-fix (rule 3): a set-aside pack is not
                    // coverage the picker or the tinylid candidate union
                    // may count: the engine closed the app on it, so
                    // counting its languages would route notes onto a
                    // pack the loader refuses.
                    .flatMap { entry.languagesFor(it) }
                    .toSet()
            }.getOrDefault(emptySet())
        }

        /**
         * TASK-1409 B1 (simplify): the ONE coverage derivation the
         * eligibility rule and the Settings picker share: the installed
         * union, else the entry-level list (the single-pack shape this rule
         * shipped with before the second pack existed).
         *
         * TASK-1409 B1-fix (review rule 1a): the offered set is the union
         * DEDUPED TO BASE LANGUAGES. The pin is ONE global preference that
         * other engines validate literally, so the picker must offer "zh",
         * "ar", "no", "sr", never the engine's raw spellings (zh-Hans,
         * ar-EG, no-Bokmål, sr_latn); at load time the base language maps
         * into the pack's declared code (the declared first-in-engine-order
         * rule, [TinyAsrLanguageChoice.engineCodeFor]).
         */
        internal suspend fun tinyasrCoverage(context: android.content.Context): Set<String> {
            val entry = com.antivocale.app.data.catalog.BundledCatalog
                .byId(BuiltInBackendIds.TINYASR) ?: return emptySet()
            // TASK-1409 B2-fix (rule 3): the catalog fallback answers ONLY
            // the nothing-installed shape. When packs ARE on disk but every
            // one is set aside, the coverage stays empty (no catalog
            // fallback): the fast arm must not pick tinyasr for a language
            // the loader will refuse.
            val installed = tinyasrInstalledLanguages(context)
            if (installed.isEmpty() && tinyasrHasAnyPackOnDisk(context)) return emptySet()
            return installed
                .map { com.antivocale.app.util.LanguageTags.comparisonBase(it) }
                .toSet()
                .ifEmpty {
                    TranscriptionLanguagePolicy.offeredLanguages(modelPath = null, entry = entry)
                }
        }

        /**
         * TASK-1409 B2-fix (rule 3): whether ANY tinyasr variant dir is
         * structurally valid on disk, set aside or not (the coverage
         * derivation's disk probe: "no packs installed" takes the catalog
         * fallback, "installed but all set aside" answers truly empty).
         */
        internal fun tinyasrHasAnyPackOnDisk(context: android.content.Context): Boolean =
            runCatching {
                val entry = com.antivocale.app.data.catalog.BundledCatalog
                    .byId(BuiltInBackendIds.TINYASR) ?: return false
                val manager = of(BuiltInBackendIds.TINYASR)
                val storage = manager.getModelStorageDir(context)
                storage.isDirectory && entry.variants.any {
                    manager.isValidModelDir(java.io.File(storage, it.dirName))
                }
            }.getOrDefault(false)

        /**
         * TASK-1409 A2 (review): the TinyASR fast-arm rule. The 37MB pack
         * wins the smallest-installed arm over every other entry, so
         * installing it must not silently replace the fast model of anyone
         * it cannot serve: TinyASR is a candidate only when the resolved
         * preference is a CONCRETE pin its pack covers. Auto/system (and
         * the phone sentinel, resolved to no pin by the caller) never
         * qualify: the fast pass cannot know the heard language, and an
         * unconfident auto on out-of-pack audio loses the preview to the
         * typed refusal. Every other entry is unconditionally eligible.
         */
        internal fun tinyasrFastArmEligible(
            entryId: String,
            languagePreference: String,
            /** TASK-1409 B1: the INSTALLED packs' coverage. Null (tests,
             *  callers without a Context) falls back to the entry-level
             *  list, the single-pack shape this rule shipped with. */
            installedLanguages: Set<String>? = null,
        ): Boolean {
            if (entryId != BuiltInBackendIds.TINYASR) return true
            // The phone sentinel resolves to no pin here (the resolver has
            // no locale): the prudent form, so the fast arm never bets on
            // an unreadable locale.
            val pin = TranscriptionLanguagePolicy.resolveOffline(languagePreference)
            if (pin.isBlank()) return false
            val entry = BundledCatalog.byId(entryId) ?: return false
            val coverage = installedLanguages
                ?: TranscriptionLanguagePolicy.offeredLanguages(modelPath = null, entry = entry)
            return TinyAsrLanguageChoice.isCovered(pin, coverage.toList())
        }
        private val cache = ConcurrentHashMap<String, SherpaModelManager>()

        fun of(entryId: String): SherpaModelManager =
            cache.getOrPut(entryId) { SherpaModelManager(entryId) }
    }

    private fun entry(): CatalogEntry =
        BundledCatalog.byId(entryId)
            ?: throw IllegalStateException("bundled catalog is missing entry '$entryId'")

    /** File names of the default variant (native-config contract for sherpa-onnx). */
    val REQUIRED_FILES: List<String> get() = entry().defaultVariant.files.map { it.name }

    /** All known variant dir names (orphan-cleanup whitelist). */
    val validModelDirNames: Set<String> get() = entry().variants.map { it.dirName }.toSet()

    fun getModelStorageDir(context: Context): File =
        File(context.filesDir, entry().storageDir ?: entryId)

    /**
     * Variant NAME for a directory name: exact match first, then a substring
     * fallback (both directions) so path-derived lookups (e.g. the registry's
     * display-name derivation) stay tolerant of synthetic directory names.
     */
    fun detectVariant(dirName: String): String? {
        val variants = entry().variants
        return variants.firstOrNull { it.dirName == dirName }?.name
            ?: variants.firstOrNull { dirName.contains(it.dirName) || it.dirName.contains(dirName) }?.name
    }

    fun isValidModelDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val variant = entry().variants.firstOrNull { it.dirName == dir.name } ?: return false
        // TASK-1409: a gunzip-bearing variant is usable when its
        // UNPACKED names exist (requiredFileNames folds to the plain
        // names for gunzip-less variants, one shape for both).
        val fileNames = com.antivocale.app.data.download.CatalogGunzip.requiredFileNames(variant)
        if (!CatalogModelValidator.isValidModelDir(dir, fileNames)) return false
        // tokenizer/ subdirectory requirement (e.g. Qwen3-ASR).
        if (fileNames.any { it.startsWith("tokenizer/") } && !File(dir, "tokenizer").isDirectory) return false
        return true
    }

    fun isValidModelPath(path: String): Boolean = isValidModelDir(File(path))

    fun validateModelDirectory(modelDir: File): CatalogModelInfo? {
        val variant = entry().variants.firstOrNull { it.dirName == modelDir.name } ?: return null
        if (!isValidModelDir(modelDir)) return null
        val fileNames = variant.files.map { it.name }
        val totalSize = fileNames.sumOf { File(modelDir, it).length() }
        return CatalogModelInfo(
            name = modelDir.name,
            path = modelDir.absolutePath,
            sizeBytes = totalSize,
            variantName = variant.name,
            encoderPath = fileNames.firstOrNull { it.contains("encoder") }?.let { File(modelDir, it).absolutePath },
            decoderPath = fileNames.firstOrNull { it.contains("decoder") }?.let { File(modelDir, it).absolutePath },
            joinerPath = fileNames.firstOrNull { it.contains("joiner") || it.contains("joint") }?.let { File(modelDir, it).absolutePath },
            tokensPath = fileNames.firstOrNull { it.contains("tokens") }?.let { File(modelDir, it).absolutePath },
            convFrontendPath = fileNames.firstOrNull { it.contains("conv_frontend") }?.let { File(modelDir, it).absolutePath },
            tokenizerDirPath = if (fileNames.any { it.startsWith("tokenizer/") }) File(modelDir, "tokenizer").absolutePath else null,
        )
    }

    fun getModelInfo(modelPath: String): CatalogModelInfo? = validateModelDirectory(File(modelPath))

    fun discoverModels(context: Context): List<CatalogModelInfo> =
        getModelStorageDir(context).listFiles()?.asSequence()
            ?.filter { it.isDirectory }
            ?.mapNotNull { validateModelDirectory(it) }
            ?.toList() ?: emptyList()

    fun deleteModel(modelPath: String): Boolean = try {
        File(modelPath).deleteRecursively()
    } catch (e: Exception) {
        false
    }

    fun getTotalModelsSize(context: Context): Long = discoverModels(context).sumOf { it.sizeBytes }

    /**
     * Active model path: first variant dir (in catalog order) that validates,
     * else [fallbackPath] when it still validates.
     */
    fun resolveActiveModelPath(context: Context, fallbackPath: String? = null): String? {
        val storageDir = getModelStorageDir(context)
        return try {
            entry().variants.firstOrNull { validateModelDirectory(File(storageDir, it.dirName)) != null }
                ?.let { File(storageDir, it.dirName).absolutePath }
                ?: fallbackPath?.takeIf(::isValidModelPath)
        } catch (e: Exception) {
            fallbackPath?.takeIf(::isValidModelPath)
        }
    }
}

/**
 * Validation result for a catalog-driven model directory. Role paths are derived
 * from the variant's file names (encoder/decoder/joiner/joint/tokens/conv_frontend,
 * tokenizer/ subdir) — the generic replacement for the per-model result types.
 */
data class CatalogModelInfo(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val variantName: String? = null,
    val encoderPath: String? = null,
    val decoderPath: String? = null,
    val joinerPath: String? = null,
    val tokensPath: String? = null,
    val convFrontendPath: String? = null,
    val tokenizerDirPath: String? = null,
) {
    val sizeFormatted: String get() = formatFileSize(sizeBytes)
}