package com.antivocale.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1400: the table pins the shared primary-subtag contract every
 * migrated caller relies on. The last two rows are the boundary the
 * migration decisions lean on: the trim runs FIRST, so a space before the
 * separator survives inside the subtag ("en -US" keeps its trailing
 * space, which is why OpenTranscribeProviderService, whose own chain
 * trims after the cut, does not migrate), and a leading separator empties
 * the tag.
 */
class LanguageTagsTest {

    @Test
    fun `primary subtag table`() {
        val cases = listOf(
            "it-IT" to "it",
            "it_IT" to "it",
            "IT" to "it",
            "IT_CH" to "it",
            " it " to "it",
            "es_419" to "es",
            "zh-Hant-TW" to "zh",
            "" to "",
            "   " to "",
            "en -US" to "en ",
            "-en" to "",
        )
        for ((tag, expected) in cases) {
            assertEquals("primary subtag of <$tag>", expected, LanguageTags.primarySubtag(tag))
        }
    }

    // TASK-1409 B1-fix (review rule 6): the comparison base folds the
    // Norwegian macro and the Java legacy aliases; sameLanguage is the ONE
    // membership comparator the coverage check, the pin state and the
    // picker ride.
    @Test
    fun `comparison base table`() {
        val cases = listOf(
            "nb" to "no",
            "nn" to "no",
            "no-Bokmål" to "no",
            "no-Nynorsk" to "no",
            "iw" to "he",
            "he-IL" to "he",
            "in" to "id",
            "id-ID" to "id",
            "zh-Hans" to "zh",
            "sr_latn" to "sr",
            "it" to "it",
        )
        for ((tag, expected) in cases) {
            assertEquals("comparison base of <$tag>", expected, LanguageTags.comparisonBase(tag))
        }
    }

    @Test
    fun `sameLanguage table`() {
        assertTrue(LanguageTags.sameLanguage("nb", "no-Bokmål"))
        assertTrue(LanguageTags.sameLanguage("no-Nynorsk", "nn"))
        assertTrue(LanguageTags.sameLanguage("iw", "he-IL"))
        assertTrue(LanguageTags.sameLanguage("in", "id"))
        assertTrue(LanguageTags.sameLanguage("zh", "zh-Hant"))
        assertFalse(LanguageTags.sameLanguage("ku-Arab", "en"))
        assertFalse(LanguageTags.sameLanguage("sr", "hr"))
    }
}
