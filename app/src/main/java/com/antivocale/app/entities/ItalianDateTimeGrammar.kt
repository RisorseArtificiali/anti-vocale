package com.antivocale.app.entities

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters

/**
 * TASK-1125 slice 1: the hand-written Italian date and time grammar (the
 * maintainer decision of 2026-12-30: a parser for dates and times, a model
 * only for addresses). It resolves every mention against the reference
 * instant and zone carried by [ExtractionContext], never a system clock
 * (AC3), and it reads the surface forms the AC1 spikes proved the platform
 * classifier cannot see: relative day words, weekdays with and without
 * prossimo, tra/fra durations, day-month dates with the day in digits or
 * words, clock times with the colon AND the dot (Parakeet writes 9.15),
 * times in words with minutes, mezzogiorno and mezzanotte, the modifiers
 * verso and prima delle, and day plus time combined in ONE entity.
 *
 * THE AMBIGUITY TABLE (one place, every row pinned by a test in
 * ItalianDateTimeGrammarTest):
 * - a bare hour in WORDS with no part-of-day marker: hours 1..8 read
 *   afternoon (+12: alle cinque = 17:00, verso le sette = 19:00), hours
 *   9..12 stay as written (alle nove e mezza = 09:30). The split is the
 *   maintainer's tranche-6b decision on the approved mockup: the high
 *   single digits are working-morning times in practice, and a dictated
 *   morning time almost always carries its marker anyway (domattina, di
 *   mattina), while the small hours are the social ones.
 * - a bare hour in DIGITS is read as written on the 24h clock (9.15 =
 *   09:15, alle 17 = 17:00): dictated digits are read off a written time.
 *   The asymmetry is deliberate; the two surface forms carry different
 *   evidence.
 * - a part-of-day marker resolves the 12h hour: mattina keeps it as
 *   written, pomeriggio, sera and notte add 12 to 1..11 (small-hour night
 *   combinations like stanotte alle tre are a documented misresolution).
 * - mezzogiorno is 12:00; mezzanotte and a spoken ventiquattro are the
 *   midnight that ENDS the resolved day (domani a mezzanotte = the night
 *   that ends tomorrow), the natural Italian reading for future-day
 *   mentions, so they can land on the following calendar day.
 * - weekdays are strictly future: domenica said on a Sunday is the NEXT
 *   Sunday. Everything else stays where it resolved, past included (no
 *   future rolling): the message said it, and suppressing or rolling a past
 *   mention is a later UI decision, not the parser's.
 * - weekday plus day-of-month (lunedi 12, domenica ventidue) resolves to
 *   the next matching day-of-month; the weekday word never overrides the
 *   number (the number is the rarer signal and spontaneous Italian often
 *   mislabels the weekday).
 * - a tra/fra interval is a TIME interval only when its endpoints carry the
 *   article or are clock-like, which structurally excludes quantity ranges
 *   (tra due e tre milioni); it resolves to the closest ascending pair.
 *   Word endpoints offer both halves only in 1..8 (the bare-hour rule), so
 *   9..12 anchor their pair to the morning (tra le nove e le undici =
 *   09:00-11:00) and a mixed pair follows its fixed endpoint (tra le otto
 *   e le nove = 08:00-09:00); ties between two dual endpoints still prefer
 *   the afternoon pair. The morning anchor yields to a mezzanotte partner:
 *   a word-hour start in 9..11 gains its evening half (tra le dieci e la
 *   mezzanotte = 22:00-24:00, tranche 6c).
 * - a day indication may sit BEFORE or AFTER its time (stasera alle nove,
 *   alle nove stasera, alle nove di domani mattina): both directions merge
 *   into ONE entity with the day and the part applied; the after-direction
 *   merges only when nothing but spaces, commas or a bare "di" sits in the
 *   gap (tranche 6c).
 * - a part-of-day marker may ride on the time itself (alle nove di
 *   mattina), refining the hour exactly like a marker on the day would.
 * - DST goes through java.time ZonedDateTime; its default offset choice on
 *   the spring gap and the fall overlap is pinned by tests as documented
 *   behavior.
 * Naked numbers are never times (the spike's false-positive class): a bare
 * clock keeps the colon, the dotted form travels behind a preposition
 * (a bare 12.50 is a price far more often than a time), and no time
 * preposition is a bare "a" because "a tre persone" would eat people as
 * hours. Covered and NOT covered forms are listed on the task notes.
 */
object ItalianDateTimeGrammar : TranscriptGrammar {

