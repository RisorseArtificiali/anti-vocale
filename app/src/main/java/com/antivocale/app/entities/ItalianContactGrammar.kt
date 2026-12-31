package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: the Italian contact forms, phones, emails and URLs, in
 * their written shape AND their spoken ASR shape. The platform spike (AC1
 * note) showed the system classifier already reads written phones, emails and
 * URLs but never the spoken forms, and invents phones out of bare number
 * pairs; this file owns both halves of that lesson for the pure core:
 * recognize the spoken shapes the ASR really produces (chiocciola, punto,
 * digit words), and keep the digit-count guard high enough that number pairs
 * in prose never surface.
 *
 * Spans always stay on the ORIGINAL text; the normalized written value
 * travels in the entity's normalizedValue, so a chip can dial or mail
 * without rewriting what the user sees.
 */
object ItalianContactGrammar {

    // The cross-engine constructs come from CrossEngineRegex (see its KDoc):
    // no flag carries Unicode behavior, so the JVM battery and the device
    // see the same classes (tranche 5b).
    private const val WSTART = CrossEngineRegex.WORD_START
    private const val WS = CrossEngineRegex.WS
    private const val WS_CHARS = CrossEngineRegex.WS_CHARS
    private const val WORD_CHARS = CrossEngineRegex.WORD_CHARS
    private const val ASCII_DIGIT = CrossEngineRegex.ASCII_DIGIT

    // The spoken country prefix, its accented capital spelled by ci() like
    // every other accented literal (the fold rule's ONE owner).
    private val PIU = CrossEngineRegex.ci("più")

    // Written phone: digit groups (2 to 7 digits) separated by spaces, dots or
    // dashes, or one long run, optionally under a written +39/0039 prefix.
    // The digits are pinned to ASCII_DIGIT (this pattern never carried a
    // Unicode flag, and the dialing path cannot use non-ASCII digits).
    // Generous on purpose: the digit-count, first-digit and word-boundary
    // validation below is the real gate (9..13 national digits starting 0 or 3).
    private val WRITTEN_PHONE = Regex("""(?:\+$WS?39|00$WS?39)$WS?(?:$ASCII_DIGIT[${WS_CHARS}.\-]*){6,13}|$ASCII_DIGIT(?:[${WS_CHARS}.\-]*$ASCII_DIGIT){8,12}""")

    // Spoken phone: a run of at least 9 digit words, commas and spaces
    // allowed between them, optionally opened by a spoken or written Italian
    // country prefix. The uppercase U is spelled into the prefix class:
    // under a bare (?i) the JVM folds ASCII only, so [uù] alone would drop
    // "PIÙ" on the JVM while ICU matched it. "otto e trenta" never matches:
    // trenta is not a digit word and the run breaks at any non-digit word.
    private val SPOKEN_PHONE = Regex(
        """(?i)(?:$PIU$WS+(?:trentanove|39)[${WS_CHARS},]+)?(?:zero|uno|due|tre|quattro|cinque|sei|sette|otto|nove)(?:[${WS_CHARS},]+(?:zero|uno|due|tre|quattro|cinque|sei|sette|otto|nove)){8,}""",
    )

    private val WRITTEN_EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    // Spoken email: one or more local labels, the word chiocciola, then a
    // domain of two or more labels whose separator is the spoken word punto.
    // The labels are the [\p{L}\p{N}_-] class: a plain \w would be ASCII on
    // the JVM and Unicode on ICU, so accented Italian labels ("più") matched
    // on the phone and not in the battery. The final label must be letters
    // (checked in code) so "punto it" parses and "punto 3" does not.
    private val SPOKEN_EMAIL = Regex(
        """(?i)[${WORD_CHARS}-]+(?:$WS+punto$WS+[${WORD_CHARS}-]+)*$WS+chiocciola$WS+[${WORD_CHARS}-]+(?:$WS+punto$WS+[${WORD_CHARS}-]+)+""",
    )

    private val WRITTEN_URL = Regex("""${WSTART}https?://[^${WS_CHARS},;]+|${WSTART}www\.[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+(?:/[^${WS_CHARS},;]*)?""")

    private val PLUS_PREFIX = Regex("""^\+$WS?39""")
    private val ZEROS_PREFIX = Regex("""^00$WS?39""")
    private val SPOKEN_PREFIX = Regex("""^$PIU$WS+(?:trentanove|39)[${WS_CHARS},]+""")
    private val SPOKEN_SEPARATORS = Regex("""[${WS_CHARS},]+""")
    private val WHITESPACE = Regex("""$WS+""")

    /** Contacts in [transcript]: PHONE, EMAIL and URL entities with normalized values, in any order. */
    fun extract(transcript: String): List<ExtractedEntity> {
        val entities = ArrayList<ExtractedEntity>()
        for (match in WRITTEN_EMAIL.findAll(transcript)) {
            ExtractedEntity.create(
                transcript = transcript,
                start = match.range.first,
                end = match.range.last + 1,
                type = EntityType.EMAIL,
                normalizedValue = match.value,
            )?.let(entities::add)
        }
        for (match in SPOKEN_EMAIL.findAll(transcript)) {
            normalizedSpokenEmail(match.value)?.let { normalized ->
                ExtractedEntity.create(
                    transcript = transcript,
                    start = match.range.first,
                    end = match.range.last + 1,
                    type = EntityType.EMAIL,
                    normalizedValue = normalized,
                )?.let(entities::add)
            }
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
                )?.let(entities::add)
            }
        }
        for (match in SPOKEN_PHONE.findAll(transcript)) {
            spokenPhone(match.value)?.let { normalized ->
                ExtractedEntity.create(
                    transcript = transcript,
                    start = match.range.first,
                    end = match.range.last + 1,
                    type = EntityType.PHONE,
                    normalizedValue = normalized,
                )?.let(entities::add)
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
            )?.let(entities::add)
        }
        return entities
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

    /** Normalized spoken phone (+39 prefixed only when the prefix was spoken), or null outside 9..13 digit words. */
    private fun spokenPhone(raw: String): String? {
        val lower = raw.lowercase()
        val hasPrefix = SPOKEN_PREFIX.containsMatchIn(lower)
        val digits = lower.split(SPOKEN_SEPARATORS)
            .filter { it.isNotBlank() }
            .mapNotNull { word -> ItalianNumberWords.parseDigit(word)?.toString() }
        if (digits.size !in 9..13) return null
        return if (hasPrefix) "+39" + digits.joinToString("") else digits.joinToString("")
    }

    /** The written address for a spoken email (labels joined, chiocciola to @), or null when the final label is not letters of length at least 2. */
    private fun normalizedSpokenEmail(raw: String): String? {
        val joined = StringBuilder()
        var sawChiocciola = false
        for (part in raw.lowercase().split(WHITESPACE).filter { it.isNotBlank() }) {
            when (part) {
                "chiocciola" -> {
                    sawChiocciola = true
                    joined.append('@')
                }
                "punto" -> joined.append('.')
                else -> joined.append(part)
            }
        }
        if (!sawChiocciola) return null
        val domain = joined.toString().substringAfter('@', "")
        if (domain.isEmpty() || !domain.contains('.')) return null
        val finalLabel = domain.substringAfterLast('.')
        if (finalLabel.length < 2 || !finalLabel.all { it.isLetter() }) return null
        return joined.toString()
    }

    /** Walks the span end back over [chars]; the one owner of both trailing trims. */
    private fun trimSpanEnd(transcript: String, start: Int, end: Int, chars: String): Int {
        var newEnd = end
        while (newEnd > start && transcript[newEnd - 1] in chars) newEnd--
        return newEnd
    }
}
