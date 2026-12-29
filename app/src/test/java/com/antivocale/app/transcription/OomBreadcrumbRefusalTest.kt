package com.antivocale.app.transcription

import com.antivocale.app.transcription.OomBreadcrumb.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1364: pins the refusal half of the OOM breadcrumb. A memory-protection
 * refusal (InsufficientMemory carrying WHICH gate refused and the required
 * figure that was compared) and a real OutOfMemoryError must reach Crashlytics
 * as DISTINCT carrier types, and the persisted line gains two closed tokens
 * (gate=, required=) without widening the scrub surface: an enum token and a
 * number, never file names or free text.
 */
class OomBreadcrumbRefusalTest {

    private val mb = 1024L * 1024L

    private fun snapshot(
        errorClass: String = "InsufficientMemory",
        refusalGate: MemoryRefusalGate? = null,
        requiredBytes: Long? = null,
        requestBackendId: String? = "sherpa-onnx",
    ) = Snapshot(
        errorClass = errorClass,
        residentEngines = emptyList(),
        freeRamBytes = 1137L * mb,
        totalRamBytes = 3677L * mb,
        requestBackendId = requestBackendId,
        audioDurationSeconds = 112.0,
        vadEnabled = false,
        refusalGate = refusalGate,
        requiredBytes = requiredBytes,
    )

    @Test
    fun `the load pre-flight refusal names its gate and the compared required figure`() {
        val line = OomBreadcrumb.build(
            snapshot(refusalGate = MemoryRefusalGate.LOAD_PREFLIGHT, requiredBytes = 1234L * mb))
        assertTrue(line, line.contains(" gate=load-preflight"))
        assertTrue(line, line.contains(" required=1234MB"))
        // The request-backend token keeps its own name: no collision with the figure.
        assertTrue(line, line.contains(" req=sherpa-onnx"))
    }

    @Test
    fun `the post-load decode bar refusal names its own gate`() {
        val line = OomBreadcrumb.build(
            snapshot(refusalGate = MemoryRefusalGate.DECODE_BAR, requiredBytes = 3056L * mb))
        assertTrue(line, line.contains(" gate=decode-bar"))
        assertTrue(line, line.contains(" required=3056MB"))
    }

    @Test
    fun `a real OOM carries no gate and no required figure`() {
        val line = OomBreadcrumb.build(snapshot(errorClass = "OutOfMemoryError"))
        assertFalse(line, line.contains("gate="))
        assertFalse(line, line.contains("required="))
        assertTrue(line, line.startsWith("oom error=OutOfMemoryError"))
    }

    @Test
    fun `the minimal-line shape survives an exhausted heap with both tokens`() {
        val line = OomBreadcrumb.build(
            Snapshot(
                errorClass = "InsufficientMemory",
                residentEngines = emptyList(),
                freeRamBytes = null,
                totalRamBytes = null,
                requestBackendId = null,
                audioDurationSeconds = null,
                vadEnabled = null,
                refusalGate = MemoryRefusalGate.LOAD_PREFLIGHT,
                requiredBytes = 1234L * mb,
            ))
        assertTrue(line, line.contains("ram=unknown"))
        assertTrue(line, line.contains("gate=load-preflight"))
        assertTrue(line, line.contains("required=1234MB"))
    }

    @Test
    fun `a refusal and a real OOM ride distinct carriers`() {
        val refusal = TranscriptionException.InsufficientMemory(
            "detail", refusalGate = MemoryRefusalGate.DECODE_BAR, requiredBytes = 100L * mb)
        val wrap = TranscriptionException.InsufficientMemory("detail")
        val oom = OutOfMemoryError()

        val refusalCarrier = OomBreadcrumbRecorder.telemetryCarrier(refusal, "line")
        val wrapCarrier = OomBreadcrumbRecorder.telemetryCarrier(wrap, "line")
        val oomCarrier = OomBreadcrumbRecorder.telemetryCarrier(oom, "line")

        assertTrue(refusalCarrier is OomBreadcrumbRecorder.MemoryProtectionRefusal)
        assertEquals("Memory protection refusal: line", refusalCarrier.message)
        assertTrue(wrapCarrier is OomBreadcrumbRecorder.OomBreadcrumbReport)
        assertTrue(oomCarrier is OomBreadcrumbRecorder.OomBreadcrumbReport)
        assertEquals(
            2,
            listOf(refusalCarrier, wrapCarrier, oomCarrier).map { it.javaClass }.distinct().size,
        )
    }

    @Test
    fun `only OOMs and gated refusals are breadcrumb-worthy`() {
        val refusal = TranscriptionException.InsufficientMemory(
            "detail", refusalGate = MemoryRefusalGate.LOAD_PREFLIGHT, requiredBytes = 1L)
        val wrap = TranscriptionException.InsufficientMemory("detail")

        assertTrue(isMemoryBreadcrumbFailure(OutOfMemoryError()))
        assertTrue(isMemoryBreadcrumbFailure(refusal))
        // The post-OOM wrap already had its real record at the catch site.
        assertFalse(isMemoryBreadcrumbFailure(wrap))
        assertFalse(isMemoryBreadcrumbFailure(IllegalStateException("unrelated")))
    }
}
