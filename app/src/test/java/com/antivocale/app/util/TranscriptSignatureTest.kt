package com.antivocale.app.util

import com.antivocale.app.data.PreferencesManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** TASK-647: the signature assembly consumed by every exit surface. */
class TranscriptSignatureTest {

    @Test
    fun `append puts the signature after the transcript`() {
        assertEquals("ciao\n-- AI --", TranscriptSignature.apply("ciao", "-- AI --", "append"))
    }

    @Test
    fun `prepend puts the signature before the transcript`() {
        assertEquals("-- AI --\nciao", TranscriptSignature.apply("ciao", "-- AI --", "prepend"))
    }

    @Test
    fun `blank signature returns the transcript unchanged`() {
        assertEquals("ciao", TranscriptSignature.apply("ciao", "   ", "append"))
    }

    @Test
    fun `unknown position falls back to append`() {
        assertEquals("ciao\n-- AI --", TranscriptSignature.apply("ciao", "-- AI --", "sideways"))
    }

    @Test
    fun `blank transcript yields the signature alone, no dangling separator`() {
        assertEquals("-- AI --", TranscriptSignature.apply("", "-- AI --", "append"))
        assertEquals("-- AI --", TranscriptSignature.apply("", "-- AI --", "prepend"))
    }

    @Test
    fun `surrounding whitespace is trimmed on both parts`() {
        assertEquals("ciao\ns", TranscriptSignature.apply("  ciao\n", " s ", "append"))
    }

    /**
     * TASK-1311 AC#2 pin: the effectiveSpec fold answers the default spec
     * AND stamps the shared snapshot (lastResolved/lastResolvedIsLive) on
     * the way out, so a cancelled resolve would poison the snapshot every
     * later notification reads, not just return a wrong value once.
     */
    @Test
    fun `a cancellation while resolving the spec propagates instead of returning the default`() {
        val preferences = mockk<PreferencesManager> {
            every { signatureEnabled } returns flow {
                throw CancellationException("scope cancelled mid-resolve")
            }
        }
        assertThrows(CancellationException::class.java) {
            runBlocking {
                TranscriptSignature.effectiveSpec(preferences, "default text")
            }
        }
    }
}