    private enum class DayPart { NONE, MORNING, AFTERNOON, EVENING, NIGHT }

    private sealed interface DayAnchor {
        data class Fixed(val date: LocalDate, val part: DayPart) : DayAnchor
        data class WeekSpan(val monday: LocalDate) : DayAnchor
    }

    private sealed interface TimeAnchor {
        data class Point(
            val rawHour: Int,
            val minute: Int,
            val fromWords: Boolean,
            val part: DayPart = DayPart.NONE,
        ) : TimeAnchor

        data class Span(val startMinutes: Int, val endMinutes: Int) : TimeAnchor
    }

    private data class DayMatch(val start: Int, val end: Int, val anchor: DayAnchor)
    private data class TimeMatch(val start: Int, val end: Int, val anchor: TimeAnchor)

    // Regex fragments. Raw strings, no escaping; the ONE inline flag is (?i)
    // (see the comment on I). WEEKDAYS, MONTHS and PARTS are the ONE source
    // per family: the regex alternation is derived from the same map the
    // decoder reads, so a spelling accepted for matching can never drift
    // from the spelling the decoder knows (both accented and accentless
    // forms are keys). Every cross-engine construct (boundary lookarounds,
    // whitespace, digits, accent case pairs) comes from CrossEngineRegex.
    private const val WSTART = CrossEngineRegex.WORD_START
    private const val WEND = CrossEngineRegex.WORD_END
    private const val WS = CrossEngineRegex.WS
    private const val WS_CHARS = CrossEngineRegex.WS_CHARS
    private const val D = CrossEngineRegex.DECIMAL_DIGIT

    // The ci pass is applied HERE, not inside regexAlternation(): the word
    // table's own test pins the raw alternation shape, and the grammar is
    // the only regex consumer of it.
    private val NUMWORD = CrossEngineRegex.ciAlternation(ItalianNumberWords.regexAlternation().split('|'))
    private val WEEKDAYS: Map<String, DayOfWeek> = mapOf(
        "lunedì" to DayOfWeek.MONDAY, "lunedi" to DayOfWeek.MONDAY,
        "martedì" to DayOfWeek.TUESDAY, "martedi" to DayOfWeek.TUESDAY,
        "mercoledì" to DayOfWeek.WEDNESDAY, "mercoledi" to DayOfWeek.WEDNESDAY,
        "giovedì" to DayOfWeek.THURSDAY, "giovedi" to DayOfWeek.THURSDAY,
        "venerdì" to DayOfWeek.FRIDAY, "venerdi" to DayOfWeek.FRIDAY,
        "sabato" to DayOfWeek.SATURDAY,
        "domenica" to DayOfWeek.SUNDAY,
    )
    private val MONTHS: Map<String, Int> = mapOf(
        "gennaio" to 1, "febbraio" to 2, "marzo" to 3, "aprile" to 4, "maggio" to 5, "giugno" to 6,
        "luglio" to 7, "agosto" to 8, "settembre" to 9, "ottobre" to 10, "novembre" to 11, "dicembre" to 12,
    )
    private val PARTS: Map<String, DayPart> = mapOf(
        "mattina" to DayPart.MORNING, "mattino" to DayPart.MORNING,
        "pomeriggio" to DayPart.AFTERNOON, "sera" to DayPart.EVENING, "notte" to DayPart.NIGHT,
    )
    private val WEEKDAY = "(?:${alternation(WEEKDAYS.keys)})"
    private val MONTH = "(?:${alternation(MONTHS.keys)})"
    private val PART = "(?:${alternation(PARTS.keys)})"
    private const val PROSSIMO = """(?:prossimo|prossima)"""

    /**
     * The tranche-6b bare word-hour split (the KDoc table's row): a word
     * hour from this bound stays morning, below it it reads afternoon.
     * resolveHour and endpointCandidates read this ONE bound so a point
     * and an interval can never disagree about the same hour.
     */
    private const val WORD_HOUR_MORNING_FROM = 9

    private fun alternation(words: Set<String>): String = CrossEngineRegex.ciAlternation(words)

    // Time prepositions, longest first. No bare "a" by design (see the KDoc).
    private const val PREP =
        """(?:prima$WS+delle|prima$WS+dell'|intorno$WS+alle|intorno$WS+a|fino$WS+alle|fino$WS+all'|verso$WS+le|verso$WS+l'|dopo$WS+le|dopo$WS+l'|intorno|dalle|dall'|all'|alle|verso)"""

