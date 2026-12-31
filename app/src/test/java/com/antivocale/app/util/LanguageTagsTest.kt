package com.antivocale.app.util

import org.junit.Assert.assertEquals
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
}
