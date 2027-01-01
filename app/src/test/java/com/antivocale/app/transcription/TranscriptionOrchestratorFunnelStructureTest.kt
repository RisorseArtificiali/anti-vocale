package com.antivocale.app.transcription

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1409 B2-fix2 (rule A): the structural guarantee the funnel refactor
 * exists for. Every fallback RERUN trigger must live inside the one
 * decision chain ([TranscriptionOrchestrator]'s decideEngineFallback and
 * the landing helper it calls); the phase bodies (the extracted run*
 * functions of runRequestMain) must contain ZERO triggers. Each tranche
 * before this one added a trigger in one phase and missed another (the
 * load catch, then a decode arm waiting on a NativeError nothing throws);
 * this test fails the day someone puts one back, whatever the phase.
 */
class TranscriptionOrchestratorFunnelStructureTest {

    private val source: String =
        RepoFiles.resolve(
            "src/main/java/com/antivocale/app/transcription/TranscriptionOrchestrator.kt")
            .readText()

    /** The body span of the named function (brace matching from its
     * declaration; fails the test when the declaration is not found). */
    private fun bodyOf(functionDeclaration: String): String {
        val start = source.indexOf(functionDeclaration)
        assertTrue("declaration not found: $functionDeclaration", start >= 0)
        val open = source.indexOf('{', start)
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        assertTrue("unbalanced braces for $functionDeclaration", false)
        return ""
    }

    private val triggerTokens = listOf(
        "pickTinyAsrFallbackCandidates(",
        "RequestMainOutcome.Restart(",
    )

    private val phaseBodies = listOf(
        "private suspend fun runRequestMain(",
        "private suspend fun runSubtitleArms(",
        "private suspend fun runEngagementGate(",
        "private suspend fun runFirstPassAndLoad(",
        "private suspend fun runDecodeDispatch(",
        "private suspend fun runPostPassChain(",
        "private suspend fun runSpeakerLabeling(",
    )

    @Test
    fun `no phase body contains a fallback trigger`() {
        for (declaration in phaseBodies) {
            val body = bodyOf(declaration)
            for (token in triggerTokens) {
                assertTrue(
                    "the phase $declaration contains the fallback trigger '$token': " +
                        "rerun decisions belong to the funnel alone",
                    token !in body)
            }
        }
    }

    @Test
    fun `the decision chain owns every candidate walk`() {
        // Every call to the candidate walk must sit inside the ONE decision
        // function (the landing helper calls nothing but the decision's
        // products), so a future trigger cannot hide in a helper.
        val owners = listOf(
            "private suspend fun decideEngineFallback(",
        ).map { bodyOf(it) }
        val callCount = source.split("pickTinyAsrFallbackCandidates(").size - 1
        val ownedCount = owners.sumOf { it.split("pickTinyAsrFallbackCandidates(").size - 1 }
        // The declaration itself plus the decision's call.
        assertTrue(
            "every pickTinyAsrFallbackCandidates call must live in decideEngineFallback " +
                "(calls=$callCount owned=$ownedCount)",
            callCount == ownedCount + 1)
    }
}