    private val MINUTES = """(?:mezza|un$WS+quarto|$NUMWORD)"""
    private const val MEZZO = """(?:mezzogiorno|mezzanotte)"""
    private val ENDPOINT = """(?:$D{1,2}[:.]$D{2}|$D{1,2}|$MEZZO|$NUMWORD)"""

    // The ONE inline flag is (?i). Android's regex engine is ICU-backed and
    // THROWS on the U inline flag (UNICODE_CHARACTER_CLASS): the slice-1
    // prefix that also carried it never initialized on the device at all
    // (tranche 5b, found on the phone). Its lowercase u is accepted there
    // only as a no-op, because ICU's (?i) already folds Unicode; on the JVM
    // a bare (?i) folds ASCII only. The cross-engine behavior is therefore
    // spelled INTO the pattern text, all of it from CrossEngineRegex: the
    // word-boundary lookarounds, the pinned whitespace and digit classes,
    // and the lowercase/uppercase pairs on every accented literal.
    private const val I = "(?i)"

    private val WEEK_NEXT = Regex("""$I$WSTART(?:la$WS+)?(?:settimana$WS+prossima|prossima$WS+settimana)$WEND""")
    private val RELATIVE = Regex(
        """$I$WSTART(dopodomani|stamattina|stasera|stanotte|domattina|domani|oggi|ieri)(?:$WS+($PART))?$WEND""",
    )
    // The bare weekday never matches behind the article "il", which in
    // Italian marks the RECURRING sense (il giovedì, every Thursday, out of
    // scope); with prossimo or a day number present the article is harmless.
    private val WEEKDAY_ONLY = Regex("""$I(?<!il$WS)$WSTART($WEEKDAY)(?:$WS+($PART))?$WEND""")
    private val WEEKDAY_PROSS = Regex("""$I$WSTART($WEEKDAY)$WS+$PROSSIMO(?:$WS+($PART))?$WEND""")
    // The lookahead keeps a digit endpoint from being carved out of a longer
    // digit run ("lunedì 1230" must not become day 12); a clock-shaped
    // endpoint such as venerdì 20:30 is accepted here and discarded by
    // dayOfMonthOf, which leaves the bare weekday free to pair with the
    // clock. Only a separator AND a digit after the endpoint disqualify, so
    // a sentence-final "lunedì 12." keeps its day-of-month.
    private val WEEKDAY_DOM = Regex("""$I$WSTART($WEEKDAY)(?:$WS+$PROSSIMO)?(?:$WS+($PART))?$WS+($ENDPOINT)(?![${D}:.]$D)(?:$WS+($MONTH))?$WEND""")
    private val DAY_MONTH = Regex("""$I$WSTART($D{1,2}|$NUMWORD)$WS+($MONTH)$WEND""")
    private val THIS_MONTH = Regex("""$I$WSTART($D{1,2}|$NUMWORD)$WS+di$WS+questo$WS+mese$WEND""")
    private val DURATION = Regex("""$I$WSTART(?:tra|fra)$WS+(?:un|$NUMWORD|$D{1,2})$WS+(?:giorni|giorno|settimane|settimana)$WEND""")
    // A tra/fra interval is a TIME interval only when its endpoints carry
    // the article (tra le dieci e mezzogiorno) or are themselves clock-like
    // (hh:mm, mezzogiorno, mezzanotte): quantity ranges (tra due e tre
    // milioni, tra 5 e 10 anni, tra dieci e venti gradi) never carry the
    // article, so the shape itself separates the two (code review finding).
    private const val SPAN_ENDPOINT = """(?:$D{1,2}[:.]$D{2}|$MEZZO)"""
    private val TIME_SPAN = Regex(
        """$I$WSTART(?:tra|fra)$WS+(?:(?:le$WS+|l')($D{1,2}|$NUMWORD)|(?:(?:la$WS+)?($SPAN_ENDPOINT)))$WS+e$WS+(?:(?:le$WS+|l')($D{1,2}|$NUMWORD)|(?:(?:la$WS+)?($SPAN_ENDPOINT)))(?!$WS*(?:ore|minuti|giorni?|settiman[ae]|mesi|persone|euro)$WEND)""",
    )

    /** The midnight that ENDS the day in minutes-of-day (mezzanotte, a spoken 24). */
    private const val MIDNIGHT_MINUTES = 1440

