package com.antivocale.app.transcription

import com.antivocale.app.data.ModelFamily

import com.antivocale.app.data.ExternalModelRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-462: the forced-language axis for external models. The families whose
 * engines condition on language consume the request pin over their own
 * defaults; the capability flag drives the offered set and the override gate
 * (a pin on a transducer would be a silent lie).
 */
class ExternalForcedLanguageTest {

    private fun record(family: ModelFamily, languages: List<String> = emptyList()) = ExternalModelRecord(
        id = "u", displayName = "m", dir = "/m", family = family, modelType = "",
        languages = languages, source = com.antivocale.app.data.ExternalModelSource.LOCAL,
        sourceUrl = null, files = emptyMap(), sizeBytes = 0, importedAt = 0,
    )

    @Test
    fun `the offered set is the record languages for capable families only`() {
        assertEquals(
            setOf("it", "en"),
            TranscriptionLanguagePolicy.offeredLanguagesForExternal(
                record(ModelFamily.WHISPER, listOf("it", "en"))))
        // A transducer auto-detects: the truthful empty set (disabled card).
        assertEquals(
            emptySet<String>(),
            TranscriptionLanguagePolicy.offeredLanguagesForExternal(
                record(ModelFamily.TRANSDUCER, listOf("it"))))
    }

    @Test
    fun `the override passes only concrete pins on capable families`() {
        assertEquals(
            "it",
            TranscriptionLanguagePolicy.externalOverride(
                record(ModelFamily.WHISPER, listOf("it", "en")), "it"))
        // Auto means detection: the family defaults apply.
        assertEquals(
            "",
            TranscriptionLanguagePolicy.externalOverride(
                record(ModelFamily.WHISPER, listOf("it")), TranscriptionLanguagePolicy.PREF_AUTO))
        // A pin on an incapable family is dropped, not silently applied.
        assertEquals(
            "",
            TranscriptionLanguagePolicy.externalOverride(
                record(ModelFamily.TRANSDUCER, listOf("it")), "it"))
        // Review: the UNTOUCHED DEFAULT sentinel is detection too (it passed
        // through as a literal forced language before the fix).
        assertEquals(
            "",
            TranscriptionLanguagePolicy.externalOverride(
                record(ModelFamily.WHISPER, listOf("it")), TranscriptionLanguagePolicy.PREF_SYSTEM))
        // The phone pin resolves through the device locale like the built-ins.
        assertEquals(
            "it",
            TranscriptionLanguagePolicy.externalOverride(
                record(ModelFamily.WHISPER, listOf("it")), TranscriptionLanguagePolicy.PREF_PHONE,
                phoneLanguage = "it"))
    }

    @Test
    fun `whisper consumes the override over the record default`() {
        val config = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
            .buildModelConfig(record(ModelFamily.WHISPER, listOf("de")), 4, "cpu", "it")
        assertEquals("it", config.whisper.language)
        // No pin: the record default (detection when the list is empty).
        val auto = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
            .buildModelConfig(record(ModelFamily.WHISPER, listOf("de")), 4, "cpu", "")
        assertEquals("de", auto.whisper.language)
    }

    // ---- TASK-1409 B1-fix2 (review rule 1): the FINAL value that enters a
    // whisper config belongs to the whisper table, whatever source proposed
    // it (the pin, the record's own option, or the record's first declared
    // language); sherpa's decoder EXITS the process on anything else. The
    // shipped swiss-german catalog entry declares gsw and de-CH. ----

    private fun swissGerman(options: Map<String, String> = mapOf(
        "whisper.language" to "de")) = record(ModelFamily.WHISPER, listOf("de", "de-CH", "gsw"))
        .copy(options = options)

    @Test
    fun `a whisper pin outside the table detects, a regional one reduces`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        // gsw is not a whisper code: detection, never the process exit the
        // shipped entry produced when the record list gated the pin.
        assertEquals("", support.buildModelConfig(swissGerman(), 4, "cpu", "gsw").whisper.language)
        // de-CH reduces onto the base the table knows.
        assertEquals("de", support.buildModelConfig(swissGerman(), 4, "cpu", "de-CH").whisper.language)
        // The table's own codes pass untouched.
        assertEquals("it", support.buildModelConfig(swissGerman(), 4, "cpu", "it").whisper.language)
        // The B1-fix regression: the pin the user spelled keeps its
        // spelling when the table knows it, whatever the record declares.
        assertEquals("pt", support.buildModelConfig(
            record(ModelFamily.WHISPER, listOf("en", "pt-BR")), 4, "cpu", "pt").whisper.language)
    }

    @Test
    fun `the whisper record's own defaults pass the same vocabulary`() {
        val support = ModelFamilySupport.forFamily(ModelFamily.WHISPER)
        // An out-of-table option is retired to detection, not passed raw.
        assertEquals("", support.buildModelConfig(
            swissGerman(options = mapOf("whisper.language" to "gsw")), 4, "cpu", "")
            .whisper.language)
        // The first declared language is checked by the same rule.
        assertEquals("de", support.buildModelConfig(
            swissGerman(options = emptyMap()), 4, "cpu", "").whisper.language)
        assertEquals("", support.buildModelConfig(
            record(ModelFamily.WHISPER, listOf("gsw", "de-CH")), 4, "cpu", "").whisper.language)
    }

    /**
     * The lenient families at the pinned sherpa commit only LOG and degrade
     * (canary falls back to en, sensevoice to id 0), so their pins pass
     * through as they did before the B1-fix round: no vocabulary fold.
     */
    @Test
    fun `canary and sensevoice pass the pin and their defaults through raw`() {
        val canary = ModelFamilySupport.forFamily(ModelFamily.CANARY)
        assertEquals("de", canary.buildModelConfig(
            record(ModelFamily.CANARY), 4, "cpu", "de").canary.srcLang)
        // No pin on an empty record: the family's own "en" default stands.
        assertEquals("en", canary.buildModelConfig(
            record(ModelFamily.CANARY), 4, "cpu", "").canary.srcLang)
        // A record that names its language keeps it (import-time choice).
        assertEquals("es", canary.buildModelConfig(
            record(ModelFamily.CANARY, listOf("es")), 4, "cpu", "").canary.srcLang)
        val sense = ModelFamilySupport.forFamily(ModelFamily.SENSE_VOICE)
        assertEquals("zh", sense.buildModelConfig(
            record(ModelFamily.SENSE_VOICE), 4, "cpu", "zh").senseVoice.language)
        assertEquals("", sense.buildModelConfig(
            record(ModelFamily.SENSE_VOICE), 4, "cpu", "").senseVoice.language)
    }
}
