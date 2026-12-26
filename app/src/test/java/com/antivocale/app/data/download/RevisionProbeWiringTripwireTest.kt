package com.antivocale.app.data.download

import com.antivocale.app.testing.RepoFiles
import java.io.File
import kotlin.io.invariantSeparatorsPath
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1226 slice 2 tripwire: the probe ships UNHOOKED. Dispatch verified
 * pre-code that the Models tab and the model page carry NO explicit user
 * refresh action, so referencing the executor anywhere in production code
 * would mean firing it outside a user gesture, which the task's privacy
 * contract forbids (never in the background, never at startup, never
 * from a collector or init). This test pins that no production source
 * set (main plus both store flavors) mentions [RevisionProbeClient]
 * outside its own definition file until slice 3 adds the refresh
 * gesture. When slice 3 wires it, REPLACE this test with one asserting
 * BOTH invariants: the only call site is that gesture, and it derives
 * the acceptable-sha list through the composition the load gates consume
 * (healedAcceptablePinSets for built-ins, the record's own pins for
 * imported external models), never a hand-built ad-hoc list.
 */
class RevisionProbeWiringTripwireTest {

    @Test
    fun `no production source references the probe executor before slice 3`() {
        val roots = listOf("src/main/java", "src/playStore/java", "src/fdroid/java")
            .mapNotNull { root -> runCatching { RepoFiles.resolve(root) }.getOrNull() }
        // A cwd where no root resolves would otherwise scan nothing and
        // pass vacuously: the tripwire must never disarm itself silently.
        assertTrue(
            "no production source roots resolved; the tripwire cannot scan (cwd " +
                File(".").absolutePath + ")",
            roots.isNotEmpty())
        val offenders = roots.asSequence()
            .flatMap { it.walkTopDown() }
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.invariantSeparatorsPath.endsWith("data/download/RevisionProbe.kt") }
            .filter { it.readText().contains("RevisionProbeClient") }
            .map { it.invariantSeparatorsPath }
            .toList()
        assertTrue(
            "RevisionProbeClient is referenced outside its own file: $offenders. " +
                "TASK-1226 slice 2 delivers the probe core unhooked; fire it only from the " +
                "explicit user refresh gesture slice 3 adds, then update this tripwire.",
            offenders.isEmpty())
    }
}
