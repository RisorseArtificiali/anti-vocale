package com.antivocale.app.transcription

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.catalog.BundledCatalog
import io.mockk.every
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Contract tests proving the model managers are fully catalog-driven: storage
 * dirs, known variant dir names, REQUIRED_FILES and (per-variant) file validation
 * all come from the bundled catalog, so no download/validation metadata lives in
 * manager code anymore.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ModelManagerCatalogTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BundledCatalog.attach(context)
    }

    private fun installVariant(entryId: String, dirName: String, storageDir: String) {
        val entry = BundledCatalog.byId(entryId)!!
        val variant = entry.variants.first { it.dirName == dirName }
        val modelDir = File(context.filesDir, "$storageDir/$dirName")
        variant.files.forEach { file ->
            val f = File(modelDir, file.name)
            f.parentFile?.mkdirs()
            f.writeText("mock-model-bytes")
        }
    }

    // TASK-932 (GH #176): the fast first-pass resolution behind the
    // two-pass toggle. Streaming preferred, smallest installed otherwise,
    // null when nothing qualifies.

    @Test
    fun `installedFastEntryId prefers the streaming entry over smaller installs`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installVariant(
            BuiltInBackendIds.NEMOTRON,
            "nemotron-3.5-asr-streaming-0.6b-1120ms-int8", "nemotron")
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.NEMOTRON,
                SherpaModelManager.installedFastEntryId(context, null))
        }
    }

    @Test
    fun `installedFastEntryId falls back to the smallest installed catalog entry`() {
        installVariant(BuiltInBackendIds.PARAKEET, "parakeet-tdt-0.6b-v3-int8", "parakeet-tdt")
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(context, null))
        }
    }

    @Test
    fun `installedFastEntryId is null when nothing is installed`() {
        kotlinx.coroutines.runBlocking {
            assertNull(SherpaModelManager.installedFastEntryId(context, null))
        }
    }

    // TASK-1409 B1-fix (review rule 1a): the picker's offered set for
    // TinyASR is the installed packs' languages DEDUPED TO BASE LANGUAGES;
    // the raw engine spellings (zh-Hans, no-Bokmål, sr_latn) never reach
    // the selector, because the pin is ONE global preference that other
    // engines (sherpa's Whisper lang2id) validate literally.
    @Test
    fun `tinyasrCoverage dedups the installed packs to base languages`() {
        installTinyasrPack("en-es-it-pt")
        installTinyasrPack("zh")
        kotlinx.coroutines.runBlocking {
            assertEquals(
                setOf("en", "es", "it", "pt", "zh"),
                SherpaModelManager.tinyasrCoverage(context))
        }
    }

    // TASK-1409 B2-fix (rule 3): a set-aside pack is NOT coverage. Both
    // consumers of the union (the Settings picker's offered set and the
    // fast two-pass arm's tinyasr eligibility) must not route a note onto
    // a pack the loader refuses; and the all-set-aside shape must answer
    // EMPTY coverage, never the catalog's offered fallback.
    @Test
    fun `a set-aside pack leaves the coverage and the fast arm empty`() {
        val enDir = installTinyasrPack("en-es-it-pt")
        val zhDir = installTinyasrPack("zh")
        TinyAsrPackQuarantine.quarantine(context, enDir.absolutePath)
        TinyAsrPackQuarantine.quarantine(context, zhDir.absolutePath)
        kotlinx.coroutines.runBlocking {
            assertEquals("no installed pack may serve; the catalog fallback must not fire",
                emptySet<String>(), SherpaModelManager.tinyasrCoverage(context))
            // The fast arm reads the SAME union: with it empty the tinyasr
            // candidate is ineligible for any pin (the walk then moves on).
            assertEquals(false, SherpaModelManager.tinyasrFastArmEligible(
                BuiltInBackendIds.TINYASR, "en",
                SherpaModelManager.tinyasrCoverage(context)))
        }
        // And a surviving pack keeps only ITS languages counted.
        TinyAsrPackQuarantine.lift(context, zhDir.absolutePath)
        kotlinx.coroutines.runBlocking {
            assertEquals(setOf("zh"), SherpaModelManager.tinyasrCoverage(context))
        }
    }

    /** Unpacked-name staging for one TinyASR pack (the ONE shared fixture). */
    private fun installTinyasrPack(variantName: String) =
        stageTinyasrPack(context.filesDir, variantName)

    // TASK-932 review F1 (GH #176): the accurate side (the refinement pin,
    // else the selected backend) is excluded from BOTH arms, so the smallest
    // or streaming candidate can never equal the refinement target.

    @Test
    fun `excluding the smallest installed entry falls through to the next smallest`() {
        // GH #176's shape in miniature: parakeet (640 default-variant size)
        // is the smallest install, so WITHOUT the exclusion the resolver
        // returned the selected backend itself and the gate locked a
        // two-model setup as degenerate.
        installVariant(BuiltInBackendIds.PARAKEET, "parakeet-tdt-0.6b-v3-int8", "parakeet-tdt")
        installVariant(BuiltInBackendIds.QWEN3_ASR, "sherpa-onnx-qwen3-asr-0.6b-int4", "qwen3-asr")
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.QWEN3_ASR,
                SherpaModelManager.installedFastEntryId(context, BuiltInBackendIds.PARAKEET))
        }
    }

    @Test
    fun `excluding the streaming entry falls through to the smallest other install`() {
        installVariant(BuiltInBackendIds.PARAKEET, "parakeet-tdt-0.6b-v3-int8", "parakeet-tdt")
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installVariant(
            BuiltInBackendIds.NEMOTRON,
            "nemotron-3.5-asr-streaming-0.6b-1120ms-int8", "nemotron")
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(context, BuiltInBackendIds.NEMOTRON))
        }
    }

    @Test
    fun `installedFastEntryId never returns the llm entry`() {
        // The LLM is the one non-audio-recognizer catalog entry; the two-pass
        // fast arm must stay a speech model even when it is the only install.
        installVariant("llm", "gemma-4-e2b", "models")
        kotlinx.coroutines.runBlocking {
            assertNull(SherpaModelManager.installedFastEntryId(context, null))
        }
    }

    @Test
    fun `managers derive storage dirs and valid dir names from the catalog`() {
        fun assertEntry(entryId: String, storageDir: String) {
            val manager = SherpaModelManager.of(entryId)
            val entry = BundledCatalog.byId(entryId)!!
            assertEquals("storageDir for $entryId", File(context.filesDir, storageDir), manager.getModelStorageDir(context))
            assertEquals(
                "validModelDirNames for $entryId",
                entry.variants.map { it.dirName }.toSet(),
                manager.validModelDirNames)
        }
        assertEntry("sherpa-onnx", "parakeet-tdt")
        assertEntry("whisper", "whisper")
        assertEntry("qwen3-asr", "qwen3-asr")
        assertEntry("nemotron-streaming", "nemotron")
        assertEntry("gigaam", "gigaam-v4")
    }

    @Test
    fun `default-variant managers expose catalog REQUIRED_FILES`() {
        // TASK-1155: gigaam gained a second variant, so REQUIRED_FILES (the
        // default variant's names) is a default-variant fact, not a
        // single-variant one.
        assertEquals(
            BundledCatalog.byId("gigaam")!!.defaultVariant.files.map { it.name },
            SherpaModelManager.of("gigaam").REQUIRED_FILES)
        assertEquals(
            BundledCatalog.byId("nemotron-streaming")!!.defaultVariant.files.map { it.name },
            SherpaModelManager.of("nemotron-streaming").REQUIRED_FILES)
    }

    @Test
    fun `parakeet manager validates smoothquant against catalog files`() {
        val manager = SherpaModelManager.of("sherpa-onnx")
        val variantName = "smoothquant"
        val variant = BundledCatalog.byId("sherpa-onnx")!!.variants.first { it.name == variantName }
        installVariant("sherpa-onnx", variant.dirName, "parakeet-tdt")
        val dir = File(context.filesDir, "parakeet-tdt/${variant.dirName}")

        assertTrue(manager.isValidModelPath(dir.absolutePath))
        assertEquals(variantName, manager.detectVariant(variant.dirName))
        assertEquals(variantName, manager.validateModelDirectory(dir)?.variantName)
    }

    @Test
    fun `parakeet manager rejects a dir with missing onnx files`() {
        val manager = SherpaModelManager.of("sherpa-onnx")
        val dir = File(context.filesDir, "parakeet-tdt/parakeet-tdt-0.6b-v3-smoothquant")
        File(dir, "tokens.txt").apply { parentFile?.mkdirs(); writeText("x") }

        assertNull(manager.validateModelDirectory(dir))
        assertNull(manager.detectVariant("parakeet-tdt-0.6b-v3-unknown"))
    }

    @Test
    fun `whisper manager validates per-variant exact files`() {
        val manager = SherpaModelManager.of("whisper")
        val variantName = "turbo"
        val variant = BundledCatalog.byId("whisper")!!.variants.first { it.name == variantName }
        installVariant("whisper", variant.dirName, "whisper")
        val dir = File(context.filesDir, "whisper/${variant.dirName}")

        assertTrue(manager.isValidModelPath(dir.absolutePath))
        val model = manager.validateModelDirectory(dir)
        assertEquals(variantName, model?.variantName)
        val catalogVariant = BundledCatalog.byId("whisper")!!.variants.first { it.dirName == variant.dirName }
        assertEquals(
            File(dir, catalogVariant.files.first { it.name.contains("encoder") }.name).absolutePath,
            model?.encoderPath)
        assertNotNull(model?.decoderPath)
        assertNotNull(model?.tokensPath)
    }

    @Test
    fun `qwen3 manager requires the tokenizer subdirectory from the catalog`() {
        val manager = SherpaModelManager.of("qwen3-asr")
        val variantName = "0.6b-int4"
        val variant = BundledCatalog.byId("qwen3-asr")!!.variants.first { it.name == variantName }
        installVariant("qwen3-asr", variant.dirName, "qwen3-asr")
        val dir = File(context.filesDir, "qwen3-asr/${variant.dirName}")

        assertTrue(manager.isValidModelPath(dir.absolutePath))
        val model = manager.validateModelDirectory(dir)
        assertNotNull(model)
        assertTrue(model?.tokenizerDirPath?.endsWith("tokenizer") == true)
        assertEquals(variantName, manager.detectVariant(variant.dirName))
    }

    @Test
    fun `parakeet resolveActiveModelPath picks the first valid catalog variant`() {
        val manager = SherpaModelManager.of("sherpa-onnx")
        val stock = BundledCatalog.byId("sherpa-onnx")!!.variants.first { it.name == "stock-int8" }
        installVariant("sherpa-onnx", stock.dirName, "parakeet-tdt")
        val expected = File(context.filesDir, "parakeet-tdt/${stock.dirName}").absolutePath
        assertEquals(expected, manager.resolveActiveModelPath(context))
    }

    @Test
    fun `gigaam manager validates against catalog files`() {
        val manager = SherpaModelManager.of("gigaam")
        val variant = BundledCatalog.byId("gigaam")!!.defaultVariant
        installVariant("gigaam", variant.dirName, "gigaam-v4")
        val dir = File(context.filesDir, "gigaam-v4/${variant.dirName}")
        assertTrue(manager.isValidModelPath(dir.absolutePath))
        assertNotNull(manager.validateModelDirectory(dir))
    }

    @Test
    fun `gigaam manager validates the v3 compat variant at its pre-swap path`() {
        // TASK-1155: the 1.18.1 slot swap left v3 installs at the OLD parent
        // (files/gigaam-v3/gigaam-v3, not under the current storage dir); the
        // dirName-keyed validation must still resolve and accept them, or the
        // loader's heal would delete a working model after the update.
        val manager = SherpaModelManager.of("gigaam")
        val legacyDir = File(context.filesDir, "gigaam-v3/gigaam-v3")
        legacyDir.mkdirs()
        BundledCatalog.byId("gigaam")!!.variant("v3")!!.files.forEach { file ->
            File(legacyDir, file.name).writeText("mock-model-bytes")
        }
        assertTrue(manager.isValidModelPath(legacyDir.absolutePath))
        assertEquals("v3", manager.detectVariant(legacyDir.name))
        val validated = manager.validateModelDirectory(legacyDir)
        assertNotNull(validated)
        assertEquals("v3", validated!!.variantName)
    }

    // TASK-1167: a legacy-layout install (saved path validates, NOTHING in
    // the entry's storage) must satisfy the installed probes through the
    // fallbackPathFor seam, exactly as it satisfies the load site; without
    // the fallback the two-pass gate and the Settings toggle denied an
    // install the Models card showed as present.

    @Test
    fun `installedFastEntryId honors a legacy-path install through the fallback`() {
        // The validator keys on the variant dirName; a legacy install is
        // the SAME dir name under a different parent (the pre-catalog
        // layout), materialized here through the shared fixture helper.
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "imported")
        val legacyDir = File(context.filesDir, "imported/sherpa-onnx-whisper-small")

        kotlinx.coroutines.runBlocking {
            // Storage-only probe (the pre-1167 behavior): nothing resolves.
            assertNull(SherpaModelManager.installedFastEntryId(context, null))

            // With the saved path threaded in, the legacy install qualifies.
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(context, null) { entryId ->
                    if (entryId == BuiltInBackendIds.WHISPER) legacyDir.absolutePath else null
                })
        }
    }

    // TASK-1409 A2 (review): the TinyASR fast-arm language gate. The 37MB
    // pack wins the smallest-installed arm over every other entry, so
    // installing it used to silently replace the fast model of anyone it
    // cannot serve: a German preview through tinylid's typed refusal. The
    // rule: TinyASR is a fast-arm candidate only when the language
    // preference is a concrete pin its pack covers; auto/system (and the
    // phone sentinel, whose locale is not readable in the resolver) never
    // qualify. Every other entry is unconditionally eligible.

    /** The tinyasr variant dir with the UNPACKED names (the gate's
     * vocabulary); the default variant, through the ONE staging body. */
    private fun installTinyAsrPack() =
        stageTinyasrPack(
            context.filesDir,
            BundledCatalog.byId(BuiltInBackendIds.TINYASR)!!.defaultVariant.name)

    private fun preferencesWithLanguage(language: String): com.antivocale.app.data.PreferencesManager =
        io.mockk.mockk(relaxed = true) {
            every { transcriptionLanguage } returns kotlinx.coroutines.flow.flowOf(language)
            // The overload's per-entry saved-path probe walks every candidate's
            // flow; a relaxed-mock Flow explodes on first() (the modelPath trap).
            every { sherpaModelPath(any()) } returns kotlinx.coroutines.flow.flowOf(null)
        }

    @Test
    fun `tinyasr with a covered pin is the fast arm over a bigger install`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        // Sanity pin on the staging itself: the unpacked pack must satisfy
        // the manager's dir validity, or the resolver probe below lies.
        val staged = File(context.filesDir, "tinyasr/${BundledCatalog.byId(BuiltInBackendIds.TINYASR)!!.defaultVariant.dirName}")
        assertTrue(
            "staged tinyasr dir must validate: " +
                SherpaModelManager.of(BuiltInBackendIds.TINYASR).validModelDirNames,
            SherpaModelManager.of(BuiltInBackendIds.TINYASR).isValidModelPath(staged.absolutePath))
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.TINYASR,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("it")))
        }
    }

    @Test
    fun `tinyasr with an uncovered pin never takes the fast arm`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("de")))
        }
    }

    @Test
    fun `tinyasr in auto never takes the fast arm`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        kotlinx.coroutines.runBlocking {
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("")))
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("auto")))
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("phone")))
        }
    }

    @Test
    fun `tinyasr is the smallest install and the only fast arm only under its covered pin`() {
        // The two-model shape from the review: TinyASR alone installed must
        // not become the fast arm for audio it would refuse.
        installTinyAsrPack()
        kotlinx.coroutines.runBlocking {
            assertNull(SherpaModelManager.installedFastEntryId(
                context, null, preferencesWithLanguage("de")))
            assertEquals(
                BuiltInBackendIds.TINYASR,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("pt")))
        }
    }

    // TASK-1409 B1 (A3 item 6.1 closed): the per-run language OVERRIDE joins
    // the eligibility vocabulary, and any INSTALLED pack's coverage counts.

    @Test
    fun `a per-run override makes tinyasr eligible when the preference is auto`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        kotlinx.coroutines.runBlocking {
            // Preference auto: ineligible without the override.
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(context, null, preferencesWithLanguage("")))
            // The forced single-run language is covered: the smallest arm
            // may serve it.
            assertEquals(
                BuiltInBackendIds.TINYASR,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage(""), languageOverride = "it"))
        }
    }

    @Test
    fun `a per-run override excludes tinyasr when it is not covered`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        kotlinx.coroutines.runBlocking {
            // The preference alone would qualify; the override wins and
            // excludes the arm.
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("pt"), languageOverride = "de"))
        }
    }

    @Test
    fun `any installed pack's coverage qualifies the fast arm`() {
        installVariant(BuiltInBackendIds.WHISPER, "sherpa-onnx-whisper-small", "whisper")
        installTinyAsrPack()
        // A SECOND pack (zh; the default en-es-it-pt does not cover zh).
        stageTinyasrPack(context.filesDir, "zh")
        kotlinx.coroutines.runBlocking {
            // The base-language rule maps a bare zh pin into the zh pack.
            assertEquals(
                BuiltInBackendIds.TINYASR,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("zh")))
            // A language only a NON-installed pack covers does not qualify
            // (de sits in fr-de, not installed): no silent refusal arm.
            assertEquals(
                BuiltInBackendIds.WHISPER,
                SherpaModelManager.installedFastEntryId(
                    context, null, preferencesWithLanguage("de")))
        }
    }
}