    /** An interval endpoint's minute candidates, plus whether the token was a WORD hour anchored to the morning (the bare-hour rule's 9..12 arm). */
    private data class Endpoint(val minutes: List<Int>, val wordMorningOnly: Boolean)
    // A part marker may follow the time itself (alle nove di mattina); it
    // refines the hour exactly like a marker on the day would (code review
    // finding: without it, alle nove di mattina lands on 21:00).
    private const val POSTPART =
        """(?:di$WS+(?:mattina|pomeriggio|sera|notte)|del$WS+(?:mattino|pomeriggio)|della$WS+sera)"""
    private val PREP_WORD_HOUR = Regex("""$I$WSTART($PREP)$WS*(?:l')?($NUMWORD)$WEND(?:$WS+e$WS+($MINUTES))?(?:$WS+($POSTPART))?""")
    private val PREP_MEZZO = Regex("""$I$WSTART($PREP)$WS*(?:l')?($MEZZO)(?:$WS+e$WS+($MINUTES))?""")
    // The bare mezzogiorno/mezzanotte forms optionally consume the single
    // preposition "a" (domani a mezzogiorno must merge into one entity);
    // the full preposition set stays on PREP_MEZZO, and "a" alone never
    // introduces numbers, so this cannot eat a false positive.
    private val BARE_MEZZO = Regex("""$I$WSTART(?:a$WS+)?($MEZZO)(?:$WS+e$WS+($MINUTES))?$WEND""")
    private val PREP_DIGIT_HOUR = Regex("""$I$WSTART($PREP)$WS*(?:l')?($D{1,2})(?:[:.]($D{2}))?$WEND""")
    // Bare clocks keep the colon only: the dotted form travels behind a
    // preposition (PREP_DIGIT_HOUR), because a bare 12.50 is a price far
    // more often than a time (code review finding).
    private val BARE_CLOCK = Regex("""$I$WSTART($D{1,2}):($D{2})$WEND""")

    private val GAP_ONLY = Regex("""[${WS_CHARS},]*""")
    // The gap a day indication AFTER its time may span (alle nove stasera):
    // separators, commas and a bare "di", nothing else (tranche 6c).
    private val AFTER_GAP = Regex("""$I[${WS_CHARS},]*(?:di(?:[${WS_CHARS},]+))?""")
    private val WHITESPACE = Regex("""$WS+""")

    override fun extractEntities(transcript: String, context: ExtractionContext): List<ExtractedEntity> {
        val zoned = Instant.ofEpochMilli(context.referenceTimeMs).atZone(context.zone)
        val refDate = zoned.toLocalDate()
        val days = dedupeByOverlap(dayMatches(transcript, refDate), start = { it.start }, end = { it.end })
        val times = dedupeByOverlap(timeMatches(transcript), start = { it.start }, end = { it.end })
        val entities = ArrayList<ExtractedEntity>()

        val usedDays = HashSet<DayMatch>()
        val usedTimes = HashSet<TimeMatch>()
        // Both lists are start-sorted and internally disjoint, so the only
        // day a time can pair with is the nearest one ending before it: any
        // earlier day's gap contains that nearer day's words and fails the
        // gap-only test. One cursor over both lists, no per-pair scan.
        var dayCursor = 0
        var nearestDay: DayMatch? = null
        for (time in times) {
            while (dayCursor < days.size && days[dayCursor].end <= time.start) {
                nearestDay = days[dayCursor]
                dayCursor++
            }
            val before = nearestDay?.takeIf { GAP_ONLY.matches(transcript.substring(it.end, time.start)) }
            var pairedDay = before
            var pairStart = before?.start ?: 0
            var pairEnd = before?.let { time.end } ?: 0
            if (before == null) {
                // A day indication may also FOLLOW its time (alle nove
                // stasera, tranche 6c): the nearest later day only, and only
                // over the separator gap, so other text in between keeps the
                // two mentions apart. Consuming it advances the cursor so a
                // later time pairs with the consumed day as its before-day,
                // exactly like a day the time itself had passed.
                var i = dayCursor
                while (i < days.size && days[i].start < time.end) i++
                val later = days.getOrNull(i)
                if (later != null && AFTER_GAP.matches(transcript.substring(time.end, later.start))) {
                    pairedDay = later
                    pairStart = time.start
                    pairEnd = later.end
                    dayCursor = i + 1
                    nearestDay = later
                }
            }
            val day = pairedDay ?: continue
            val entity = combinedEntity(transcript, day, time, context.zone, pairStart, pairEnd) ?: continue
            entities.add(entity)
            usedDays.add(day)
            usedTimes.add(time)
        }
        for (day in days) {
            if (day !in usedDays) {
                dayEntity(transcript, day, context.zone)?.let(entities::add)
            }
        }
        for (time in times) {
            if (time !in usedTimes) {
                standaloneTimeEntity(transcript, time, refDate, context.zone)?.let(entities::add)
            }
        }
        return entities
    }

