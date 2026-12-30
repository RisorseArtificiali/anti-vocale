package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 slice 1: the AC1 corpus, twenty invented Italian voice-message
 * texts (the maintainer decision of 2026-12-23 allows invented text; these
 * are the same twenty of the AC1 CLOSED note, same reference time, Wednesday
 * 2026-12-30 10:00 Europe/Rome). The AC1 ground truth counts 16 date or time
 * mentions, 3 phones, 4 addresses, 2 emails, 1 URL and 1 flight. This slice
 * owns dates, times, phones and emails: the pin below expects every one of
 * the 16 date or time mentions found and resolved, the phones and emails
 * with their normalized values, and addresses and the flight deliberately
 * silent (a later model slice owns address detection; flights are out of
 * scope). The span assertions keep the substring law honest on real-shaped
 * input, and one EXTRA legitimate date mention (the bare lunedì of phrase 6,
 * which the AC1 truth did not count) is pinned rather than hidden.
 */
class ActionableCorpusTest {

    private val zone = Ac1Reference.zone
    private val reference = Ac1Reference.reference
    private val extractor = TranscriptEntityExtractor.withShippedGrammars()

    private val phrases = listOf(
        "Ciao Marta, ci vediamo domani alle cinque davanti alla stazione, porta i documenti.",
        "Ti confermo la cena di venerdì sera alle 20:30 da Gino, ho prenotato per quattro.",
        "Il dentista ha spostato l'appuntamento al 14 gennaio alle 9.15, ricordati la tessera.",
        "Chiamami al 347 5550142 quando esci dal lavoro, così ci organizziamo.",
        "L'indirizzo è via Garibaldi 12, 40121 Bologna, suona al secondo campanello.",
        "Mandami il preventivo a info chiocciola officinarossi punto it entro lunedì.",
        "Guarda il sito www.orariotreni-esempio.it per vedere se c'è lo sciopero.",
        "Giovedì prossimo alle sedici e trenta ho la riunione dei genitori, non posso venire.",
        "Il pacco arriva dopodomani tra le dieci e mezzogiorno, c'è qualcuno in casa?",
        "Ci troviamo in piazza Gramsci verso le sette, poi andiamo a piedi.",
        "Il numero dell'idraulico è zero cinque uno, cinque cinque cinque, zero uno nove otto.",
        "Ho il volo AZ 1234 il 3 febbraio alle 6:40 da Linate, mi accompagni tu?",
        "La scadenza della bolletta è il trenta di questo mese, pagala tu per favore.",
        "Passa in farmacia in corso Italia 45 a Torino, chiude alle 19:30.",
        "Scrivimi a luca.bianchi@posta-esempio.it che ti giro la fattura.",
        "Tra due settimane partiamo per il mare, torniamo domenica ventidue.",
        "Stasera alle nove c'è la partita, vieni da noi in viale dei Mille 8?",
        "Il corso di nuoto inizia lunedì 12 alle 17, il costo è di 80 euro al mese.",
        "Richiamami domattina prima delle otto al numero 051 5550177.",
        "Ci sentiamo la settimana prossima, magari mercoledì pomeriggio verso le tre.",
    )

    private fun extract(text: String): List<ExtractedEntity> =
        extractor.extract(text, ExtractionContext(reference.toInstant().toEpochMilli(), zone), "it")

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Ac1Reference.millis(year, month, day, hour, minute)

    /** Asserts the phrase's date or time entities in order: span, resolved start, end, hasTime. */
    private fun assertDateTimes(phraseIndex: Int, vararg expected: Expected) {
        val entities = extract(phrases[phraseIndex]).filter { it.type == EntityType.DATE_TIME }
        assertEquals("phrase ${phraseIndex + 1} date/time count", expected.size, entities.size)
        entities.zip(expected.toList()).forEachIndexed { i, (entity, exp) ->
            val resolution = entity.dateTime
            assertEquals("phrase ${phraseIndex + 1} entity ${i + 1} span", exp.span, entity.coveredText)
            assertEquals("phrase ${phraseIndex + 1} entity ${i + 1} start", exp.startMs, resolution?.startMs)
            assertEquals("phrase ${phraseIndex + 1} entity ${i + 1} end", exp.endMs, resolution?.endMs)
            assertEquals("phrase ${phraseIndex + 1} entity ${i + 1} hasTime", exp.hasTime, resolution?.hasExplicitTime)
        }
    }

    private data class Expected(
        val span: String,
        val startMs: Long,
        val endMs: Long? = null,
        val hasTime: Boolean = true,
    )

    @Test
    fun allTwentyPhrasesObeyTheSubstringLaw() {
        for ((index, phrase) in phrases.withIndex()) {
            for (entity in extract(phrase)) {
                assertEquals(
                    "phrase ${index + 1} ${entity.type}",
                    phrase.substring(entity.start, entity.end),
                    entity.coveredText,
                )
            }
        }
    }

