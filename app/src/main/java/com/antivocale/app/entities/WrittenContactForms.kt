package com.antivocale.app.entities

/**
 * TASK-1125 tranche 6b: the WRITTEN contact forms, digit-run phones,
 * literal emails and literal URLs, the surface shapes every language
 * shares. The language-neutral extractor ([TranscriptEntityExtractor])
 * answers these ALONE for a language with no grammar of its own: only
 * the date grammars and the spoken forms are per-language, which is the
 * settings copy's promise (the emulator-leg defect: a Whisper "en" row
 * kept no link at all). The Italian grammar composes this object with
 * its own spoken half, so the two halves cannot drift apart.
 *
 * The written-phone gate is TWO documented limits, not a per-language
 * claim: without an explicit prefix a number must be the Italian shape
 * (first digit 0 or 3, 9..13 national digits); with an explicit + or 00
 * prefix and a country code OTHER than 39 it is international, any
 * language, normalized as + plus every digit with a total of 8..15
 * digits (the E.164 length bound, tranche 6c). A 39 prefix never gains
 * the international relaxation: its national digits keep the Italian gate.
 */
object WrittenContactForms {

    // The cross-engine constructs come from CrossEngineRegex (see its
    // KDoc): no flag carries Unicode behavior, so the JVM battery and the
    // device see the same classes (tranche 5b).
    private const val WS = CrossEngineRegex.WS
    private const val WS_CHARS = CrossEngineRegex.WS_CHARS
    private const val WSTART = CrossEngineRegex.WORD_START
    private const val ASCII_DIGIT = CrossEngineRegex.ASCII_DIGIT

    // Written phone: digit groups (2 to 7 digits) separated by spaces, dots or
    // dashes, or one long run, optionally under a written prefix. Three
    // alternatives in order, and the order is load-bearing: the +39/0039
    // shape keeps the national 6..13 body, then the explicit international
    // prefix (tranche 6c, + or 00 with any digit body of 8..15 total digits,
    // the E.164 bound), then the bare digit run the Italian gate judges.
    // The digits are pinned to ASCII_DIGIT (this pattern never carried a
    // Unicode flag, and the dialing path cannot use non-ASCII digits).
    // Generous on purpose: the digit-count, prefix and word-boundary
    // validation in writtenPhone is the real gate.
    private val WRITTEN_PHONE = Regex(
        """(?:\+$WS?$HOME_CODE|00$WS?$HOME_CODE)$WS?(?:$ASCII_DIGIT[${WS_CHARS}.\-]*){6,13}""" +
            """|(?:\+|00)$WS?$ASCII_DIGIT(?:[${WS_CHARS}.\-]*$ASCII_DIGIT){7,14}""" +
            """|$ASCII_DIGIT(?:[${WS_CHARS}.\-]*$ASCII_DIGIT){8,12}""",
    )

    private val WRITTEN_EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    private val WRITTEN_URL = Regex("""${WSTART}https?://[^${WS_CHARS},;]+|${WSTART}www\.[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?:/[^${WS_CHARS},;]*)?""")

    // The Italian home prefix at the start of a span: +39, 0039 and also the
    // doubled form +0039 people type in real contacts (code review round,
    // tranche 6c: without the 00? arm it normalized as a malformed foreign
    // number). HOME_CODE is the ONE owner of the "39" literal: WRITTEN_PHONE's
    // first alternative and the gate below must both name it, and the digit
    // bounds in the alternation ({6,13} national, {7,14} international,
    // {8,12} bare) mirror the bounds italianNational and the 8..15 gate
    // check, generous regex first, the gate decisive (a change must move
    // both layers together).
    private const val HOME_CODE = "39"
    private val ITALIAN_PREFIX = Regex("""^(?:\+(?:00)?|00)$WS?$HOME_CODE""")