    // ---------------------------------------------------------------- days

    private fun dayMatches(transcript: String, ref: LocalDate): List<DayMatch> {
        val out = ArrayList<DayMatch>()
        for (m in WEEK_NEXT.findAll(transcript)) {
            val monday = ref.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(1)
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.WeekSpan(monday))
        }
        for (m in RELATIVE.findAll(transcript)) {
            val base = when (m.groupValues[1].lowercase()) {
                "oggi" -> 0
                "domani" -> 1
                "dopodomani" -> 2
                "ieri" -> -1
                "stamattina" -> 0
                "stasera" -> 0
                "stanotte" -> 0
                "domattina" -> 1
                else -> continue
            }
            val date = ref.plusDays(base.toLong())
            val part = partOf(m.groupValues[2], lexicalPart(m.groupValues[1].lowercase()))
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(date, part))
        }
        for (m in WEEKDAY_DOM.findAll(transcript)) {
            val dom = dayOfMonthOf(m.groupValues[3]) ?: continue
            // "lunedì 12 gennaio" carries its month: the date resolves through
            // the same rule as a bare day-month, and absorbing the month keeps
            // the whole mention ONE day match that a following time can pair
            // with (the staggered-overlap review case).
            val month = m.groupValues[4].takeIf { it.isNotEmpty() }?.let { monthOf(it) }
            val date = if (month != null) {
                resolveDayMonth(ref, dom, month) ?: continue
            } else {
                resolveWeekdayDom(ref, dom) ?: continue
            }
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(date, partOf(m.groupValues[2], DayPart.NONE)))
        }
        for (pattern in listOf(WEEKDAY_PROSS, WEEKDAY_ONLY)) {
            for (m in pattern.findAll(transcript)) {
                val weekday = weekdayOf(m.groupValues[1]) ?: continue
                val date = nextWeekday(ref, weekday)
                out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(date, partOf(m.groupValues[2], DayPart.NONE)))
            }
        }
        for (m in DAY_MONTH.findAll(transcript)) {
            val day = dayOfMonthOf(m.groupValues[1]) ?: continue
            val month = monthOf(m.groupValues[2]) ?: continue
            val date = resolveDayMonth(ref, day, month) ?: continue
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(date, DayPart.NONE))
        }
        for (m in THIS_MONTH.findAll(transcript)) {
            val dom = dayOfMonthOf(m.groupValues[1]) ?: continue
            if (dom > ref.lengthOfMonth()) continue
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(ref.withDayOfMonth(dom), DayPart.NONE))
        }
        for (m in DURATION.findAll(transcript)) {
            val body = m.value.lowercase().split(WHITESPACE)
            // "un" is the elided count article (tra un giorno); the number
            // table deliberately holds only uno/una, so it is mapped here.
            val count = when (val countToken = body[1]) {
                "un" -> 1
                else -> countToken.toIntOrNull() ?: ItalianNumberWords.parse(countToken) ?: continue
            }
            if (count < 1) continue
            val unitToken = body.last()
            val date = when (unitToken) {
                "giorno", "giorni" -> ref.plusDays(count.toLong())
                "settimana", "settimane" -> ref.plusWeeks(count.toLong())
                else -> continue
            }
            out += DayMatch(m.range.first, m.range.last + 1, DayAnchor.Fixed(date, DayPart.NONE))
        }
        return out
    }

    // --------------------------------------------------------------- times

    private fun timeMatches(transcript: String): List<TimeMatch> {
        val out = ArrayList<TimeMatch>()
        for (m in TIME_SPAN.findAll(transcript)) {
            val first = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val second = m.groupValues[3].ifEmpty { m.groupValues[4] }
            var from = endpointCandidates(first) ?: continue
            val to = endpointCandidates(second) ?: continue
            // The mezzanotte endpoint is the part indication the bare-hour
            // rule yields to (tranche 6c): a word-hour start in 9..11 gains
            // its evening half, so tra le dieci e la mezzanotte is
            // 22:00-24:00, not the long morning-to-midnight reading. The
            // closest-ascending tie-break below then picks the evening pair.
            if (to.minutes.contains(MIDNIGHT_MINUTES) && from.wordMorningOnly) {
                from = Endpoint(from.minutes + (from.minutes[0] + 720), false)
            }
            val pair = closestAscendingPair(from.minutes, to.minutes) ?: continue
            out += TimeMatch(m.range.first, m.range.last + 1, TimeAnchor.Span(pair.first, pair.second))
        }
        for (m in PREP_WORD_HOUR.findAll(transcript)) {
            val hour = ItalianNumberWords.parse(m.groupValues[2].lowercase()) ?: continue
            if (hour !in 1..24) continue
            val minute = minutesOf(m.groupValues[3]) ?: continue
            out += TimeMatch(
                m.range.first,
                m.range.last + 1,
                TimeAnchor.Point(hour, minute, fromWords = true, part = postPartOf(m.groupValues[4])),
            )
        }
        for (m in PREP_MEZZO.findAll(transcript)) {
            val hour = if (m.groupValues[2].equals("mezzanotte", ignoreCase = true)) 24 else 12
            val minute = minutesOf(m.groupValues[3]) ?: continue
            out += TimeMatch(m.range.first, m.range.last + 1, TimeAnchor.Point(hour, minute, fromWords = false))
        }
        for (m in BARE_MEZZO.findAll(transcript)) {
            val hour = if (m.groupValues[1].equals("mezzanotte", ignoreCase = true)) 24 else 12
            val minute = minutesOf(m.groupValues[2]) ?: continue
            out += TimeMatch(m.range.first, m.range.last + 1, TimeAnchor.Point(hour, minute, fromWords = false))
        }
        for (m in PREP_DIGIT_HOUR.findAll(transcript)) {
            val hour = m.groupValues[2].toIntOrNull() ?: continue
            if (hour !in 0..23) continue
            val minute = m.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
            if (minute !in 0..59) continue
            out += TimeMatch(m.range.first, m.range.last + 1, TimeAnchor.Point(hour, minute, fromWords = false))
        }
        for (m in BARE_CLOCK.findAll(transcript)) {
            val hour = m.groupValues[1].toIntOrNull() ?: continue
            val minute = m.groupValues[2].toIntOrNull() ?: continue
            if (hour !in 0..23 || minute !in 0..59) continue
            out += TimeMatch(m.range.first, m.range.last + 1, TimeAnchor.Point(hour, minute, fromWords = false))
        }
        return out
    }

    // ---------------------------------------------------------- resolution

    private fun combinedEntity(
        transcript: String,
        day: DayMatch,
        time: TimeMatch,
        zone: ZoneId,
        start: Int,
        end: Int,
    ): ExtractedEntity? {
        val dateTime = when (val anchor = day.anchor) {
            is DayAnchor.Fixed -> resolveOn(anchor.date, time.anchor, anchor.part, zone)
            is DayAnchor.WeekSpan -> resolveOn(anchor.monday, time.anchor, DayPart.NONE, zone)
        }
        return ExtractedEntity.create(
            transcript = transcript,
            start = start,
            end = end,
            type = EntityType.DATE_TIME,
            dateTime = dateTime,
        )
    }

    private fun dayEntity(transcript: String, day: DayMatch, zone: ZoneId): ExtractedEntity? {
        val dateTime = when (day.anchor) {
            is DayAnchor.Fixed -> {
                val start = day.anchor.date.atStartOfDay(zone)
                ResolvedDateTime(start.toInstant().toEpochMilli(), null, hasExplicitTime = false)
            }
            is DayAnchor.WeekSpan -> {
                val monday = day.anchor.monday
                val start = monday.atStartOfDay(zone)
                val end = monday.plusWeeks(1).atStartOfDay(zone)
                ResolvedDateTime(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli(), false)
            }
        }
        return ExtractedEntity.create(
            transcript = transcript,
            start = day.start,
            end = day.end,
            type = EntityType.DATE_TIME,
            dateTime = dateTime,
        )
    }

    private fun standaloneTimeEntity(
        transcript: String,
        time: TimeMatch,
        refDate: LocalDate,
        zone: ZoneId,
    ): ExtractedEntity? {
        val dateTime = resolveOn(refDate, time.anchor, DayPart.NONE, zone)
        return ExtractedEntity.create(
            transcript = transcript,
            start = time.start,
            end = time.end,
            type = EntityType.DATE_TIME,
            dateTime = dateTime,
        )
    }

    /**
     * One resolution of a time anchor onto a date. A point's own part
     * marker wins over the day's; a span ignores parts (its endpoints are
     * pre-resolved) and may run past midnight, minutes measured from the
     * day's start (end 1440 = the midnight that ends the day). A spoken 24
     * (alle ventiquattro, mezzanotte) IS that ending midnight, not the day
     * start (code review finding: domani alle ventiquattro means the
     * midnight that ends tomorrow).
     */
    private fun resolveOn(date: LocalDate, anchor: TimeAnchor, dayPart: DayPart, zone: ZoneId): ResolvedDateTime =
        when (anchor) {
            is TimeAnchor.Point -> {
                if (anchor.rawHour == 24) {
                    val start = date.plusDays(1).atStartOfDay(zone).plusMinutes(anchor.minute.toLong())
                    ResolvedDateTime(start.toInstant().toEpochMilli(), null, hasExplicitTime = true)
                } else {
                    val part = if (anchor.part != DayPart.NONE) anchor.part else dayPart
                    val hour = resolveHour(anchor.rawHour, anchor.fromWords, part)
                    val start = zoned(date, hour, anchor.minute, zone)
                    ResolvedDateTime(start.toInstant().toEpochMilli(), null, hasExplicitTime = true)
                }
            }
            is TimeAnchor.Span -> {
                val dayStart = date.atStartOfDay(zone)
                val start = dayStart.plusMinutes(anchor.startMinutes.toLong())
                val end = dayStart.plusMinutes(anchor.endMinutes.toLong())
                ResolvedDateTime(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli(), true)
            }
        }

    private fun zoned(date: LocalDate, hour: Int, minute: Int, zone: ZoneId): ZonedDateTime =
        ZonedDateTime.of(date, LocalTime.of(hour, minute), zone)

    /** The ambiguity table's hour rule; see the object KDoc. Raw hour 24 never arrives here (resolveOn owns it). */
    private fun resolveHour(rawHour: Int, fromWords: Boolean, part: DayPart): Int = when {
        rawHour in 13..23 -> rawHour
        // load-bearing: without this arm, 12 under a part marker or fromWords
        // would become 24 and LocalTime.of would throw
        rawHour == 12 -> 12
        part == DayPart.MORNING -> rawHour
        part == DayPart.AFTERNOON || part == DayPart.EVENING || part == DayPart.NIGHT -> rawHour + 12
        // the table's tranche-6b split (WORD_HOUR_MORNING_FROM): alle nove
        // e mezza is 09:30 on the approved mockup
        fromWords -> if (rawHour >= WORD_HOUR_MORNING_FROM) rawHour else rawHour + 12
        else -> rawHour
    }

    // -------------------------------------------------------------- helpers

    private fun lexicalPart(word: String): DayPart = when (word) {
        "stamattina" -> DayPart.MORNING
        "stasera" -> DayPart.EVENING
        "stanotte" -> DayPart.NIGHT
        "domattina" -> DayPart.MORNING
        else -> DayPart.NONE
    }

    private fun partOf(raw: String, fallback: DayPart): DayPart = PARTS[raw.lowercase()] ?: fallback

    /** The postposed marker's part: the phrase's last word is the noun the PARTS map knows (di mattina, del pomeriggio, della sera). */
    private fun postPartOf(raw: String): DayPart {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DayPart.NONE
        return PARTS[trimmed.lowercase().split(WHITESPACE).last()] ?: DayPart.NONE
    }

    private fun weekdayOf(raw: String): DayOfWeek? = WEEKDAYS[raw.lowercase()]

    private fun monthOf(raw: String): Int? = MONTHS[raw.lowercase()]

    private fun dayOfMonthOf(raw: String): Int? {
        val token = raw.trim()
        val value = token.toIntOrNull() ?: ItalianNumberWords.parse(token.lowercase()) ?: return null
        return value.takeIf { it in 1..31 }
    }

    private fun minutesOf(raw: String): Int? {
        val token = raw.trim().lowercase()
        if (token.isEmpty()) return 0
        if (token == "mezza") return 30
        if (token == "un quarto") return 15
        val value = ItalianNumberWords.parse(token) ?: return null
        return value.takeIf { it in 0..59 }
    }

    private fun nextWeekday(ref: LocalDate, target: DayOfWeek): LocalDate {
        var date = ref.plusDays(1)
        while (date.dayOfWeek != target) date = date.plusDays(1)
        return date
    }

    private fun resolveDayMonth(ref: LocalDate, day: Int, month: Int): LocalDate? {
        for (yearsAhead in 0..5) {
            val yearMonth = YearMonth.of(ref.year + yearsAhead, month)
            if (day > yearMonth.lengthOfMonth()) continue
            val date = yearMonth.atDay(day)
            if (!date.isBefore(ref)) return date
        }
        return null
    }

    /**
     * Weekday plus day-of-month resolves to the NEXT day-of-month; the
     * weekday word never overrides the number (decided, test-pinned: the
     * number is the rarer signal and spontaneous Italian often mislabels
     * the weekday). The window is 62 days because a short month pushes the
     * next 31st up to 60 days out (referenced on the first of April); the
     * first version of this loop searched 31 days on a wrong recurrence
     * premise and crashed, a bug the code review proved mechanically.
     */
    private fun resolveWeekdayDom(ref: LocalDate, dom: Int): LocalDate? {
        for (offset in 1..62L) {
            val date = ref.plusDays(offset)
            if (date.dayOfMonth == dom) return date
        }
        return null
    }

    /**
     * Minutes-of-day candidates for an interval endpoint: ambiguous 1..12
     * hours offer both halves, 24h values one; mezzanotte and a spoken 24
     * sit at minute 1440, the midnight that ENDS the day (resolveOn walks
     * minutes past 1440 onto the next day). wordMorningOnly marks a WORD
     * hour that the bare rule anchored to the morning: the interval site
     * may still add its evening half when a mezzanotte partner gives the
     * part indication (tranche 6c).
     */
    private fun endpointCandidates(token: String): Endpoint? {
        val clean = token.trim().lowercase()
        if (clean == "mezzogiorno") return Endpoint(listOf(12 * 60), false)
        if (clean == "mezzanotte") return Endpoint(listOf(MIDNIGHT_MINUTES), false)
        if (clean.contains(':') || clean.contains('.')) {
            val parts = clean.split(':', '.')
            val hour = parts[0].toIntOrNull() ?: return null
            val minute = parts.getOrNull(1)?.toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null
            return Endpoint(listOf(hour * 60 + minute), false)
        }
        val asDigit = clean.toIntOrNull()
        val value = asDigit ?: ItalianNumberWords.parse(clean) ?: return null
        val minutes = when (value) {
            // digits are read as written on the 24h clock (the ambiguity
            // table's digit rule); word hours carry one morning candidate
            // from WORD_HOUR_MORNING_FROM up and both halves below it
            in 1..12 -> if (asDigit != null || value >= WORD_HOUR_MORNING_FROM) listOf(value * 60) else listOf(value * 60, (value + 12) * 60)
            in 13..23 -> listOf(value * 60)
            24 -> listOf(MIDNIGHT_MINUTES)
            else -> return null
        }
        return Endpoint(minutes, asDigit == null && value >= WORD_HOUR_MORNING_FROM && value < 12)
    }

    /**
     * The closest ascending pair across two endpoints. Ties between two
     * dual endpoints prefer the AFTERNOON pair, consistent with the bare
     * word-hour rule (tra l'una e le due = 13:00 to 14:00, the same reading
     * "all'una" would get); a 9..12 word endpoint carries one morning
     * candidate and anchors its pair (tranche 6b). A chosen endpoint below
     * the start wraps onto the next day, so an interval that crosses
     * midnight keeps start before end.
     */
    private fun closestAscendingPair(from: List<Int>, to: List<Int>): Pair<Int, Int>? {
        var best: Pair<Int, Int>? = null
        for (a in from) {
            for (b in to) {
                val forward = (b - a + 1440) % 1440
                if (forward <= 0) continue
                val wrappedB = if (b < a) b + 1440 else b
                val candidate = a to wrappedB
                val current = best
                if (current == null) {
                    best = candidate
                } else {
                    val currentForward = current.second - current.first
                    if (forward < currentForward || (forward == currentForward && a > current.first)) {
                        best = candidate
                    }
                }
            }
        }
        return best
    }

    /**
     * The pattern-overlap arbiter: sorts by position (longest first at
     * equal start) and keeps a match only when it overlaps nothing kept.
     * Kept spans are therefore disjoint with strictly increasing ends, so
     * the only kept match a candidate can overlap is the LAST one and the
     * check is O(1) per candidate instead of a rescan. Overlap rather than
     * containment is deliberate: staggered same-family matches (lunedi 12
     * against 12 gennaio) share the day number, and keeping both would let
     * a leftover day swallow a merged day-plus-time entity downstream.
     */
    private fun <T> dedupeByOverlap(matches: List<T>, start: (T) -> Int, end: (T) -> Int): List<T> {
        val sorted = matches.sortedWith(compareBy({ start(it) }, { -(end(it) - start(it)) }))
        val kept = ArrayList<T>(sorted.size)
        for (candidate in sorted) {
            val overlapsKept = kept.isNotEmpty() && start(candidate) < end(kept.last())
            if (!overlapsKept) kept.add(candidate)
        }
        return kept
    }
}
