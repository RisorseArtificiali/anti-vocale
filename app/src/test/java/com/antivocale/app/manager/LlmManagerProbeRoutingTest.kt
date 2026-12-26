package com.antivocale.app.manager

import android.content.Context
import android.content.pm.ApplicationInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * TASK-1164 slice 1: the LlmManager wiring of the structural header
 * probe. A speech2text container must land on the omni_runner exec
 * lane BEFORE any LiteRT engine work (the JVM could never load the
 * engine, so reaching the lane at all proves the probe routed first),
 * while an llm-shaped container must keep the engine path even when
 * the runner binary is present.
 *
 * The container below is hand-encoded in this file, independently of
 * LitertlmHeaderProbeTest's builder, so the two tests cannot share a
 * mirrored bug. Layout: prefix(32) + root table -> SectionMetadata ->
 * one SectionObject whose data_type byte is the test's parameter.
 */
class LlmManagerProbeRoutingTest {

    @get:Rule val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default)
    private val context = mockk<Context>(relaxed = true)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `a speech2text container routes to the exec lane before the engine`() = runBlocking {
        stubRunnerBinary(present = true)
        val manager = LlmManager(scope)
        val f = container(dataType = 11)

        val result = manager.initialize(context, f.absolutePath)

        assertTrue("expected the probe route, got: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(LlmManager.Backend.OMNI_RUNNER, manager.getCurrentBackend())
        assertEquals(f.absolutePath, manager.getModelPath())
        assertTrue(manager.isReadyFlow.value)
    }

    @Test
    fun `an llm-shaped container keeps the engine path with the runner present`() = runBlocking {
        stubRunnerBinary(present = true)
        val manager = LlmManager(scope)
        val f = container(dataType = 5) // LlmMetadataProto: the Gemma shape

        val result = manager.initialize(context, f.absolutePath)

        // The probe answers false, so the flow must reach the engine
        // step, which cannot load under the JVM: a failure, never the
        // runner lane.
        assertTrue(result.isFailure)
        assertNotEquals(LlmManager.Backend.OMNI_RUNNER, manager.getCurrentBackend())
    }

    @Test
    fun `a speech2text container without the runner binary does not route`() = runBlocking {
        // Relaxed mock: applicationInfo.nativeLibraryDir resolves
        // against an empty dir, so the binary is absent.
        val manager = LlmManager(scope)
        val f = container(dataType = 11)

        val result = manager.initialize(context, f.absolutePath)

        assertTrue(result.isFailure)
        assertNotEquals(LlmManager.Backend.OMNI_RUNNER, manager.getCurrentBackend())
    }

    private fun stubRunnerBinary(present: Boolean) {
        val dir = tmp.newFolder()
        if (present) {
            File(dir, "libomni_runner.so").writeBytes(byteArrayOf(1))
        }
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = dir.absolutePath
        }
    }

    /** A >=1MB .litertlm whose single section's data_type is [dataType]. */
    private fun container(dataType: Int): File {
        val f = tmp.newFile("cohere.litertlm")
        f.writeBytes(containerBytes(dataType) + ByteArray(1_500_000))
        return f
    }

    private fun containerBytes(dataType: Int): ByteArray {
        // The flatbuffer region (73 bytes), laid out by hand:
        //   0: u32 root uoffset -> root table at 12
        //   4: root vtable (size 8, table size 8, field 1 at +4)
        //  12: root table (soffset 8; field 1 slot at 16 -> 24)
        //  20: SectionMetadata vtable (size 6, field 0 at +4)
        //  24: SectionMetadata table (soffset 4; field 0 slot -> 32)
        //  32: objects vector (count 1; element slot at 36 -> 52)
        //  40: shared SectionObject vtable (data_type at table +20)
        //  52: SectionObject (soffset 12, begin 0..8, end 8..16, type at 72)
        val fb = ByteArray(73)
        le32(fb, 0, 12)
        fb[4] = 8; fb[6] = 8; fb[10] = 4
        le32(fb, 12, 8)
        le32(fb, 16, 8)
        fb[20] = 6; fb[22] = 8; fb[24] = 4
        le32(fb, 28, 4)
        le32(fb, 32, 1)
        le32(fb, 36, 16)
        fb[40] = 12; fb[42] = 24; fb[46] = 4; fb[48] = 12; fb[50] = 20
        le32(fb, 52, 12)
        le64(fb, 64, 1L shl 20)
        fb[72] = dataType.toByte()

        val out = ByteArray(32 + fb.size)
        "LITERTLM".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        out[8] = 1 // major
        out[12] = 9 // minor
        le64(out, 24, out.size.toLong())
        fb.copyInto(out, 32)
        return out
    }

    private fun le32(dst: ByteArray, at: Int, v: Long) {
        for (i in 0 until 4) {
            dst[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
        }
    }

    private fun le64(dst: ByteArray, at: Int, v: Long) {
        for (i in 0 until 8) {
            dst[at + i] = ((v shr (8 * i)) and 0xFF).toByte()
        }
    }
}
