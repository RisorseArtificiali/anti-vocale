package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZonedDateTime

/**
 * TASK-1125 slice 1: the Italian date and time grammar, table-driven over
 * every covered form, every decided ambiguity, the false-positive guards
 * and the boundaries (midnight, end of month, end of year, the DST gap and
 * overlap, a weekday said on its own day). The reference instant is the
 * AC1 corpus reference (Wednesday 2026-12-30 10:00 Europe/Rome) unless a
 * test names another; nothing here reads a wall clock, which is the AC3
 * pin itself.
 */
class ItalianDateTimeGrammarTest {

    private val zone = Ac1Reference.zone
    private val reference = Ac1Reference.reference

    private fun context(ref: ZonedDateTime = reference) = ExtractionContext(ref.toInstant().toEpochMilli(), zone)

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, ref: ZonedDateTime = reference): Long =
        Ac1Reference.millis(year, month, day, hour, minute, ref)

    private fun extract(text: String, ref: ZonedDateTime = reference) =
        ItalianDateTimeGrammar.extractEntities(text, context(ref))

    /** One DATE_TIME entity at [expectedStart] (and [expectedEnd] for intervals), with the span pin. */
    private fun assertDateTime(
        text: String,
        expectedStart: Long,
        expectedEnd: Long? = null,
        expectedHasTime: Boolean = true,
        expectedSpan: String? = null,
        ref: ZonedDateTime = reference,
    ) {
        val entities = extract(text, ref)
        assertEquals("entities of <$text>", 1, entities.size)
        val entity = entities.single()
        assertEquals("type of <$text>", EntityType.DATE_TIME, entity.type)
        val resolution = entity.dateTime!!
        assertEquals("start of <$text>", expectedStart, resolution.startMs)
        assertEquals("end of <$text>", expectedEnd, resolution.endMs)
        assertEquals("hasTime of <$text>", expectedHasTime, resolution.hasExplicitTime)
        if (expectedSpan != null) assertEquals("span of <$text>", expectedSpan, entity.coveredText)
        assertEquals("substring law on <$text>", text.substring(entity.start, entity.end), entity.coveredText)
    }

    private fun assertNoEntities(text: String, ref: ZonedDateTime = reference) {
        assertTrue("nothing expected in <$text>", extract(text, ref).isEmpty())
    }

    // --------------------------------------------------- relative day words

    @Test
    fun relativeDayWordsResolveAgainstTheReferenceDay() {
        assertDateTime("Ci vediamo oggi.", millis(2026, 12, 30, 0, 0), expectedHasTime = false, expectedSpan = "oggi")
        assertDateTime("Ci vediamo domani.", millis(2026, 12, 31, 0, 0), expectedHasTime = false)
        assertDateTime("Ci vediamo dopodomani.", millis(2027, 1, 1, 0, 0), expectedHasTime = false)
        assertDateTime("Ci siamo visti ieri.", millis(2026, 12, 29, 0, 0), expectedHasTime = false)
        assertDateTime("Stasera c'è la partita.", millis(2026, 12, 30, 0, 0), expectedHasTime = false)
        assertDateTime("Stanotte non dormo.", millis(2026, 12, 30, 0, 0), expectedHasTime = false)
        assertDateTime("Domattina parto.", millis(2026, 12, 31, 0, 0), expectedHasTime = false)
        assertDateTime("Stamattina ho corso.", millis(2026, 12, 30, 0, 0), expectedHasTime = false)
    }

    @Test
    fun aPartOfTheDayWordAttachesToTheRelativeDay() {
        assertDateTime("Domani pomeriggio vado dal medico.", millis(2026, 12, 31, 0, 0), expectedHasTime = false, expectedSpan = "Domani pomeriggio")
        assertDateTime("Oggi sera lavoro.", millis(2026, 12, 30, 0, 0), expectedHasTime = false)
    }

    @Test
    fun aDifferentReferenceMovesEveryResolution() {
        val otherRef = ZonedDateTime.of(2027, 3, 1, 8, 0, 0, 0, zone)
        assertDateTime("Ci vediamo domani.", millis(2027, 3, 2, 0, 0, otherRef), expectedHasTime = false, ref = otherRef)
    }

    // ------------------------------------------------------------- weekdays

    @Test
    fun weekdaysResolveToTheNextStrictlyFutureOccurrence() {
        assertDateTime("Ci vediamo domenica.", millis(2027, 1, 3, 0, 0), expectedHasTime = false)
        assertDateTime("Giovedi prossimo ho la riunione.", millis(2026, 12, 31, 0, 0), expectedHasTime = false, expectedSpan = "Giovedi prossimo")
        assertDateTime("Ci vediamo sabato.", millis(2027, 1, 2, 0, 0), expectedHasTime = false)
    }

    @Test
    fun aWeekdaySaidOnItsOwnDayGoesToTheNextWeek() {
        val sundayRef = ZonedDateTime.of(2026, 12, 27, 10, 0, 0, 0, zone)
        assertDateTime("Ci vediamo domenica.", millis(2027, 1, 3, 0, 0, sundayRef), expectedHasTime = false, ref = sundayRef)
        assertDateTime("Ci vediamo mercoledì.", millis(2027, 1, 6, 0, 0), expectedHasTime = false)
    }

    @Test
    fun weekdayPlusDomSurvivesAShortMonthGap() {
        // The next 31st from the first of April is 60 days out: the search
        // window must be 62 days (code review: a 31-day window crashed).
        val aprilRef = ZonedDateTime.of(2027, 4, 1, 9, 0, 0, 0, zone)
        assertDateTime("Ci vediamo sabato 31.", millis(2027, 5, 31, 0, 0, aprilRef), expectedHasTime = false, ref = aprilRef)
        val februaryRef = ZonedDateTime.of(2027, 2, 1, 9, 0, 0, 0, zone)
        assertDateTime("Ci vediamo venerdì 30.", millis(2027, 3, 30, 0, 0, februaryRef), expectedHasTime = false, ref = februaryRef)
    }

    @Test
    fun aPartOfTheDayAttachesToTheWeekday() {
        assertDateTime("Venerdì sera c'è la cena.", millis(2027, 1, 1, 0, 0), expectedHasTime = false, expectedSpan = "Venerdì sera")
        assertDateTime("Domenica mattina dormo.", millis(2027, 1, 3, 0, 0), expectedHasTime = false)
    }

    @Test
    fun weekdayPlusDayOfMonthTakesTheNumber() {
        assertDateTime("Il corso inizia lunedì 12.", millis(2027, 1, 12, 0, 0), expectedHasTime = false, expectedSpan = "lunedì 12")
        assertDateTime("Torniamo domenica ventidue.", millis(2027, 1, 22, 0, 0), expectedHasTime = false)
    }

    @Test
    fun weekdayDomAndDayMonthStaggeredKeepOneMergedEntity() {
        // "lunedì 12" and "12 gennaio" are overlapping day matches over the
        // same day number; the arbiter keeps one, the weekday+dom form
        // absorbs its month, and the following time pairs with THAT day
        // instead of being swallowed by a leftover (the review case).
        assertDateTime(
            "Riunione lunedì 12 gennaio alle nove.",
            millis(2027, 1, 12, 9, 0),
            expectedSpan = "lunedì 12 gennaio alle nove",
        )
    }

    // ------------------------------------------------------------ durations

    @Test
    fun traFraDurationsInDaysAndWeeks() {
        assertDateTime("Tra due settimane partiamo.", millis(2027, 1, 13, 0, 0), expectedHasTime = false, expectedSpan = "Tra due settimane")
        assertDateTime("Fra tre giorni ci siamo.", millis(2027, 1, 2, 0, 0), expectedHasTime = false)
        assertDateTime("Tra una settimana ci vediamo.", millis(2027, 1, 6, 0, 0), expectedHasTime = false)
        assertDateTime("Tra 5 giorni torno.", millis(2027, 1, 4, 0, 0), expectedHasTime = false)
        assertDateTime("Tra un giorno chiamo.", millis(2026, 12, 31, 0, 0), expectedHasTime = false)
    }

    @Test
    fun laSettimanaProssimaIsASevenDayInterval() {
        assertDateTime(
            "Ci sentiamo la settimana prossima.",
            millis(2027, 1, 4, 0, 0),
            expectedEnd = millis(2027, 1, 11, 0, 0),
            expectedHasTime = false,
        )
        assertDateTime(
            "La prossima settimana ci siamo.",
            millis(2027, 1, 4, 0, 0),
            expectedEnd = millis(2027, 1, 11, 0, 0),
            expectedHasTime = false,
        )
    }

    // ----------------------------------------------------------- day + month

    @Test
    fun dayMonthFormsInDigitsAndWords() {
        assertDateTime("L'appuntamento è al 14 gennaio.", millis(2027, 1, 14, 0, 0), expectedHasTime = false, expectedSpan = "14 gennaio")
        assertDateTime("Il volo è il 3 febbraio.", millis(2027, 2, 3, 0, 0), expectedHasTime = false)
        assertDateTime("Ci vediamo il trenta gennaio.", millis(2027, 1, 30, 0, 0), expectedHasTime = false)
        assertDateTime("Il colloquio è l'8 marzo.", millis(2027, 3, 8, 0, 0), expectedHasTime = false)
    }

    @Test
    fun aPassedDayMonthRollsToNextYear() {
        val januaryRef = ZonedDateTime.of(2027, 1, 5, 9, 0, 0, 0, zone)
        assertDateTime("Il convegno è il 31 dicembre.", millis(2027, 12, 31, 0, 0, januaryRef), expectedHasTime = false, ref = januaryRef)
        assertDateTime("La festa è il 2 gennaio.", millis(2028, 1, 2, 0, 0, januaryRef), expectedHasTime = false, ref = januaryRef)
    }

    @Test
    fun impossibleDatesFallSilently() {
        assertNoEntities("Ci vediamo il 31 giugno.") // no June ever has 31 days
        assertNoEntities("Il trentadue di questo mese.") // trentadue is a number word but not a day
        val februaryRef = ZonedDateTime.of(2027, 2, 10, 9, 0, 0, 0, zone)
        assertNoEntities("Il trentuno di questo mese.", ref = februaryRef)
    }

    @Test
    fun februaryTwentyNinthLandsOnTheLeapYear() {
        val januaryRef = ZonedDateTime.of(2027, 1, 5, 9, 0, 0, 0, zone)
        assertDateTime("Ci vediamo il 29 febbraio.", millis(2028, 2, 29, 0, 0, januaryRef), expectedHasTime = false, ref = januaryRef)
    }

    @Test
    fun questoMeseAnchorsTheCurrentMonthIncludingTodayAndThePast() {
        assertDateTime("La scadenza è il trenta di questo mese.", millis(2026, 12, 30, 0, 0), expectedHasTime = false, expectedSpan = "trenta di questo mese")
        assertDateTime("La riunione è il 15 di questo mese.", millis(2026, 12, 15, 0, 0), expectedHasTime = false)
    }

    // --------------------------------------------------------- clock digits

    @Test
    fun clockTimesInDigitsWithColonAndDot() {
        assertDateTime("La cena è alle 20:30.", millis(2026, 12, 30, 20, 30))
        assertDateTime("L'appuntamento è alle 9.15.", millis(2026, 12, 30, 9, 15), expectedSpan = "alle 9.15")
        assertDateTime("Chiude alle 19:30.", millis(2026, 12, 30, 19, 30))
        assertDateTime("Il treno è alle 6:40.", millis(2026, 12, 30, 6, 40))
        assertDateTime("Arrivo alle 17.", millis(2026, 12, 30, 17, 0), expectedSpan = "alle 17")
        assertDateTime("Arrivo alle 9.", millis(2026, 12, 30, 9, 0))
    }

    @Test
    fun aBareClockWithoutPrepositionStillResolvesButOnlyWithAColon() {
        assertDateTime("Il treno arriva 20:30 preciso.", millis(2026, 12, 30, 20, 30), expectedSpan = "20:30")
    }

    @Test
    fun aDottedDecimalIsAPriceNotATime() {
        // The dotted clock form travels behind a preposition; a bare 12.50
        // is a price far more often than a time (code review finding).
        assertNoEntities("Il totale è 12.50 euro.")
        assertNoEntities("Ho speso 4.20 al bar.")
        assertNoEntities("La versione 14.10 è stabile.")
    }

    @Test
    fun invalidClockDigitsFallSilently() {
        assertNoEntities("Codice alle 25.")
        assertNoEntities("Alle 19:75 ci vediamo.")
        assertNoEntities("Alle 241 non ha senso.")
    }

    // ---------------------------------------------------------- clock words

    @Test
    fun bareHourWordsOneToEightAreAfternoon() {
        assertDateTime("Ci vediamo alle cinque.", millis(2026, 12, 30, 17, 0), expectedSpan = "alle cinque")
        assertDateTime("Ci troviamo verso le sette.", millis(2026, 12, 30, 19, 0), expectedSpan = "verso le sette")
        assertDateTime("Prima delle otto devo uscire.", millis(2026, 12, 30, 20, 0), expectedSpan = "Prima delle otto")
        assertDateTime("Intorno alle sette arrivo.", millis(2026, 12, 30, 19, 0))
        // The postposed marker rides on the time and refines the hour:
        // mattina keeps the written hour, sera adds twelve, so the marker
        // and the bare rule agree here but would disagree for mattina.
        assertDateTime("Alle nove di sera usciamo.", millis(2026, 12, 30, 21, 0), expectedSpan = "Alle nove di sera")
    }

    @Test
    fun bareHourWordsNineToTwelveStayMorning() {
        // The tranche-6b split: the approved mockup reads alle nove e mezza
        // as 09:30, so the high single digits stay where they are written.
        assertDateTime("Dalle nove sono libero.", millis(2026, 12, 30, 9, 0))
        assertDateTime("Alle nove e mezza.", millis(2026, 12, 30, 9, 30))
        assertDateTime("Alle dieci passo io.", millis(2026, 12, 30, 10, 0))
        assertDateTime("Alle undici ci vediamo.", millis(2026, 12, 30, 11, 0))
    }

    @Test
    fun aPostposedDiMattinaKeepsTheMorningHour() {
        // The bare rule would put alle nove at 21:00; the spoken morning
        // marker must win or the mention lands twelve hours off (code
        // review finding: this is the common dictated-morning form).
        assertDateTime("Ci vediamo domani alle nove di mattina.", millis(2026, 12, 31, 9, 0), expectedSpan = "domani alle nove di mattina")
        assertDateTime("Ci vediamo alle otto del mattino.", millis(2026, 12, 30, 8, 0))
    }

    @Test
    fun hourWordsWithMinutes() {
        assertDateTime("Alle nove e un quarto.", millis(2026, 12, 30, 9, 15))
        assertDateTime("Alle sedici e trenta.", millis(2026, 12, 30, 16, 30))
        assertDateTime("All'una e mezza.", millis(2026, 12, 30, 13, 30), expectedSpan = "All'una e mezza")
        assertDateTime("Alle dieci e venticinque.", millis(2026, 12, 30, 10, 25))
        assertDateTime("Alle tre e dieci.", millis(2026, 12, 30, 15, 10))
    }

    @Test
    fun mezzogiornoAndMezzanotte() {
        assertDateTime("Ci vediamo a mezzogiorno.", millis(2026, 12, 30, 12, 0), expectedSpan = "a mezzogiorno")
        // Mezzanotte is the midnight that ENDS the resolved day: referenced
        // at 10:00, tonight's midnight is tomorrow's 00:00.
        assertDateTime("A mezzanotte tutto cambia.", millis(2026, 12, 31, 0, 0), expectedSpan = "A mezzanotte")
        assertDateTime("Mezzogiorno e mezza va bene.", millis(2026, 12, 30, 12, 30))
        assertDateTime("Mezzanotte e un quarto.", millis(2026, 12, 31, 0, 15))
        assertDateTime("Verso mezzogiorno arrivo.", millis(2026, 12, 30, 12, 0), expectedSpan = "Verso mezzogiorno")
    }

    @Test
    fun aSpokenVentiquattroIsTheEndingMidnight() {
        assertDateTime("Ci sentiamo domani alle ventiquattro.", millis(2027, 1, 1, 0, 0), expectedSpan = "domani alle ventiquattro")
    }

    // ------------------------------------------------------------ intervals

    @Test
    fun traFraIntervalsTakeTheClosestAscendingPair() {
        assertDateTime(
            "Il pacco arriva tra le dieci e mezzogiorno.",
            millis(2026, 12, 30, 10, 0),
            expectedEnd = millis(2026, 12, 30, 12, 0),
            expectedSpan = "tra le dieci e mezzogiorno",
        )
        assertDateTime(
            "Sono libero tra le 10 e le 12.",
            millis(2026, 12, 30, 10, 0),
            expectedEnd = millis(2026, 12, 30, 12, 0),
        )
        assertDateTime(
            "Tra le otto e le nove passo io.",
            millis(2026, 12, 30, 8, 0),
            expectedEnd = millis(2026, 12, 30, 9, 0),
        )
        assertDateTime(
            "Tra le 20 e le 22 cena.",
            millis(2026, 12, 30, 20, 0),
            expectedEnd = millis(2026, 12, 30, 22, 0),
        )
    }

    @Test
    fun wordIntervalsNineToTwelveAnchorTheMorningPair() {
        // The maintainer's tranche-6b interval examples: nove and undici are
        // morning endpoints now, so the pair is 09:00-11:00, and the mixed
        // pair above follows its fixed morning endpoint (the tranche-6b
        // note records the anchor, not a tie, as the decider).
        assertDateTime(
            "Ci vediamo tra le nove e le undici.",
            millis(2026, 12, 30, 9, 0),
            expectedEnd = millis(2026, 12, 30, 11, 0),
        )
    }

    @Test
    fun intervalTiesPreferTheAfternoonPair() {
        // Consistent with the bare hour rule (l'una alone would be 13:00),
        // the lunch window resolves to 13:00-14:00, not to the small hours
        // (code review finding).
        assertDateTime(
            "Pranziamo tra l'una e le due.",
            millis(2026, 12, 30, 13, 0),
            expectedEnd = millis(2026, 12, 30, 14, 0),
        )
    }

    @Test
    fun aWordHourStartBeforeMidnightIsEvening() {
        // Tranche 6c: the mezzanotte endpoint is a part indication, and the
        // morning anchor of the bare rule yields to it. A word-hour start in
        // 9..11 gains its evening half, so dieci is 22:00 again (the
        // tranche-6b long 10:00-24:00 was the regressions av-fable flagged).
        assertDateTime(
            "Lavoro tra le dieci e la mezzanotte.",
            millis(2026, 12, 30, 22, 0),
            expectedEnd = millis(2026, 12, 31, 0, 0),
        )
        assertDateTime(
            "Guardo il film tra le nove e la mezzanotte.",
            millis(2026, 12, 30, 21, 0),
            expectedEnd = millis(2026, 12, 31, 0, 0),
        )
        assertDateTime(
            "Il turno finisce tra le undici e la mezzanotte.",
            millis(2026, 12, 30, 23, 0),
            expectedEnd = millis(2026, 12, 31, 0, 0),
        )
    }

    @Test
    fun quantityRangesAreNotTimeInterval() {
        // Both endpoints bare, no article, no clock shape: the interval
        // grammar cannot see these (code review finding, probe-confirmed
        // false positives before the shape rule).
        assertNoEntities("La differenza tra due e tre milioni di euro è enorme.")
        assertNoEntities("Il divario tra 5 e 10 anni è enorme.")
        assertNoEntities("Tra dieci e venti gradi è sopportabile.")
    }

    @Test
    fun anIntervalFollowedByADurationNounIsNotATime() {
        assertNoEntities("Il viaggio dura tra le dieci e le undici ore.")
        assertNoEntities("Tra le due e le tre settimane si vede la differenza.")
    }

    // ------------------------------------------------------------ combinations

    @Test
    fun dayPlusTimeInOneEntity() {
        assertDateTime("Ci vediamo domani alle cinque.", millis(2026, 12, 31, 17, 0), expectedSpan = "domani alle cinque")
        assertDateTime("Venerdì sera alle 20:30 da Gino.", millis(2027, 1, 1, 20, 30), expectedSpan = "Venerdì sera alle 20:30")
        assertDateTime("Giovedì prossimo alle sedici e trenta.", millis(2026, 12, 31, 16, 30))
        assertDateTime("Lunedì 12 alle 17 inizia il corso.", millis(2027, 1, 12, 17, 0))
        assertDateTime("Stasera alle nove c'è la partita.", millis(2026, 12, 30, 21, 0))
        assertDateTime("Richiamami domattina prima delle otto.", millis(2026, 12, 31, 8, 0))
        assertDateTime("Mercoledì pomeriggio verso le tre.", millis(2027, 1, 6, 15, 0))
        assertDateTime("Il 3 febbraio alle 6:40 parto.", millis(2027, 2, 3, 6, 40))
        assertDateTime("Domani a mezzogiorno.", millis(2026, 12, 31, 12, 0))
        // mezzanotte ends the resolved day: tomorrow's midnight is Jan 1
        assertDateTime("Domani a mezzanotte.", millis(2027, 1, 1, 0, 0))
        assertDateTime(
            "Dopodomani tra le dieci e mezzogiorno.",
            millis(2027, 1, 1, 10, 0),
            expectedEnd = millis(2027, 1, 1, 12, 0),
        )
    }

    @Test
    fun aDayBetweenTwoMentionsDoesNotStealTheFarTime() {
        val entities = extract("Domani alle nove e giovedì alle sedici ci siamo.")
        assertEquals(2, entities.size)
        assertEquals(millis(2026, 12, 31, 9, 0), entities[0].dateTime!!.startMs)
        assertEquals(millis(2026, 12, 31, 16, 0), entities[1].dateTime!!.startMs)
    }

    @Test
    fun aWeekdayFollowedByAClockWithoutAlleStillMerges() {
        assertDateTime("Venerdì 20:30 da me.", millis(2027, 1, 1, 20, 30), expectedSpan = "Venerdì 20:30")
    }

    @Test
    fun aDayPartAfterTheTimeMergesIntoOneEntity() {
        // Tranche 6c: a day indication AFTER the hour counts like the one
        // before it (alle nove stasera is 21:00 again, the regression
        // av-fable flagged), and the merge is ONE entity the other way.
        assertDateTime("Alle nove stasera c'è la partita.", millis(2026, 12, 30, 21, 0), expectedSpan = "Alle nove stasera")
        assertDateTime("Alle otto stamattina ho già chiamato.", millis(2026, 12, 30, 8, 0), expectedSpan = "Alle otto stamattina")
        assertDateTime("Alle dieci domani sera ci vediamo.", millis(2026, 12, 31, 22, 0), expectedSpan = "Alle dieci domani sera")
        assertDateTime("Alle nove di domani mattina parte il treno.", millis(2026, 12, 31, 9, 0), expectedSpan = "Alle nove di domani mattina")
    }

    @Test
    fun textBetweenTheTimeAndTheLaterDayPreventsTheMerge() {
        // Only spaces, commas and a bare di may sit in the gap; other words
        // keep the two mentions apart (tranche 6c brief). The day stays its
        // own all-day row, the time stays standalone at its own reading
        // (the extractor emits days before standalone times).
        val entities = extract("Alle nove, se riesci, domani sera chiamami.")
        assertEquals(2, entities.size)
        val dayDate = Instant.ofEpochMilli(entities[0].dateTime!!.startMs).atZone(zone).toLocalDate()
        assertEquals(java.time.LocalDate.of(2026, 12, 31), dayDate)
        assertNull(entities[0].dateTime!!.endMs)
        assertEquals(millis(2026, 12, 30, 9, 0), entities[1].dateTime!!.startMs)
    }

    // -------------------------------------------------------- false positives

    @Test
    fun nakedNumbersAndCountsAreNotTimes() {
        assertNoEntities("Ho prenotato per quattro.")
        assertNoEntities("Il costo è di 80 euro al mese.")
        assertNoEntities("Porta i documenti a tre persone.")
        assertNoEntities("Il treno ha 12 carrozze e 300 posti.")
        assertNoEntities("Il numero è 12 34.") // contacts own this guard, datetime stays silent too
    }

    // -------------------------------------------------------------- boundaries

    @Test
    fun midnightEndsTheResolvedDay() {
        assertDateTime("A mezzanotte.", millis(2026, 12, 31, 0, 0), expectedSpan = "A mezzanotte")
    }

    @Test
    fun theDSTSpringGapKeepsTheEarlierOffsetPinnedFromJdk21() {
        val gapEve = ZonedDateTime.of(2027, 3, 27, 10, 0, 0, 0, zone)
        // 02:30 wall time does not exist on 2027-03-28 in Europe/Rome; java.time
        // keeps the pre-transition offset, so the instant is 01:30Z (probed on
        // JDK 21 before writing this pin).
        assertDateTime(
            "Domani alle 2:30.",
            Instant.parse("2027-03-28T01:30:00Z").toEpochMilli(),
            ref = gapEve,
        )
    }

    @Test
    fun theDSTFallOverlapKeepsTheEarlierOffsetPinnedFromJdk21() {
        val overlapEve = ZonedDateTime.of(2027, 10, 30, 10, 0, 0, 0, zone)
        // 02:30 wall time occurs twice on 2027-10-31; java.time picks the
        // earlier offset (+02:00), so the instant is 00:30Z (probed on JDK 21).
        assertDateTime(
            "Domani alle 2:30.",
            Instant.parse("2027-10-31T00:30:00Z").toEpochMilli(),
            ref = overlapEve,
        )
    }

    @Test
    fun accentlessWeekdaysMatch() {
        assertDateTime("Giovedi ci vediamo.", millis(2026, 12, 31, 0, 0), expectedHasTime = false)
    }

    @Test
    fun accentedCapitalsAtTheWordBoundaryMatchLikeTheirLowercaseForms() {
        // The tranche 5b pin: the word boundary is a lookaround over the
        // Unicode classes and the accented capital is spelled into the
        // pattern (no fold flag, which Android's ICU engine rejects), so the
        // all-caps form resolves exactly where the lowercase one does, with
        // the accent sitting at the span edge in every case.
        assertDateTime("Ci vediamo MERCOLEDÌ.", millis(2027, 1, 6, 0, 0), expectedHasTime = false)
        assertDateTime("VENERDÌ sera c'è la cena.", millis(2027, 1, 1, 0, 0), expectedHasTime = false, expectedSpan = "VENERDÌ sera")
        assertDateTime("LUNEDÌ 12 inizia il corso.", millis(2027, 1, 12, 0, 0), expectedHasTime = false, expectedSpan = "LUNEDÌ 12")
    }

    @Test
    fun thePinnedWhitespaceSetAdmitsTheTypographySpacesAndNothingBeyond() {
        // The whitespace class is pinned, not inherited from \s: the two
        // typography spaces an ASR transcript can carry (U+00A0, U+202F)
        // extend a match on both engines, while the rest of ICU's \p{Z}
        // (the em space here) does not, a deliberate narrowing pinned by
        // this refusal (tranche 5b).
        assertDateTime("Alle\u00A0nove e mezza.", millis(2026, 12, 30, 9, 30))
        assertDateTime("Tra\u202Ftre\u202Fgiorni torno.", millis(2027, 1, 2, 0, 0), expectedHasTime = false)
        assertNoEntities("Tra\u2003due\u2003settimane partiamo.")
    }

    @Test
    fun anUnresolvableFormStaysSilentRatherThanGuessing() {
        assertNoEntities("Fra un mese ci siamo.") // month durations are out of scope
        assertNoEntities("Il giovedì vado in palestra.") // the recurring sense is out of scope
    }

    @Test
    fun aStandalonePastTimeStaysAsResolvedWithoutRolling() {
        // Reference is 10:00; 09:00 of the same day is past. The pin is the
        // no-rolling decision: the mention stays where it resolved.
        assertDateTime("La riunione era alle 9:00.", millis(2026, 12, 30, 9, 0))
        assertNull(extract("La riunione era alle 9:00.").single().dateTime?.endMs)
    }
}
