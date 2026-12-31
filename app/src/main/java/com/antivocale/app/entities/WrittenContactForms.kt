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
 * The written-phone gate stays the Italian one (first digit 0 or 3,
 * 9..13 national digits): a documented limit, not a per-language claim.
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
    // dashes, or one long run, optionally under a written +39/0039 prefix.
    // The digits are pinned to ASCII_DIGIT (this pattern never carried a
    // Unicode flag, and the dialing path cannot use non-ASCII digits).
    // Generous on purpose: the digit-count, first-digit and word-boundary
    // validation below is the real gate (9..13 national digits starting 0 or 3).
    private val WRITTEN_PHONE = Regex("""(?:\+$WS?39|00$WS?39)$WS?(?:$ASCII_DIGIT[${WS_CHARS}.\-]*){6,13}|$ASCII_DIGIT(?:[${WS_CHARS}.\-]*$ASCII_DIGIT){8,12}""")

    private val WRITTEN_EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    private val WRITTEN_URL = Regex("""${WSTART}https?://[^${WS_CHARS},;]+|${WSTART}www\.[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?:/[^${WS_CHARS},;]*)?""")

    private val PLUS_PREFIX = Regex("""^\+$WS?39""")
    private val ZEROS_PREFIX = Regex("""^00$WS?39""")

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

    /** National digits (the +39/0039 prefix becomes a +39 on the value only when it was written), or null when the count or the first digit is not an Italian number. */
    private fun writtenPhone(raw: String): String? {
        val hasPrefix = PLUS_PREFIX.containsMatchIn(raw) || ZEROS_PREFIX.containsMatchIn(raw)
        val body = PLUS_PREFIX.replace(raw, "").let { ZEROS_PREFIX.replace(it, "") }
        val digits = body.filter { it.isDigit() }
        if (digits.length !in 9..13) return null
        if (digits.first() != '0' && digits.first() != '3') return null
        return if (hasPrefix) "+39$digits" else digits
    }

    /** Walks the span end back over [chars]; the one owner of both trailing trims. */
    private fun trimSpanEnd(transcript: String, start: Int, end: Int, chars: String): Int {
        var newEnd = end
        while (newEnd > start && transcript[newEnd - 1] in chars) newEnd--
        return newEnd
    }
}
