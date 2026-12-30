package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 1: the Italian number-word table the date grammar and the
 * spoken phone form share. The pins cover each lexical family, the elided
 * compounds, both accented and accentless spellings, and the refusals.
 */
class ItalianNumberWordsTest {

    @Test
    fun unitsAndTeensParse() {
        for ((word, value) in listOf("zero" to 0, "uno" to 1, "una" to 1, "sette" to 7, "nove" to 9, "dieci" to 10, "quindici" to 15, "diciannove" to 19)) {
            assertEquals(word, value, ItalianNumberWords.parse(word))
        }
    }

    @Test
    fun tensAndElidedCompoundsParse() {
        for ((word, value) in listOf(
            "venti" to 20, "ventitre" to 23, "ventitré" to 23, "ventotto" to 28,
            "trenta" to 30, "trentuno" to 31, "trentotto" to 38,
            "quarantacinque" to 45, "cinquantadue" to 52, "sessanta" to 60,
            "settantatre" to 73, "settantatré" to 73, "ottantotto" to 88, "novantanove" to 99,
        )) {
            assertEquals(word, value, ItalianNumberWords.parse(word))
        }
    }

    @Test
    fun nonNumberWordsAreRefused() {
        for (word in listOf("mille", "secondo", "punto", "chiocciola", "", "ventiquattrore")) {
            assertNull(word, ItalianNumberWords.parse(word))
        }
    }

    @Test
    fun digitWordsAreZeroToNineAlone() {
        for ((word, value) in listOf("zero" to 0, "tre" to 3, "nove" to 9)) {
            assertEquals(word, value, ItalianNumberWords.parseDigit(word))
        }
        for (word in listOf("dieci", "trenta", "ventidue", "mille")) {
            assertNull(word, ItalianNumberWords.parseDigit(word))
        }
    }

    @Test
    fun theRegexAlternationCoversEveryWord() {
        val words = ItalianNumberWords.regexAlternation().split("|").toSet()
        assertEquals(ItalianNumberWords.regexAlternation().split("|").size, words.size)
        for (word in listOf("ventitré", "novantanove", "una")) {
            assertTrue(word, word in words)
        }
    }
}
