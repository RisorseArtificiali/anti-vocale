package com.antivocale.app.transcription

import com.antivocale.app.data.PreferencesManager
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * TASK-1313: the whistle load lane. Unlike the sherpa lanes, an EXTERNAL
 * caller cancel does get folded here today: the inner catch(Throwable) that
 * arms the guarded reset RETHROWS the cancellation (the resource contract
 * is already correct), and the outer runCatching then swallows it into the
 * returned Result. The pinned contract: the cancellation propagates, and
 * the guarded reset still fired at the drain (no engine handle leaks past
 * a cancelled load).
 */
class WhistleBackendCancellationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        runCatching { unmockkObject(WhistleNative) }
    }

    @Test
    fun `a cancelled load propagates the cancellation and still arms the guarded reset`() = runBlocking {
        mockkObject(WhistleNative) {
            every { WhistleNative.available } returns true
            every { WhistleNative.reset() } just Runs
            val loadStarted = CountDownLatch(1)
            val releaseLoad = CountDownLatch(1)
            every { WhistleNative.loadFromFile(any()) } answers {
                // Blocks the IO thread exactly like the native 17MB load;
                // the caller's cancel cannot interrupt it, only park behind.
                loadStarted.countDown()
                releaseLoad.await()
                true
            }
            val cact = File(tmp.newFolder(), "model.cact").apply { writeBytes(ByteArray(32)) }
            val backend = WhistleBackend(
                CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                mockk<PreferencesManager>(relaxed = true))

            val probe = CancelProbe()
            launchCancelProbe(probe) {
                backend.initialize(
                    mockk(relaxed = true),
                    BackendConfig.WhistleConfig(cactPath = cact.absolutePath, language = "auto"))
            }
            assertTrue("the native load must have started", loadStarted.await(10, TimeUnit.SECONDS))
            probe.job.cancel()
            releaseLoad.countDown()
            probe.job.join()

            assertFalse("a cancelled load must not be answered with a failure",
                probe.answered.get())
            assertTrue("the cancelled load job must end cancelled", probe.job.isCancelled)
            assertTrue("the surfacing exception must be the cancellation",
                probe.completion.get() is CancellationException)
            // Resource pin: the rethrow must not skip the guarded reset the
            // inner catch armed; it fires once the load bracket drains.
            verify(timeout = 2_000) { WhistleNative.reset() }
        }
    }
}
