package com.antivocale.app.testing

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1125 tranche 5b: the regex-engine contract. Android's java.util.regex
 * is ICU-backed and REJECTS the U inline flag with a PatternSyntaxException
 * thrown from the native compiler, while on the JVM the U flag (and the
 * lowercase u) are exactly what widen boundaries, predefined classes and the
 * case fold beyond ASCII. A pattern that carries Unicode behavior through
 * those flags therefore compiles in every JVM and Robolectric battery and
 * still never initializes on the device, which is precisely how the slice-1
 * grammar shipped: ItalianDateTimeGrammar.<clinit> crashed on the phone with
 * the U flag in its prefix, invisible to the whole suite.
 *
 * The contract: no app regex may rely on that flag family. Unicode behavior
 * is spelled INTO the pattern text instead, through the shared constructs of
 * CrossEngineRegex (word-boundary lookarounds over Unicode classes, the
 * pinned whitespace and digit classes, lowercase/uppercase pairs for
 * accented literals), which the two engines execute identically by
 * construction.
 *
 * Boundary and residual risk: every app source set is scanned (main plus
 * the flavor sets, the JVM-regex surface Robolectric batteries exercise),
 * comments included, so prose may not quote the offending literals. What
 * the scan cannot see is a flag assembled INDIRECTLY, a set of RegexOption
 * values or a pattern concatenated across lines: accepted residual risk,
 * the constructs the engines diverge on live behind CrossEngineRegex, so
 * the indirect route has no reason to exist.
 */
class RegexEngineContractTest {

    private val inlineUorUFlag = Regex("""\(\?[A-Za-z-]*[uU]""")
    private val unicodeFlagConstant = Regex("""\.(?:UNICODE_CHARACTER_CLASS|UNICODE_CASE)\b""")

    private val reason =
        "Android's ICU-backed java.util.regex throws PatternSyntaxException on the U inline flag " +
            "(TASK-1125 tranche 5b: the grammar never initialized on device), and the lowercase u " +
            "is accepted there only as a no-op, so JVM behavior diverges from the phone either way. " +
            "Carry Unicode behavior in the pattern text, never in flags: CrossEngineRegex owns the " +
            "boundary lookarounds, the whitespace and digit classes and the lowercase/uppercase pairs."

    @Test
    fun `no app regex carries Unicode behavior through the u or U inline flags or the flag constants`() {
        val offenders = mutableListOf<String>()
        val srcRoot = RepoFiles.resolve("src")
        val appSourceSets = srcRoot.listFiles { file -> file.isDirectory && file.name !in TEST_SOURCE_SETS }.orEmpty()
        appSourceSets
            .map { File(it, "java") }
            .filter { it.isDirectory }
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" } }
            .forEach { file ->
                file.readLines().forEachIndexed { index, line ->
                    inlineUorUFlag.find(line)?.let {
                        offenders += "${file.path}:${index + 1} carries the inline flag '${it.value}': $reason"
                    }
                    unicodeFlagConstant.find(line)?.let {
                        offenders += "${file.path}:${index + 1} names the flag constant '${it.value}': $reason"
                    }
                }
            }
        assertTrue(
            offenders.joinToString("\n\n") { it },
            offenders.isEmpty(),
        )
    }

    private companion object {
        /** The JVM-regex batteries never run the instrumented sets; they stay outside the contract. */
        private val TEST_SOURCE_SETS = setOf("test", "androidTest")
    }
}
