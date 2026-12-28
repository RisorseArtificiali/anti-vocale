package com.antivocale.app.testing

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1338: the release-gate contract over [DialogSpiBridge]'s production
 * wiring. The bridge is debug-only surface whose KDoc promises that release
 * code never references it so R8 strips it; TASK-1315 shipped that promise
 * half-true (the ShareReceiverActivity and pick-handle writes were gated
 * while the two ViewModels' wire/handle/unwire and the pick handles'
 * onDispose clears were not, and any surviving write keeps the object
 * reachable in a minified release). This meta guard walks the main source
 * tree and fails when an executable DialogSpiBridge reference sits outside
 * a braced `if (BuildConfig.DEBUG) { ... }` region, so the strip claim
 * stays mechanically checkable instead of folklore.
 *
 * Scan semantics (the ViewModelTeardownConventionTest story, resolved
 * fail-closed through [RepoFiles]): the whole main tree walks except the
 * testing package (TestSpiOps is the bridge's one intended consumer and
 * the bridge itself lives there). A reference is covered when a DEBUG
 * gate opened on an earlier line is still open at its line, any-enclosing:
 * nesting the write inside further lambdas does not lose the gate, and a
 * gate closed earlier does not cover it. Whole-line comments, KDoc lines
 * and imports are skipped before their braces count, and string/char
 * literals plus trailing // comments are stripped from every counted
 * line, so prose braces cannot skew the depth (a bridge import is
 * flagged on its own line, per the blind-spot paragraph below).
 * KNOWN BLIND SPOTS: the brace-stripping residue is a brace inside a
 * multi-line \"\"\" string (none exist in the scanned tree), and the
 * gate must be the braced block form: the early-return
 * `if (!BuildConfig.DEBUG) return` idiom is deliberately unrecognized so
 * the convention stays one shape. The scan reads src/main only: the
 * flavor sets (playStore, fdroid) hold just CrashReporter today, the
 * build-type sets (debug, nightly) are debug-only code or a release
 * clone of main, and a file that grows elsewhere joins this contract by
 * moving into src/main. An import of the bridge outside the testing
 * package is a violation on its own line because an import cannot sit
 * inside a gate; the gated convention spells the fully-qualified name.
 */
class DialogSpiBridgeReleaseGateTest {

    private val debugGateLine = Regex(
        """^if\s*\(\s*(?:com\.antivocale\.app\.)?BuildConfig\.DEBUG\s*\)\s*\{$""")

    /** A double-quoted literal with escapes, and a single-quoted one. */
    private val stringLiteral = Regex(""""([^"\\]|\\.)*"""")
    private val charLiteral = Regex("'([^'\\\\]|\\\\.)'")

    @Test
    fun `production source references the bridge only inside debug gates`() {
        val mainRoot = RepoFiles.resolve("src/main/java/com/antivocale/app")
        val violations = mainRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            // The exact package path, not a directory name: a production
            // subpackage that happens to be called "testing" stays in the
            // scan.
            .filter { it.relativeTo(mainRoot).invariantSeparatorsPath.let { p ->
                !p.startsWith("testing/")
            } }
            .map { it to ungatedReferences(it.readText()) }
            .filter { (_, lines) -> lines.isNotEmpty() }
            .flatMap { (file, lines) -> lines.map { "${file.name}:$it" } }
            .sorted()
            .toList()

        assertTrue(
            "DialogSpiBridge references outside a BuildConfig.DEBUG gate: $violations. " +
                "TASK-1338 contract: wrap the owner's wire, handle writes and unwire in " +
                "one braced if (BuildConfig.DEBUG) block (the ShareReceiverActivity " +
                "form), so a release build carries no reference and R8 strips the bridge.",
            violations.isEmpty(),
        )
    }

    /** Line numbers of bridge references that no open DEBUG gate covers. */
    private fun ungatedReferences(text: String): List<Int> {
        // Token-free files are the overwhelming majority: one contains
        // check skips their per-line scan entirely.
        if (!text.contains(REFERENCE)) return emptyList()
        // One entry per open brace: true when that brace opened a DEBUG
        // gate. any-enclosing semantics only need "some true is open".
        // Braces count in textual order: a balanced single line directly
        // under a gate (`firstOrNull { ... }`) must open and close its
        // own brace, not swap the gate entry for a plain one.
        val depth = ArrayDeque<Boolean>()
        val violations = mutableListOf<Int>()
        text.lineSequence().forEachIndexed { index, raw ->
            val code = raw.trim()
            if (code.startsWith("import ")) {
                // An import cannot sit inside a gate, so importing the
                // bridge IS the violation (and an aliased import would
                // also escape the token scan on the use sites).
                if (code.contains(REFERENCE)) violations += index + 1
                return@forEachIndexed
            }
            if (code.startsWith("*") || code.startsWith("//")) return@forEachIndexed
            // String and char literals, then any trailing line comment,
            // are stripped before braces count: a lone '{' inside a string
            // literal would push a phantom depth entry whose later pop
            // eats the gate's own close and leaves a dead gate recorded
            // as open (review nit, fail-open direction).
            val counted = charLiteral.replace(stringLiteral.replace(code, ""), "''")
                .substringBefore("//")
            val gate = debugGateLine.matches(counted)
            val referenceAt = counted.indexOf(REFERENCE)
            counted.forEachIndexed { i, c ->
                // The reference reads the gate state at its position:
                // closes before it apply, the brace of the lambda it may
                // open on the same line has not opened yet.
                if (i == referenceAt && depth.none { it }) violations += index + 1
                when (c) {
                    '{' -> depth.addLast(gate)
                    '}' -> depth.removeLastOrNull()
                }
            }
        }
        return violations
    }

    private companion object {
        /** The bare class name also matches the fully-qualified spelling. */
        const val REFERENCE = "DialogSpiBridge"
    }
}
