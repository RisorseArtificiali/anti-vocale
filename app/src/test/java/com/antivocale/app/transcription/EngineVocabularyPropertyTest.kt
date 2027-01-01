package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ExternalModelSource
import com.antivocale.app.data.ExternalModelEntryJson
import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1409 B1-fix2 (review rule 1), the property test: for EVERY shipped
 * external-catalog entry and EVERY bundled passLanguage variant, for every
 * pin drawn from every TinyASR pack's codes plus the review's named
 * stressors (pt-BR, zh-TW, iw, in, nb, nn, gsw), the language value that
 * leaves the resolution is empty or belongs to the DESTINATION's
 * authoritative vocabulary. A strict destination (whisper: sherpa's
 * decoder exits the process on a lang2id miss) can never receive an
 * unknown code from ANY source (the pin, the record's own option, or the
 * record's first declared language); a lenient destination receives the
 * pin as spelled; an incapable one receives nothing.
 */
class EngineVocabularyPropertyTest {

    /** The pin corpus: every code every TinyASR pack declares, plus the
     *  review's regional/alias stressors. */
    private val pins: Set<String> by lazy {
        val packCodes = bundledCatalogEntriesForTest()
            .first { it.id == BuiltInBackendIds.TINYASR }
            .variants.flatMap { it.languages }.toSet()
        packCodes + setOf("pt-BR", "zh-TW", "iw", "in", "nb", "nn", "gsw")
    }

    private fun recordOf(entry: ExternalModelEntryJson.Entry) = ExternalModelRecord(
        id = "prop", displayName = entry.name, dir = "/prop", family = entry.family,
        modelType = entry.modelType, languages = entry.languages,
        source = ExternalModelSource.LOCAL, sourceUrl = null, files = emptyMap(),
        sizeBytes = 0, importedAt = 0, options = entry.options, streaming = entry.streaming,
    )

    @Test
    fun `every external catalog entry resolves every pin into its destination's vocabulary`() {
        val catalogDir = RepoFiles.resolve("src/main/assets/external-catalog")
        val entries = catalogDir.listFiles { f -> f.extension == "json" }
            ?.filter { !it.name.startsWith("index") }
            ?: error("no external catalog at ${catalogDir.absolutePath}")
        assertTrue("the property needs the shipped entries (found ${entries.size})", entries.isNotEmpty())
        for (file in entries) {
            val entry = ExternalModelEntryJson.parse(file.readText())
            val record = recordOf(entry)
            val support = ModelFamilySupport.forFamily(entry.family)
            when (val vocabulary = support.languageVocabulary) {
                is DestinationVocabulary.Strict -> for (pin in pins) {
                    val value = TranscriptionLanguagePolicy.externalConfigLanguage(record, pin)
                    assertTrue(
                        "${file.name} pin=$pin left the strict vocabulary: '$value'",
                        value.isEmpty() || value in vocabulary.codes)
                }
                is DestinationVocabulary.Lenient -> for (pin in pins) {
                    val value = TranscriptionLanguagePolicy.externalConfigLanguage(record, pin)
                    assertTrue(
                        "${file.name} pin=$pin was not passed through: '$value'",
                        value == pin)
                }
                is DestinationVocabulary.None -> for (pin in pins) {
                    val value = TranscriptionLanguagePolicy.externalConfigLanguage(record, pin)
                    assertTrue(
                        "${file.name} pin=$pin reached an incapable engine: '$value'",
                        value.isEmpty())
                }
            }
        }
    }

    @Test
    fun `every bundled passLanguage variant resolves every pin into its own languages`() {
        val entries = bundledCatalogEntriesForTest().filter { it.flags.passLanguage }
        assertTrue("the property needs the passLanguage entries", entries.isNotEmpty())
        for (entry in entries) {
            // TinyASR's typed pack gate owns its vocabulary (the RAW
            // resolution feeds the gate, never the engine): the property
            // there is coverage-or-refusal, asserted below.
            if (entry.id == BuiltInBackendIds.TINYASR) continue
            for (variant in entry.variants) {
                val known = entry.languagesFor(variant).toSet()
                if (known.isEmpty()) continue
                for (pin in pins) {
                    val value = TranscriptionLanguagePolicy.resolveForEntry(
                        entry, pin, knownLanguages = known)
                    assertTrue(
                        "${entry.id}/${variant.name} pin=$pin left the variant: '$value'",
                        value.isEmpty() || value in known)
                }
            }
        }
    }

    @Test
    fun `every tinyasr pack answers every pin with coverage or a typed refusal`() {
        val entry = bundledCatalogEntriesForTest().first { it.id == BuiltInBackendIds.TINYASR }
        for (variant in entry.variants) {
            val pack = entry.languagesFor(variant)
            for (pin in pins) {
                val used = TinyAsrLanguageChoice.choose(
                    pinned = pin, packLanguages = pack,
                    detectedEveryLanguage = null, detectedAmongInstalled = null,
                    installedLanguages = pack)
                when (used) {
                    is TinyAsrLanguageChoice.Decision.Use -> assertTrue(
                        "${variant.name} pin=$pin chose an outside code: ${used.language}",
                        used.language in pack)
                    is TinyAsrLanguageChoice.Decision.NotAvailable -> assertTrue(
                        "${variant.name} pin=$pin is covered but was refused",
                        !TinyAsrLanguageChoice.isCovered(pin, pack))
                }
            }
        }
    }
}
