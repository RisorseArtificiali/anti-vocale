package com.antivocale.app.util

import com.antivocale.app.transcription.Language
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageNamesTest {

    @Test
    fun `every filter entry code resolves to a real native name`() {
        Language.FILTER_ENTRIES.forEach { code ->
            val name = LanguageNames.nativeLanguageName(code)
            assertTrue("Expected non-empty name for $code", name.isNotBlank())
            assertNotEquals(
                "Expected ICU resolution for $code, got the raw code back", code, name
            )
        }
    }

    @Test
    fun `capitalizes the first character of lowercase CLDR forms`() {
        assertEquals("Русский", LanguageNames.nativeLanguageName("ru"))
        assertEquals("Deutsch", LanguageNames.nativeLanguageName("de"))
    }

    @Test
    fun `region qualified tag keeps the region suffix`() {
        val name = LanguageNames.nativeLanguageName("pt-BR")
        assertTrue("expected region suffix in '$name'", name.startsWith("Português") && name.contains("("))
    }

    @Test
    fun `unresolvable codes fall back to the raw code`() {
        assertEquals("zz", LanguageNames.nativeLanguageName("zz"))
        assertEquals("", LanguageNames.nativeLanguageName(""))
        assertEquals("  ", LanguageNames.nativeLanguageName("  "))
    }

    // TASK-1409 B1-fix (review rule 6): TinyASR's engine declares
    // underscore-separated codes ("sr_latn"); in messages they must come
    // out as a language name, never the raw tag.
    @Test
    fun `underscore separated engine codes resolve to a language name`() {
        val native = LanguageNames.nativeLanguageName("sr_latn")
        assertNotEquals("the raw tag is not a name", "sr_latn", native)
        assertTrue("expected a resolved name for sr_latn, got '$native'", native.isNotBlank())

        val localized = LanguageNames.displayNameIn("sr_latn", java.util.Locale.ITALIAN)
        assertNotEquals("sr_latn", localized)
        assertTrue(localized.isNotBlank())
    }

    // TASK-1179: running text renders the UI-locale name, not the endonym.
    @Test
    fun displayNameInUsesTheTargetLocaleName() {
        assertEquals(
            "Russo",
            LanguageNames.displayNameIn("ru", java.util.Locale.ITALIAN),
        )
        assertEquals(
            "Russian",
            LanguageNames.displayNameIn("ru", java.util.Locale.ENGLISH),
        )
        assertEquals(
            "Tedesco",
            LanguageNames.displayNameIn("de", java.util.Locale.ITALIAN),
        )
    }

    @Test
    fun displayNameInFallsBackToTheEndonymWhenIcuCannotResolve() {
        // A code ICU cannot name in the target locale degrades to the
        // native name rather than the raw code.
        val unknown = LanguageNames.displayNameIn("zz", java.util.Locale.ITALIAN)
        assertEquals(LanguageNames.nativeLanguageName("zz"), unknown)
        assertEquals("", LanguageNames.displayNameIn("", java.util.Locale.ITALIAN))
    }
}
