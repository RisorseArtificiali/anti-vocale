package com.antivocale.app.transcription

import com.antivocale.app.transcription.TinyAsrLanguageChoice.Decision
import com.antivocale.app.transcription.TinyAsrLanguageChoice.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1409: the language-choice rules, one test per rule of the
 * measured design (the task notes' six points). Pure JVM: no engine, no
 * Android.
 */
class TinyAsrLanguageChoiceTest {

    private val pack = listOf("en", "es", "it", "pt")

    @Test
    fun `an explicit pin wins and tinylid never runs`() {
        // Detection says Spanish at 0.99: irrelevant, the pin is Italian.
        val d = TinyAsrLanguageChoice.choose(
            pinned = "it",
            packLanguages = pack,
            detectedEveryLanguage = Verdict("es", 0.99f),
            detectedAmongPack = Verdict("es", 0.99f))
        assertEquals(Decision.Use("it"), d)
    }

    @Test
    fun `a pin is matched case-insensitively and answered in the engine's code`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "IT",
            packLanguages = listOf("en", "es", "it", "pt"),
            detectedEveryLanguage = null,
            detectedAmongPack = null)
        assertEquals(Decision.Use("it"), d)
    }

    @Test
    fun `a pin the pack does not cover is the typed error`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "de",
            packLanguages = pack,
            detectedEveryLanguage = null,
            detectedAmongPack = null)
        assertEquals(Decision.NotAvailable("de", pack), d)
    }

    @Test
    fun `auto uses the heard language when the pack has it`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("pt", 0.31f),
            detectedAmongPack = null)
        assertEquals(Decision.Use("pt"), d)
    }

    @Test
    fun `a confident heard language outside the pack refuses with the language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "",
            packLanguages = pack,
            detectedEveryLanguage = Verdict("ru", 0.7f),
            detectedAmongPack = null)
        assertEquals(Decision.NotAvailable("ru", pack), d)
    }

    @Test
    fun `just below the threshold does not refuse`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("de", 0.69f),
            detectedAmongPack = null)
        // Falls through to the among-pack arm (absent here): pack first.
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `below the threshold the choice runs among the installed languages only`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("de", 0.4f),
            detectedAmongPack = Verdict("it", 0.55f))
        assertEquals(Decision.Use("it"), d)
    }

    @Test
    fun `no speech at all falls back to the pack's first language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("", 0f),
            detectedAmongPack = Verdict("", 0f))
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `detection unavailable falls back to the pack's first language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = null,
            detectedAmongPack = null)
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `an empty pack is the typed error, never a crash`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = emptyList(),
            detectedEveryLanguage = Verdict("it", 0.9f),
            detectedAmongPack = null)
        assertEquals(Decision.NotAvailable("", emptyList()), d)
    }

    // TASK-1409 B1: base-language coverage. The 38 packs declare script
    // and dialect codes the engine echoes (zh-Hans, no-Bokmål, sr_latn,
    // ja-Kana), while a user's pin and the phone-language resolution can
    // carry the bare language. A shared BASE language covers.

    @Test
    fun `a bare-code pin covers a script-variant pack code`() {
        val zhPack = listOf("zh-Hans", "zh-Hant")
        val d = TinyAsrLanguageChoice.choose(
            pinned = "zh",
            packLanguages = zhPack,
            detectedEveryLanguage = null,
            detectedAmongPack = null)
        // The ENGINE's own code wins: beginTranscription needs a code of
        // languages(), not the caller's spelling.
        assertEquals(Decision.Use("zh-Hans"), d)
    }

    @Test
    fun `isCovered matches the base language either way`() {
        assertTrue(TinyAsrLanguageChoice.isCovered("zh", listOf("zh-Hans", "zh-Hant")))
        assertTrue(TinyAsrLanguageChoice.isCovered("sr", listOf("bg", "sr_latn", "hr")))
        assertTrue(TinyAsrLanguageChoice.isCovered("ja-Kana", listOf("ja", "ja-Hira")))
        assertFalse(TinyAsrLanguageChoice.isCovered("zh", listOf("en", "es", "it", "pt")))
    }

    @Test
    fun `a heard base code maps into the pack's engine code`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = zhPack(),
            detectedEveryLanguage = Verdict("zh-Hans", 0.95f),
            detectedAmongPack = null)
        assertEquals(Decision.Use("zh-Hans"), d)
    }

    private fun zhPack() = listOf("zh-Hans", "zh-Hant")
}
