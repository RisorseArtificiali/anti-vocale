package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: Italian number words, 0 to 99, for the date/time grammar
 * (hours, minutes, day-of-month words, tra/fra counts) and the spoken phone
 * form (digit words). Nothing reusable existed in the project (recorded on
 * the task notes), so this is the one owner of the mapping.
 *
 * Accent tolerance is deliberate: ASR output frequently drops the accent on
 * ventitre, so both spellings parse. The elided compounds (ventuno,
 * ventotto, trentuno) are listed explicitly because Italian builds them by
 * dropping the tens word's final vowel, not by concatenation.
 */
object ItalianNumberWords {
    private val WORDS: Map<String, Int> = buildMap {
        put("zero", 0)
        put("uno", 1)
        put("una", 1)
        put("due", 2)
        put("tre", 3)
        put("quattro", 4)
        put("cinque", 5)
        put("sei", 6)
        put("sette", 7)
        put("otto", 8)
        put("nove", 9)
        put("dieci", 10)
        put("undici", 11)
        put("dodici", 12)
        put("tredici", 13)
        put("quattordici", 14)
        put("quindici", 15)
        put("sedici", 16)
        put("diciassette", 17)
        put("diciotto", 18)
        put("diciannove", 19)
        put("venti", 20)
        put("ventuno", 21)
        put("ventidue", 22)
        put("ventitre", 23)
        put("ventitré", 23)
        put("ventiquattro", 24)
        put("venticinque", 25)
        put("ventisei", 26)
        put("ventisette", 27)
        put("ventotto", 28)
        put("ventinove", 29)
        put("trenta", 30)
        put("trentuno", 31)
        put("trentadue", 32)
        put("trentatre", 33)
        put("trentatré", 33)
        put("trentaquattro", 34)
        put("trentacinque", 35)
        put("trentasei", 36)
        put("trentasette", 37)
        put("trentotto", 38)
        put("trentanove", 39)
        put("quaranta", 40)
        put("quarantuno", 41)
        put("quarantadue", 42)
        put("quarantatre", 43)
        put("quarantatré", 43)
        put("quarantaquattro", 44)
        put("quarantacinque", 45)
        put("quarantasei", 46)
        put("quarantasette", 47)
        put("quarantotto", 48)
        put("quarantanove", 49)
        put("cinquanta", 50)
        put("cinquantuno", 51)
        put("cinquantadue", 52)
        put("cinquantatre", 53)
        put("cinquantatré", 53)
        put("cinquantaquattro", 54)
        put("cinquantacinque", 55)
        put("cinquantasei", 56)
        put("cinquantasette", 57)
        put("cinquantotto", 58)
        put("cinquantanove", 59)
        put("sessanta", 60)
        put("sessantuno", 61)
        put("sessantadue", 62)
        put("sessantatre", 63)
        put("sessantatré", 63)
        put("sessantaquattro", 64)
        put("sessantacinque", 65)
        put("sessantasei", 66)
        put("sessantasette", 67)
        put("sessantotto", 68)
        put("sessantanove", 69)
        put("settanta", 70)
        put("settantuno", 71)
        put("settantadue", 72)
        put("settantatre", 73)
        put("settantatré", 73)
        put("settantaquattro", 74)
        put("settantacinque", 75)
        put("settantasei", 76)
        put("settantasette", 77)
        put("settantotto", 78)
        put("settantanove", 79)
        put("ottanta", 80)
        put("ottantuno", 81)
        put("ottantadue", 82)
        put("ottantatre", 83)
        put("ottantatré", 83)
        put("ottantaquattro", 84)
        put("ottantacinque", 85)
        put("ottantasei", 86)
        put("ottantasette", 87)
        put("ottantotto", 88)
        put("ottantanove", 89)
        put("novanta", 90)
        put("novantuno", 91)
        put("novantadue", 92)
        put("novantatre", 93)
        put("novantatré", 93)
        put("novantaquattro", 94)
        put("novantacinque", 95)
        put("novantasei", 96)
        put("novantasette", 97)
        put("novantotto", 98)
        put("novantanove", 99)
    }

    /** The value of [word] when it is an Italian number word 0..99 (accentless accepted), else null. Case sensitive on purpose: ASR output lowercases or capitalizes whole words, never titles them mid-sentence, and accepting capitalized "Tre" would also accept sentence-initial false friends like "Sette" used as a name; callers lower the token first. */
    fun parse(word: String): Int? = WORDS[word]

    /** The alternation of every number word, longest first, for the grammar's regex fragments. Longest-first keeps ventitré from matching as tre when a longer word wins the position. */
    fun regexAlternation(): String = WORDS.keys.sortedByDescending { it.length }.joinToString("|")

    /** The digit value of [word] when it is an Italian digit word (zero..nove), else null. */
    fun parseDigit(word: String): Int? {
        val value = WORDS[word] ?: return null
        return if (value in 0..9) value else null
    }
}
