package com.antivocale.app.ui.tabs

import com.antivocale.app.ui.viewmodel.LogEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1417 #1: the History language advisory must never suggest picking
 * a language the user already pinned. Since TASK-1409 B1-fix4 a row
 * records "auto" both when the user had no pin and when the row's model
 * could not apply the one they had, so the decision reads the user's
 * CURRENT preference too: a set pin (concrete or phone) silences the
 * advisory, an auto sentinel keeps the TASK-809 behavior.
 */
class HistoryTabLanguageAdvisoryTest {

    private val german = "Der Mann, der das Buch gelesen hat, ist nicht " +
        "der Lehrer, und wir haben das Buch nicht mit dem Zug mitgenommen, " +
        "aber ich sage das auch nicht weiter, weil das nicht stimmt."

    private fun audioRow(languagePin: String?) = LogEntry(
        taskId = "t1",
        type = LogEntry.Type.AUDIO,
        status = LogEntry.Status.SUCCESS,
        result = german,
        languagePin = languagePin,
    )

    @Test
    fun `advisory shows on the auto path when the user has no pin`() {
        assertTrue(showsLanguageAdvisory(audioRow(languagePin = null), "system", listOf("it")))
        assertTrue(showsLanguageAdvisory(audioRow(languagePin = "auto"), "auto", listOf("it")))
    }

    @Test
    fun `advisory stays silent when the user already set a pin`() {
        assertFalse("a concrete pin the row's model could not apply is still a set pin",
            showsLanguageAdvisory(audioRow(languagePin = "auto"), "it", listOf("it")))
        assertFalse("the phone sentinel is a set pin too",
            showsLanguageAdvisory(audioRow(languagePin = "auto"), "phone", listOf("it")))
    }

    @Test
    fun `a row that recorded an applied pin never advises`() {
        assertFalse(showsLanguageAdvisory(audioRow(languagePin = "de"), "auto", listOf("it")))
    }

    @Test
    fun `the TASK-809 gates survive the extraction`() {
        assertFalse("subtitle-sourced rows never advise",
            showsLanguageAdvisory(
                audioRow(languagePin = "auto").copy(
                    processingContext = """{"decodePath":"subtitle_import"}"""),
                "auto", listOf("it")))
        assertFalse("text rows never advise",
            showsLanguageAdvisory(
                audioRow(languagePin = "auto").copy(type = LogEntry.Type.TEXT),
                "auto", listOf("it")))
        assertFalse("a row still processing never advises",
            showsLanguageAdvisory(
                audioRow(languagePin = "auto").copy(status = LogEntry.Status.PROCESSING),
                "auto", listOf("it")))
        assertFalse("short transcripts give no honest guess",
            showsLanguageAdvisory(
                audioRow(languagePin = "auto").copy(result = "zu kurz"),
                "auto", listOf("it")))
        assertFalse("a transcript in a device language never advises",
            showsLanguageAdvisory(
                audioRow(languagePin = "auto"), "auto", listOf("de")))
    }

    @Test
    fun `blank legacy values follow the HEAD contract`() {
        // A blank STORED pin is not the auto path (the gate has always read
        // null-or-PREF_AUTO only), so such rows never advise; a blank USER
        // pin is the isAutoDetect third arm, not a set pin.
        assertFalse(showsLanguageAdvisory(audioRow(languagePin = ""), "", listOf("it")))
        assertTrue(showsLanguageAdvisory(audioRow(languagePin = null), "", listOf("it")))
    }
}