    /** The written contacts of [transcript] as a new list, in any order. */
    fun entities(transcript: String): List<ExtractedEntity> =
        ArrayList<ExtractedEntity>().also { addEntitiesTo(transcript, it) }

    /** The same entities appended into [out], so a composing grammar builds ONE list. */
    fun addEntitiesTo(transcript: String, out: MutableList<ExtractedEntity>) {
        for (match in WRITTEN_EMAIL.findAll(transcript)) {
            ExtractedEntity.create(
                transcript = transcript,
                start = match.range.first,
                end = match.range.last + 1,
                type = EntityType.EMAIL,
                normalizedValue = match.value,
            )?.let(out::add)
        }
        for (match in WRITTEN_PHONE.findAll(transcript)) {
            // The greedy separator run can swallow the space after the last
            // digit; trim it before the boundary gate, or "al +39 347 5550142
            // grazie" fails the gate on the following word.
            val end = trimSpanEnd(transcript, match.range.first, match.range.last + 1, " \t.-")
            if (!wordBounded(transcript, match.range.first, end)) continue
            writtenPhone(transcript.substring(match.range.first, end))?.let { normalized ->
                ExtractedEntity.create(
                    transcript = transcript,
                    start = match.range.first,
                    end = end,
                    type = EntityType.PHONE,
                    normalizedValue = normalized,
                )?.let(out::add)
            }
        }
        for (match in WRITTEN_URL.findAll(transcript)) {
            val end = trimSpanEnd(transcript, match.range.first, match.range.last + 1, ".,;:!?")
            val start = match.range.first
            ExtractedEntity.create(
                transcript = transcript,
                start = start,
                end = end,
                type = EntityType.URL,
                normalizedValue = transcript.substring(start, end),
            )?.let(out::add)
        }
    }

    /** True when no letter or digit touches the span from outside, so a digit run inside a word never becomes a phone. */
    private fun wordBounded(transcript: String, start: Int, end: Int): Boolean {
        val before = if (start == 0) ' ' else transcript[start - 1]
        val after = if (end == transcript.length) ' ' else transcript[end]
        return !before.isLetterOrDigit() && !after.isLetterOrDigit()
    }

    /**
     * The one written-phone normalization. The +39/0039 shapes strip their
     * prefix and pass the national digits to [italianNational]; an explicit
     * + or 00 over any OTHER country code is international and keeps every
     * digit behind the + (the 00 form reads as its + equivalent, tranche
     * 6c); a prefixless span stays on the Italian gate.
     */
    private fun writtenPhone(raw: String): String? {
        val home = ITALIAN_PREFIX.find(raw)
        if (home != null) {
            val body = raw.substring(home.value.length)
            return italianNational(body.filter { it.isDigit() })?.let { "+$HOME_CODE$it" }
        }
        if (raw.startsWith("+") || raw.startsWith("00")) {
            // The 8..15 bound counts the NUMBER, not the prefix: the 00 form
            // is gated after reading as its + equivalent (code review round,
            // tranche 6c: gating the raw digits let the 00 form slip through
            // 6..13-digit bodies and dropped 14..15-digit E.164 numbers).
            val value = if (raw.startsWith("+")) raw.filter { it.isDigit() }
            else raw.filter { it.isDigit() }.drop(2)
            if (value.length !in 8..15) return null
            return "+$value"
        }
        return italianNational(raw.filter { it.isDigit() })
    }

    /** The Italian gate: 9..13 national digits starting 0 or 3, or null. */
    private fun italianNational(digits: String): String? {
        if (digits.length !in 9..13) return null
        if (digits.first() != '0' && digits.first() != '3') return null
        return digits
    }

    /** Walks the span end back over [chars]; the one owner of both trailing trims. */
    private fun trimSpanEnd(transcript: String, start: Int, end: Int, chars: String): Int {
        var newEnd = end
        while (newEnd > start && transcript[newEnd - 1] in chars) newEnd--
        return newEnd
    }
}
