package com.antivocale.app.testing

import kotlin.io.invariantSeparatorsPath
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1346: the release-gate contract over the revision-plant debug
 * surface, in the DialogSpiBridgeReleaseGateTest pattern (a prose strip
 * promise made mechanically checkable by a fail-closed source scan, the
 * whole main tree walked except the testing package).
 *
 * Pin 1: [TestSpiOps] (the engine the plant op lives in) is referenced by
 * NO executable line in src/main outside the testing package. That is the
 * strip claim the engine's own KDoc makes ("nothing else in main
 * references this class, so R8 strips it from both minified release
 * flavors"), and the plant rides on it: a main-tree reference would keep
 * the whole engine, plant included, reachable in a minified release
 * build. KDoc and // comment lines are skipped so prose mentions stay
 * legal (the LogsViewModel seam note names the idiom in prose); src/main
 * is the only scanned root for the same reason the DialogSpiBridge gate
 * names (the flavor sets hold CrashReporter alone, the build-type sets
 * are debug-only or release clones of main).
 *
 * Pin 2: the op never opens a second path into the update runner. The
 * engine's source must not reference the update dispatch intent factory,
 * the runner, or the acceptance store: the plant writes the notice holder
 * ONLY, and the Aggiorna tap, the records, the staging twin and the
 * dispatch stay the ModelViewModel's production code (the task's AC#2,
 * kept enforceable instead of folklore).
 */
class RevisionPlantReleaseGateTest {

    @Test
    fun `main source references TestSpiOps only inside the testing package`() {
        val mainRoot = RepoFiles.resolve("src/main/java/com/antivocale/app")
        val violations = mainRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".kt") }
            .filter { file ->
                !file.relativeTo(mainRoot).invariantSeparatorsPath.startsWith("testing/")
            }
            .flatMap { file ->
                file.readLines().mapIndexed { i, raw -> i + 1 to raw.trim() }
                    .filter { (_, code) ->
                        !code.startsWith("*") && !code.startsWith("//") && code.contains("TestSpiOps")
                    }
                    .map { (line, _) -> "${file.name}:$line" }
            }
            .sorted()
            .toList()
        assertTrue(
            "TestSpiOps references outside the testing package: $violations. The engine is " +
                "debug-only surface; an executable main reference keeps it reachable in a " +
                "minified release build (the strip claim its own KDoc makes).",
            violations.isEmpty())
    }

    @Test
    fun `the ops engine never references the update runner, its records or its dispatch`() {
        val engine = RepoFiles.resolve("src/main/java/com/antivocale/app/testing/TestSpiOps.kt")
        val text = engine.readText()
        val offenders = listOf(
            "revisionUpdateIntent", "RevisionUpdateRunner", "RevisionAcceptanceStore")
            .filter { text.contains(it) }
        assertTrue(
            "TestSpiOps must not reference $offenders: the plant op writes the notice holder " +
                "only; a second path into the update runner is the exact drift TASK-1346's " +
                "AC#2 forbids (the tap, the records, the staging twin and the dispatch stay " +
                "the ViewModel's production code).",
            offenders.isEmpty())
    }
}
