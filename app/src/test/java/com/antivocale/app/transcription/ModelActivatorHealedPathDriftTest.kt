package com.antivocale.app.transcription

import com.antivocale.app.data.ExternalModelStore
import com.antivocale.app.data.FakePreferencesManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import android.content.Context

/**
 * TASK-1358 AC3: the explicit user choice is the drift flag's first clearer.
 * Every ModelActivator activation (and the llm deactivation) must clear the
 * flag for the entry it touches, so a heal that armed it before the user
 * re-decided can never stamp a row the user's own choice superseded. Pinned
 * against the FakePreferencesManager, the same fixture the demotion tests
 * use.
 */
class ModelActivatorHealedPathDriftTest {

    private val prefs = FakePreferencesManager()
    private val demoterPrefs = FakePreferencesManager()

    private val activator = ModelActivator(
        prefs,
        SilentModelDemoter(demoterPrefs),
        ExternalModelStore(FakePreferencesManager(), dirExists = { true }),
        BackendRegistry(mockk(relaxed = true), mockk(relaxed = true)),
    )

    private fun activationContext(): Context = mockk(relaxed = true)

    @Test
    fun `an explicit catalog activation clears the entry's drift flag`() = runTest {
        val modelDir = File(System.getProperty("java.io.tmpdir"), "av-1358-act-${System.nanoTime()}").apply { mkdirs() }
        modelDir.deleteOnExit()
        prefs.armHealedPathDrift(BuiltInBackendIds.WHISPER)

        val activated = activator.activateCatalog(
            activationContext(), BuiltInBackendIds.WHISPER,
            variantName = null, staleCatalogPath = null, preferredPath = modelDir.absolutePath)

        assertEquals(modelDir.absolutePath, activated)
        assertEquals(modelDir.absolutePath, prefs.sherpaModelPath(BuiltInBackendIds.WHISPER).first())
        assertTrue("the explicit choice must clear the drift flag",
            prefs.healedPathDrift.first().isEmpty())
    }

    @Test
    fun `an explicit llm activation clears the llm drift flag`() = runTest {
        val bundle = File(System.getProperty("java.io.tmpdir"), "av-1358-llm-${System.nanoTime()}.litertlm")
            .apply { writeBytes(ByteArray(16)); deleteOnExit() }
        prefs.armHealedPathDrift(LlmTranscriptionBackend.BACKEND_ID)

        activator.activateLlm(bundle)

        assertEquals(bundle.absolutePath, prefs.modelPath.first())
        assertTrue("the explicit choice must clear the drift flag",
            prefs.healedPathDrift.first().isEmpty())
    }

    @Test
    fun `the llm deactivation clears the llm drift flag`() = runTest {
        prefs.armHealedPathDrift(LlmTranscriptionBackend.BACKEND_ID)

        activator.deactivateLlm()

        assertTrue(prefs.modelPath.first().isNullOrEmpty())
        assertTrue("a deleted entry keeps no drift flag",
            prefs.healedPathDrift.first().isEmpty())
    }
}
