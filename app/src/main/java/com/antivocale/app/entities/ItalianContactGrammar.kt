package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: the Italian SPOKEN contact forms, chiocciola emails
 * and digit-word phones. The platform spike (AC1 note) showed the system
 * classifier already reads written phones, emails and URLs but never the
 * spoken forms, and invents phones out of bare number pairs; the written
 * shapes are language-independent and live in [WrittenContactForms] (the
 * tranche-6b split), so this file owns what is actually Italian: the
 * spoken shapes the ASR really produces (chiocciola, punto, digit words),
 * with the digit-count guard high enough that number pairs in prose never
 * surface.
 *
 * Spans always stay on the ORIGINAL text; the normalized written value
 * travels in the entity's normalizedValue, so a chip can dial or mail
 * without rewriting what the user sees.
 */
object ItalianContactGrammar {

    // The cross-engine constructs come from CrossEngineRegex (see its KDoc):
    // no flag carries Unicode behavior, so the JVM battery and the device
    // see the same classes (tranche 5b).
    private const val WS = CrossEngineRegex.WS
    private const val WS_CHARS = CrossEngineRegex.WS_CHARS
    private const val WORD_CHARS = CrossEngineRegex.WORD_CHARS

    // The spoken country prefix, its accented capital spelled by ci() like
    // every other accented literal (the fold rule's ONE owner).
    private val PIU = CrossEngineRegex.ci("più")

    // Spoken phone: a run of at least 9 digit words, commas and spaces
    // allowed between them, optionally opened by a spoken or written Italian
    // country prefix. The uppercase U is spelled into the prefix class:
    // under a bare (?i) the JVM folds ASCII only, so [uù] alone would drop
    // "PIÙ" on the JVM while ICU matched it. "otto e trenta" never matches:
    // trenta is not a digit word and the run breaks at any non-digit word.
    private val SPOKEN_PHONE = Regex(
        """(?i)(?:$PIU$WS+(?:trentanove|39)[${WS_CHARS},]+)?(?:zero|uno|due|tre|quattro|cinque|sei|sette|otto|nove)(?:[${WS_CHARS},]+(?:zero|uno|due|tre|quattro|cinque|sei|sette|otto|nove)){8,}""",
    )

    // Spoken email: one or more local labels, the word chiocciola, then a
    // domain of two or more labels whose separator is the spoken word punto.
    // The labels are the [\p{L}\p{N}_-] class: a plain \w would be ASCII on
    // the JVM and Unicode on ICU, so accented Italian labels ("più") matched
    // on the phone and not in the battery. The final label must be letters
    // (checked in code) so "punto it" parses and "punto 3" does not.
    private val SPOKEN_EMAIL = Regex(
        """(?i)[${WORD_CHARS}-]+(?:$WS+punto$WS+[${WORD_CHARS}-]+)*$WS+chiocciola$WS+[${WORD_CHARS}-]+(?:$WS+punto$WS+[${WORD_CHARS}-]+)+""",
    )

    private val SPOKEN_PREFIX = Regex("""^$PIU$WS+(?:trentanove|39)[${WS_CHARS},]+""")
    private val SPOKEN_SEPARATORS = Regex("""[${WS_CHARS},]+""")
    private val WHITESPACE = Regex("""$WS+""")

    /** Contacts in [transcript]: the written half every language shares plus the Italian spoken forms, ONE list, in any order. */
    fun extract(transcript: String): List<ExtractedEntity> {
        val entities = ArrayList<ExtractedEntity>()
        WrittenContactForms.addEntitiesTo(transcript, entities)
        addSpokenEntitiesTo(transcript, entities)
        return entities
    }

    /** The SPOKEN half: chiocciola emails and digit-word phones, the Italian ASR shapes. */
    private fun addSpokenEntitiesTo(transcript: String, out: MutableList<ExtractedEntity>) {
        for (match in SPOKEN_EMAIL.findAll(transcript)) {
            normalizedSpokenEmail(match.value)?.let { normalized ->
                ExtractedEntity.create(
                    transcript = transcript,
                    start = match.range.first,
                    end = match.range.last + 1,
                    type = EntityType.EMAIL,
                    normalizedValue = normalized,
                )?.let(out::add)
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
                )?.let(out::add)
            }
        }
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
}