    @Test
    fun theSixteenDateAndTimeMentionsAreFoundAndResolved() {
        // 1 domani alle cinque = afternoon by the decided ambiguity
        assertDateTimes(
            0,
            Expected("domani alle cinque", millis(2026, 12, 31, 17, 0)),
        )
        // 2 venerdì sera alle 20:30 (the next Friday after Wednesday is Jan 1)
        assertDateTimes(1, Expected("venerdì sera alle 20:30", millis(2027, 1, 1, 20, 30)))
        // 3 14 gennaio alle 9.15, digits as written
        assertDateTimes(2, Expected("14 gennaio alle 9.15", millis(2027, 1, 14, 9, 15)))
        // 8 giovedì prossimo alle sedici e trenta
        assertDateTimes(7, Expected("Giovedì prossimo alle sedici e trenta", millis(2026, 12, 31, 16, 30)))
        // 9 dopodomani tra le dieci e mezzogiorno
        assertDateTimes(
            8,
            Expected(
                "dopodomani tra le dieci e mezzogiorno",
                millis(2027, 1, 1, 10, 0),
                endMs = millis(2027, 1, 1, 12, 0),
            ),
        )
        // 10 verso le sette
        assertDateTimes(9, Expected("verso le sette", millis(2026, 12, 30, 19, 0)))
        // 12 3 febbraio alle 6:40
        assertDateTimes(11, Expected("3 febbraio alle 6:40", millis(2027, 2, 3, 6, 40)))
        // 13 trenta di questo mese (today, day-level)
        assertDateTimes(12, Expected("trenta di questo mese", millis(2026, 12, 30, 0, 0), hasTime = false))
        // 14 19:30
        assertDateTimes(13, Expected("alle 19:30", millis(2026, 12, 30, 19, 30)))
        // 16 tra due settimane + domenica ventidue (day-of-month rule, weekday never overrides)
        assertDateTimes(
            15,
            Expected("Tra due settimane", millis(2027, 1, 13, 0, 0), hasTime = false),
            Expected("domenica ventidue", millis(2027, 1, 22, 0, 0), hasTime = false),
        )
        // 17 stasera alle nove
        assertDateTimes(16, Expected("Stasera alle nove", millis(2026, 12, 30, 21, 0)))
        // 18 lunedì 12 alle 17 (day-of-month rule: the next 12th)
        assertDateTimes(17, Expected("lunedì 12 alle 17", millis(2027, 1, 12, 17, 0)))
        // 19 domattina prima delle otto
        assertDateTimes(18, Expected("domattina prima delle otto", millis(2026, 12, 31, 8, 0)))
        // 20 la settimana prossima (7-day interval) + mercoledì pomeriggio verso le tre
        assertDateTimes(
            19,
            Expected(
                "la settimana prossima",
                millis(2027, 1, 4, 0, 0),
                endMs = millis(2027, 1, 11, 0, 0),
                hasTime = false,
            ),
            Expected("mercoledì pomeriggio verso le tre", millis(2027, 1, 6, 15, 0)),
        )
    }

    @Test
    fun theOneExtraDateMentionOfPhraseSixIsPinned() {
        // "entro lunedì": the AC1 truth did not count this mention; the grammar
        // legitimately finds the bare weekday (the span stays off "entro",
        // which is not a temporal preposition here).
        assertDateTimes(5, Expected("lunedì", millis(2027, 1, 4, 0, 0), hasTime = false))
    }

    @Test
    fun theThreePhonesSurfaceWithNormalizedDigits() {
        val phone4 = extract(phrases[3]).single { it.type == EntityType.PHONE }
        assertEquals("347 5550142", phone4.coveredText)
        assertEquals("3475550142", phone4.normalizedValue)

        val phone11 = extract(phrases[10]).single { it.type == EntityType.PHONE }
        assertEquals("zero cinque uno, cinque cinque cinque, zero uno nove otto", phone11.coveredText)
        assertEquals("0515550198", phone11.normalizedValue)

        val phone19 = extract(phrases[18]).single { it.type == EntityType.PHONE }
        assertEquals("051 5550177", phone19.coveredText)
        assertEquals("0515550177", phone19.normalizedValue)
    }

    @Test
    fun bothEmailsSurfaceOneWrittenOneSpoken() {
        val email6 = extract(phrases[5]).single { it.type == EntityType.EMAIL }
        assertEquals("info chiocciola officinarossi punto it", email6.coveredText)
        assertEquals("info@officinarossi.it", email6.normalizedValue)

        val email15 = extract(phrases[14]).single { it.type == EntityType.EMAIL }
        assertEquals("luca.bianchi@posta-esempio.it", email15.coveredText)
        assertEquals("luca.bianchi@posta-esempio.it", email15.normalizedValue)
    }

    @Test
    fun theSingleUrlSurfaces() {
        val url7 = extract(phrases[6]).single { it.type == EntityType.URL }
        assertEquals("www.orariotreni-esempio.it", url7.coveredText)
        assertEquals("www.orariotreni-esempio.it", url7.normalizedValue)
    }

    @Test
    fun addressesAndTheFlightStaySilentThisSlice() {
        // Phrases 5, 10, 14, 17 carry the four address mentions; 12 carries
        // the flight. None may surface: address detection is the later model
        // slice and flights are out of scope.
        assertTrue(extract(phrases[4]).isEmpty())
        assertTrue(extract(phrases[9]).none { it.type == EntityType.ADDRESS })
        assertTrue(extract(phrases[13]).none { it.type == EntityType.ADDRESS })
        assertTrue(extract(phrases[16]).none { it.type == EntityType.ADDRESS })
        assertTrue(extract(phrases[11]).none { it.type != EntityType.DATE_TIME })
    }

    @Test
    fun theCountsMatchTheGroundTruthForThisSlice() {
        var dateTimes = 0
        var phones = 0
        var emails = 0
        var urls = 0
        var addresses = 0
        for (phrase in phrases) {
            for (entity in extract(phrase)) {
                when (entity.type) {
                    EntityType.DATE_TIME -> dateTimes++
                    EntityType.PHONE -> phones++
                    EntityType.EMAIL -> emails++
                    EntityType.URL -> urls++
                    EntityType.ADDRESS -> addresses++
                }
            }
        }
        // 16 counted mentions + the extra lunedì of phrase 6; 3 phones,
        // 2 emails, 1 URL, 0 addresses (out of scope this slice).
        assertEquals(17, dateTimes)
        assertEquals(3, phones)
        assertEquals(2, emails)
        assertEquals(1, urls)
        assertEquals(0, addresses)
    }
}
