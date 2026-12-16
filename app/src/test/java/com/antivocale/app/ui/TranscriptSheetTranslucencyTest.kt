package com.antivocale.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1207: the sheet's translucency is EXPLICIT (ColorOS renders OEM
 * defaults opaque). These tests pin the alpha values so a regression to
 * fully-opaque (1.0f) or fully-transparent (0.0f) fails the suite.
 */
class TranscriptSheetTranslucencyTest {

    @Test
    fun `container alpha is translucent, not opaque`() {
        assertTrue("container must be < 1.0 (opaque)", SHEET_CONTAINER_ALPHA < 1.0f)
        assertTrue("container must be > 0.8 (readable)", SHEET_CONTAINER_ALPHA > 0.8f)
    }

    @Test
    fun `scrim alpha darkens without blocking`() {
        assertTrue("scrim must be < 0.5 (not a wall)", SHEET_SCRIM_ALPHA < 0.5f)
        assertTrue("scrim must be > 0.1 (visible dimming)", SHEET_SCRIM_ALPHA > 0.1f)
    }

    @Test
    fun `exact pinned values`() {
        assertEquals(0.92f, SHEET_CONTAINER_ALPHA)
        assertEquals(0.3f, SHEET_SCRIM_ALPHA)
    }
}
