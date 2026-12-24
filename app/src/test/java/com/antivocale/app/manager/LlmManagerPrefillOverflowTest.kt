package com.antivocale.app.manager

import com.antivocale.app.transcription.TranscriptionException
import com.google.ai.edge.litertlm.Engine
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * TASK-1263: the boundary classifier pin. LlmManager recognizes the
 * engine's state-entry overflow ONCE (the anchored phrase, walked through
 * causes and suppressed exceptions) and raises the typed
 * [TranscriptionException.PrefillOverflow] over the original; every
 * consumer dispatches on the class. The generate path itself needs a live
 * LiteRT conversation (the LlmManagerGenerationOutcomeTest precedent), so
 * the translation contract is pinned here at the classifier the boundary
 * catch calls.
 */
class LlmManagerPrefillOverflowTest {

    @Test
    fun `a cause-chained engine message is classified and an unrelated message is not`() {
        // The exact device wording (2026-09-25): the capacity suffix must
        // not matter, only the engine's fixed preamble.
        val jni = RuntimeException(
            "Prefill input length exceeds available state entries (remaining capacity: 1398)")
        assertTrue(LlmManager.hasPrefillOverflowSignal(jni))
        // The boundary may receive it wrapped; the chain is walked there.
        assertTrue(LlmManager.hasPrefillOverflowSignal(
            IllegalStateException("text generation failed", jni)))
        // The second producer wording in the 0.21.0 source (executor
        // work-group sizing): the shared suffix anchors it, exactly as the
        // pre-1263 anchor already did (matching is not widened). Whether
        // this wording's trigger is input-length-dependent is UNVERIFIED;
        // if it is not, the halving remedy burns doomed generations on it,
        // a pre-existing remedy policy, not something this refactor chose.
        assertTrue(LlmManager.hasPrefillOverflowSignal(
            RuntimeException("Chosen prefill work group size exceeds available state entries (4).")))
        // Unrelated failures never classify, bare or wrapped.
        assertFalse(LlmManager.hasPrefillOverflowSignal(null))
        assertFalse(LlmManager.hasPrefillOverflowSignal(IllegalStateException("generation died")))
        assertFalse(LlmManager.hasPrefillOverflowSignal(
            IllegalStateException("wrapped", IllegalStateException("generation died"))))
    }

    @Test
    fun `the typed verdict classifies directly, through wrappers, and via suppressed`() {
        val typed = TranscriptionException.PrefillOverflow(IllegalStateException("jni"))
        assertTrue(LlmManager.hasPrefillOverflowSignal(typed))
        assertTrue(LlmManager.hasPrefillOverflowSignal(IllegalStateException("wrapper", typed)))
        // A wrapping layer may attach the real failure as suppressed (the
        // LlmManager cancellation path already uses addSuppressed).
        val carrier = IllegalStateException("generation failed")
        carrier.addSuppressed(typed)
        assertTrue(LlmManager.hasPrefillOverflowSignal(carrier))
    }

    @Test
    fun `a cyclic cause chain terminates instead of hanging`() {
        val a = IllegalStateException("a")
        val b = IllegalStateException("b", a)
        a.initCause(b)
        assertFalse(LlmManager.hasPrefillOverflowSignal(a))
    }

    @Test
    fun `the boundary wrap types a matching failure and preserves the original as cause`() {
        // The wiring contract generateUnderCeiling's failure exits ride:
        // a JNI-shaped failure becomes the typed verdict with the original
        // chained, an unrelated failure passes through untouched.
        val jni = RuntimeException(
            "Prefill input length exceeds available state entries (remaining capacity: 1398)")
        val typed = LlmManager.wrapGenerationFailure(jni)
        assertTrue(typed is TranscriptionException.PrefillOverflow)
        assertSame(jni, typed.cause)
        // The F4 channel: a NATIVE cancellation carrying the JNI failure in
        // its chain is typed too (the arbitrary-Throwable onError face).
        val nativeCancel = kotlinx.coroutines.CancellationException(
            "litertlm onError closed the channel", jni)
        assertTrue(
            LlmManager.wrapGenerationFailure(nativeCancel) is TranscriptionException.PrefillOverflow)
        val plain = IllegalStateException("generation died")
        assertSame(plain, LlmManager.wrapGenerationFailure(plain))
    }

    @Test
    fun `an overflow thrown out of createConversation surfaces typed through generateText`() {
        // The coordinator-review gap (2026-12-24): generateInFreshConversation's
        // own Exception catch covers what generateUnderCeiling THROWS past it
        // (createConversation failing before any send). Engine is final and
        // native-backed, so the throw is injected with mockk and the private
        // readiness state is seeded by reflection; the public generateText
        // path then proves the catch routes through the same boundary wrap
        // instead of returning the raw engine failure.
        val jni = RuntimeException(
            "Prefill input length exceeds available state entries (remaining capacity: 1398)")
        val engine = mockk<Engine>()
        every { engine.createConversation(any()) } throws jni
        val manager = LlmManager(
            managerScope = CoroutineScope(Dispatchers.Unconfined),
        )
        fun seed(name: String, value: Any?) {
            val field = LlmManager::class.java.getDeclaredField(name)
            field.isAccessible = true
            field.set(manager, value)
        }
        seed("litertEngine", engine)
        seed("currentBackend", LlmManager.Backend.LITERT_LM)
        seed("isInitialized", true)

        val outcome = runBlocking { manager.generateText("prompt") }

        val failure = outcome.exceptionOrNull()
        assertTrue(
            "expected PrefillOverflow, got $failure",
            failure is TranscriptionException.PrefillOverflow)
        assertSame(jni, failure!!.cause)
    }
}
