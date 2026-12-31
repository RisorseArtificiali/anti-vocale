package com.antivocale.app.entities

/**
 * TASK-1125 tranche 5b: the ONE owner of the regex constructs that must
 * behave identically on the JVM (the unit-test engine) and on Android's
 * ICU-backed java.util.regex (the device engine). The two engines disagree
 * wherever Unicode behavior rides on a flag: Android THROWS
 * PatternSyntaxException on the U inline flag (UNICODE_CHARACTER_CLASS),
 * its lowercase u is accepted only as a no-op because ICU's (?i) always
 * folds Unicode, and on the JVM those same flags are what widen boundaries,
 * predefined classes and the case fold beyond ASCII. A pattern carrying
 * Unicode behavior through flags therefore compiles in every JVM battery
 * and never initializes on the device (exactly how the slice-1 grammar
 * shipped). The contract, pinned by RegexEngineContractTest, is that no app
 * regex carries that behavior in flags: it is spelled into the pattern text
 * with the constructs below, identical on both engines by construction.
 *
 * The pin, per construct (JVM default / JVM with the Unicode flags / ICU):
 * - \s: [ \t\n\u000B\f\r] on the JVM (the flags widen it to the full
 *   Unicode White_Space set); ICU defines [\t\n\f\r\p{Z}], which lacks
 *   \u000B and adds every Unicode space separator. [WS_CHARS] pins the
 *   ASCII six plus the two typography spaces an ASR transcript can carry,
 *   U+00A0 and U+202F.
 * - \d: [0-9] on the JVM, \p{Nd} with the flags and on ICU; [DECIMAL_DIGIT]
 *   pins Nd, what the flag-carrying date grammar matched.
 * - \w and \b: ASCII [A-Za-z0-9_] on the JVM, Unicode word characters with
 *   the flags and on ICU; [WORD_CHARS] pins letters, numbers and the
 *   underscore, and [WORD_START]/[WORD_END] spell the boundaries as
 *   lookarounds. At every call site the boundary sits directly against a
 *   matched word or digit, so the lookaround pair equals the flag-carrying
 *   \b; no site needs the bare-anchor semantics.
 * - case folding: ASCII-only under a bare (?i) on the JVM, Unicode on ICU;
 *   [ci] spells the lowercase/uppercase pair for every accented literal, so
 *   a capitalized accent matches on both engines without any flag.
 */
internal object CrossEngineRegex {

    /** The whitespace class content: the ASCII \s six plus U+00A0 and U+202F. */
    internal const val WS_CHARS = " \\t\\n\\u000B\\f\\r\\u00A0\\u202F"

    /** [WS_CHARS] as a character class. */
    internal const val WS = "[$WS_CHARS]"

    /** \p{Nd}: the Unicode decimal digits, what the JVM matched under the Unicode flags and what ICU's \d always is. */
    internal const val DECIMAL_DIGIT = "\\p{Nd}"

    /** [0-9]: the ASCII digits. The pin for patterns that never carried a Unicode flag (the JVM's bare \d) or whose downstream cannot use non-ASCII digits (a dialing path, a hex parser); ICU's \d is U+Nd and would otherwise widen them on the device. */
    internal const val ASCII_DIGIT = "[0-9]"

    /** The word-character class content: Unicode letters, numbers and the underscore. */
    internal const val WORD_CHARS = "\\p{L}\\p{N}_"

    /** Not preceded by a word character: the left half of a word boundary. */
    internal const val WORD_START = "(?<![$WORD_CHARS])"

    /** Not followed by a word character: the right half of a word boundary. */
    internal const val WORD_END = "(?![$WORD_CHARS])"

    /**
     * The case-tolerant form of a literal [word]: ASCII characters pass
     * through (metacharacters escaped), a non-ASCII letter becomes its
     * lowercase/uppercase class so its capital matches without relying on a
     * fold flag, and a caseless character passes through as itself. A
     * character whose uppercase form is not a single character degrades to
     * the caseless literal, which is unreachable for the Italian alphabet.
     */
    internal fun ci(word: String): String = buildString {
        for (c in word) {
            when {
                c in META -> append('\\').append(c)
                c.code < 128 -> append(c)
                c.isLetter() && c.lowercaseChar() != c.uppercaseChar() ->
                    append('[').append(c.lowercaseChar()).append(c.uppercaseChar()).append(']')
                else -> append(c)
            }
        }
    }

    /**
     * The case-tolerant alternation of [alternatives], longest member first:
     * the ONE shape the grammar's word tables and the engine's escaped
     * fragments share, so a spelling accepted for matching can never drift
     * between consumers.
     */
    internal fun ciAlternation(alternatives: Iterable<String>): String =
        alternatives.sortedByDescending { it.length }.joinToString("|") { ci(it) }

    private const val META = "\\^$.|?*+()[]{}"
}
