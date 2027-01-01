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
            detectedAmongInstalled = Verdict("es", 0.99f),
            installedLanguages = pack)
        assertEquals(Decision.Use("it"), d)
    }

    @Test
    fun `a pin is matched case-insensitively and answered in the engine's code`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "IT",
            packLanguages = listOf("en", "es", "it", "pt"),
            detectedEveryLanguage = null,
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.Use("it"), d)
    }

    @Test
    fun `a pin the pack does not cover is the typed error`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "de",
            packLanguages = pack,
            detectedEveryLanguage = null,
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.NotAvailable("de", pack), d)
    }

    @Test
    fun `auto uses the heard language when the pack has it`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("pt", 0.31f),
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.Use("pt"), d)
    }

    @Test
    fun `a confident heard language outside the pack refuses with the language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = "",
            packLanguages = pack,
            detectedEveryLanguage = Verdict("ru", 0.7f),
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.NotAvailable("ru", pack), d)
    }

    @Test
    fun `just below the threshold does not refuse`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("de", 0.69f),
            detectedAmongInstalled = null,
            installedLanguages = pack)
        // Falls through to the among-pack arm (absent here): pack first.
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `below the threshold the choice runs among the installed languages`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("de", 0.4f),
            detectedAmongInstalled = Verdict("it", 0.55f),
            installedLanguages = pack)
        assertEquals(Decision.Use("it"), d)
    }

    // TASK-1409 B1-fix (review rule 3): below the threshold a verdict the
    // LOADED pack cannot serve but ANOTHER installed pack covers is the
    // switchable refusal carrying the installed union (rule 7b), not a
    // wrong-language decode inside the loaded pack.
    @Test
    fun `below the threshold an installed-but-not-loaded language is the switchable refusal`() {
        val union = pack + listOf("fr", "de")
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("fr", 0.4f),
            detectedAmongInstalled = Verdict("fr", 0.6f),
            installedLanguages = union)
        assertEquals(Decision.NotAvailable("fr", union, belowThresholdVerdict = true), d)

        // A verdict nothing installed covers (the defensive arm): the
        // loaded pack's deterministic first language stands.
        val unknown = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("ja", 0.4f),
            detectedAmongInstalled = Verdict("ja", 0.6f),
            installedLanguages = pack)
        assertEquals(Decision.Use("en"), unknown)
    }

    @Test
    fun `no speech at all falls back to the pack's first language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = Verdict("", 0f),
            detectedAmongInstalled = Verdict("", 0f),
            installedLanguages = pack)
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `detection unavailable falls back to the pack's first language`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = pack,
            detectedEveryLanguage = null,
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.Use("en"), d)
    }

    @Test
    fun `an empty pack is the typed error, never a crash`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = emptyList(),
            detectedEveryLanguage = Verdict("it", 0.9f),
            detectedAmongInstalled = null,
            installedLanguages = pack)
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
            detectedAmongInstalled = null,
            installedLanguages = pack)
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

    // TASK-1409 B1-fix (review rule 6): the Norwegian macro pair and the
    // Hebrew/Indonesian legacy aliases must cover too (a phone-locale pin
    // "nb" against the engine's "no-Bokmål" spelling, a Java-locale "iw"
    // against a canonical "he" pack).
    @Test
    fun `isCovered folds the Norwegian and legacy-alias pairs`() {
        assertTrue(TinyAsrLanguageChoice.isCovered("nb", listOf("no-Bokmål")))
        assertTrue(TinyAsrLanguageChoice.isCovered("nn", listOf("no-Nynorsk")))
        assertTrue(TinyAsrLanguageChoice.isCovered("no", listOf("no-Bokmål")))
        assertTrue(TinyAsrLanguageChoice.isCovered("iw", listOf("he")))
        assertTrue(TinyAsrLanguageChoice.isCovered("he", listOf("he")))
        assertTrue(TinyAsrLanguageChoice.isCovered("in", listOf("id")))
        assertFalse(TinyAsrLanguageChoice.isCovered("ku-Arab", listOf("en")))
    }

    @Test
    fun `a heard base code maps into the pack's engine code`() {
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = zhPack(),
            detectedEveryLanguage = Verdict("zh-Hans", 0.95f),
            detectedAmongInstalled = null,
            installedLanguages = pack)
        assertEquals(Decision.Use("zh-Hans"), d)
    }

    // ---- TASK-1409 B2-fix2 (rule A): the set-aside coverage refusal ----

    @Test
    fun `below the threshold a language only a set-aside pack covers is the switchable refusal`() {
        // The emulator shape inside the pure decision: the loaded pack is
        // Greek, the installed union (set-aside packs excluded) is Greek,
        // and the heard Italian sits ONLY in the set-aside pack's set.
        val d = TinyAsrLanguageChoice.choose(
            pinned = null,
            packLanguages = listOf("el"),
            detectedEveryLanguage = Verdict("it", 0.4f),
            detectedAmongInstalled = Verdict("it", 0.5f),
            installedLanguages = listOf("el"),
            setAsideLanguages = setOf("en", "es", "it", "pt"))
        assertTrue("the refusal, not a default-language decode (got $d)",
            d is Decision.NotAvailable)
        assertEquals("it", (d as Decision.NotAvailable).language)
        assertTrue(d.belowThresholdVerdict)
    }

    private fun zhPack() = listOf("zh-Hans", "zh-Hant")
}
