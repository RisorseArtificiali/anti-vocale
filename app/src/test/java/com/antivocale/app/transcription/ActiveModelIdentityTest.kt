package com.antivocale.app.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * TASK-1179 trial round: the display-identity derivation that lets the
 * Cohere Use button flip. The load lane is NOT under test here (the
 * orchestrator's laneEquivalent seam owns it); these pins hold the
 * (backendId, modelPath) -> Models-tab identity mapping.
 */
class ActiveModelIdentityTest {

    @Before
    fun seedCatalog() {
        seedCatalogForTest()
    }

    @Test
    fun `a cohere bundle path maps to the cohere entry and its variant`() {
        // The nested layout useGemmaVariant writes.
        val nested = ActiveModelIdentity.forModelsTab(
            LlmTranscriptionBackend.BACKEND_ID,
            "/data/user/0/com.antivocale.app/files/cohere-transcribe/" +
                "cohere-transcribe-nano-it/cohere-transcribe-2.0-nano_it_int8.litertlm",
        )
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, nested.backendId)
        assertEquals("nano-it", nested.cohere?.variantName)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, nested.cohere?.entry?.id)
        // The flat legacy layout resolves by the unique bundle file name.
        val flat = ActiveModelIdentity.forModelsTab(
            LlmTranscriptionBackend.BACKEND_ID,
            "/data/user/0/com.antivocale.app/files/cohere-transcribe/" +
                "cohere-transcribe-2.0-nano_de_int8.litertlm",
        )
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, flat.backendId)
        assertEquals("nano-de", flat.cohere?.variantName)
        assertEquals(BuiltInBackendIds.COHERE_TRANSCRIBE, flat.cohere?.entry?.id)
    }

    @Test
    fun `a gemma litertlm path keeps the llm identity`() {
        val identity = ActiveModelIdentity.forModelsTab(
            LlmTranscriptionBackend.BACKEND_ID,
            "/data/user/0/com.antivocale.app/files/models/gemma-4-e2b/gemma-4-E2B-it.litertlm",
        )
        assertEquals(LlmTranscriptionBackend.BACKEND_ID, identity.backendId)
        assertNull(identity.cohere)
    }

    @Test
    fun `sherpa catalog and external paths pass through unchanged`() {
        assertEquals(
            "sherpa-onnx",
            ActiveModelIdentity.forModelsTab(
                "sherpa-onnx",
                "/data/user/0/com.antivocale.app/files/parakeet-tdt-0.6b-v3-int8/encoder.int8.onnx",
            ).backendId,
        )
        assertEquals(
            "external:abc",
            ActiveModelIdentity.forModelsTab("external:abc", null).backendId,
        )
        assertEquals(
            "whisper",
            ActiveModelIdentity.forModelsTab("whisper", null).backendId,
        )
    }

    @Test
    fun `an undeclared bundle inside the cohere tree stays on the raw id`() {
        // Defensive: a hand-copied bundle that matches no declared variant
        // must not guess; the tab shows the raw llm identity.
        val identity = ActiveModelIdentity.forModelsTab(
            LlmTranscriptionBackend.BACKEND_ID,
            "/data/user/0/com.antivocale.app/files/cohere-transcribe/mystery.litertlm",
        )
        assertEquals(LlmTranscriptionBackend.BACKEND_ID, identity.backendId)
        assertNull(identity.cohere)
    }

    @Test
    fun `an llm backend with a blank path passes through`() {
        val identity = ActiveModelIdentity.forModelsTab(LlmTranscriptionBackend.BACKEND_ID, " ")
        assertEquals(LlmTranscriptionBackend.BACKEND_ID, identity.backendId)
        assertNull(identity.cohere)
    }
}
