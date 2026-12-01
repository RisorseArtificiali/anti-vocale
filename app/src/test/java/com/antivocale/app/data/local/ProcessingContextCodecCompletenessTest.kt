package com.antivocale.app.data.local

import com.antivocale.app.transcription.ProcessingContext
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1084 follow-up, 2026-12-01: a mechanical completeness guard for
 * [ProcessingContextConverter.toJson]. Two fields (speakerResplit since
 * TASK-678, speakerPassStats 2026-12-01) shipped written into the context
 * but never serialized, and the hand-written round-trip test kept passing
 * because its fixture left them null. This test reflects over the data
 * class instead of trusting any hand-list: every primary-constructor
 * parameter must appear in toJson's output when set, so the NEXT field
 * with a silent-drop codec fails here, at the moment it is added.
 */
class ProcessingContextCodecCompletenessTest {

    /** One non-default value per parameter; refinementPhase is itself a
     *  ProcessingContext, exercised as a nested instance. */
    private fun fullySet() = ProcessingContext(
        decodePath = "pipeline",
        totalChunks = 1,
        failedChunks = 1,
        blankChunks = 1,
        retriedChunks = 1,
        speakerPassStats = "speakers=2",
        speakerResplit = "clean=1",
        repetitionSuspected = true,
        transcribedSeconds = 1.0,
        chunkCapSeconds = 60,
        availableRamBytes = 1L,
        vadRequested = true,
        backendId = "b",
        refinementPhase = ProcessingContext(decodePath = "refinement"),
        refinementSkipReason = "skip",
        refinementLoopMetrics = "m",
        refinementCleanMaxima = "c",
    )

    @Test
    fun `toJson emits every primary constructor parameter when set`() {
        val json = JSONObject(
            requireNotNull(ProcessingContextConverter.toJson(fullySet())) {
                "toJson returned null on a non-null context" })
        val missing = ProcessingContext::class.constructors.first().parameters
            .map { it.name }
            .filterNotNull()
            .filterNot { json.has(it) }
        assertTrue(
            "toJson silently drops fields (the speakerPassStats failure class): $missing",
            missing.isEmpty(),
        )
    }

    @Test
    fun `the fully-set fixture round-trips through fromJson`() {
        val back = requireNotNull(ProcessingContextConverter.fromJson(
            requireNotNull(ProcessingContextConverter.toJson(fullySet()))))
        assertTrue(
            "fromJson lost a serialized field (got $back)",
            back == fullySet(),
        )
    }
}
