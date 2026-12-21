package com.antivocale.app.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * TASK-1219: the WhatsApp auto-copy default migration, as ONE lifecycle
 * test. Any single per-app toggle bulk-persists ALL four keys, so users who
 * changed any switch on an older build carry a stored auto_copy=true
 * captured from the old default; the migration clears the WhatsApp family's
 * stored key once so the new OFF default applies. The lifecycle is a single
 * method because the DataStore is one instance per test JVM: a second test
 * would see the migration marker already set and silently test nothing.
 */
@RunWith(RobolectricTestRunner::class)
class PerAppPreferencesWhatsAppAutoCopyMigrationTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun manager() = PerAppPreferencesManager(context)

    @Test
    fun `the whatsapp auto-copy default migration lifecycle`() = runTest {
        // Robolectric's DataStore file persists across gradle runs: reset the
        // marker so this run's migration actually executes.
        manager().debugResetMigrationMarker()
        // Old-build state: raw auto_copy=true keys (the old default,
        // captured by any per-app toggle), an explicit non-default sound,
        // and an unrelated app that also stored true.
        manager().debugSeedRawAutoCopy(PerAppPreferencesManager.WHATSAPP, true)
        manager().debugSeedRawAutoCopy(PerAppPreferencesManager.WHATSAPP_BUSINESS, true)
        manager().debugSeedRawAutoCopy("com.test.app", true)
        manager().updatePreferencesForPackage(PerAppPreferencesManager.WHATSAPP) {
            copy(notificationSound = "custom")
        }

        // Pre-condition: the stored true beats the new default before the
        // migration runs (this is the bug the migration exists to close).
        assertTrue(manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP).autoCopy)
        assertTrue(
            manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP_BUSINESS).autoCopy)

        manager().migrateWhatsAppAutoCopyDefaultToOff()

        // The WhatsApp family falls to the off default...
        assertFalse(
            "WhatsApp: the off default must apply after the migration",
            manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP).autoCopy)
        assertFalse(
            "Business inherits the family default after the migration",
            manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP_BUSINESS).autoCopy)
        // ...while every OTHER stored choice survives untouched.
        val wa = manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP)
        assertEquals("the explicit sound survives", "custom", wa.notificationSound)
        assertTrue("the share action survives", wa.showShareAction)
        assertTrue("the send-back survives", wa.quickShareBack)
        assertTrue(
            "other apps' stored choices are untouched",
            manager().getCurrentPreferences("com.test.app").autoCopy)

        // One-shot: a DELIBERATE post-migration enable survives re-runs.
        manager().updatePreferencesForPackage(PerAppPreferencesManager.WHATSAPP) {
            copy(autoCopy = true)
        }
        manager().migrateWhatsAppAutoCopyDefaultToOff()
        assertTrue(
            "a deliberate post-migration enable must survive re-runs",
            manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP).autoCopy)

        // Review round (code-review on 397424c1): Reset All clears the
        // store, and the migration marker must survive it, or the next cold
        // start re-runs the one-shot and deletes the user's deliberate
        // re-enable. clearAllPreferences re-writes the marker, so a
        // post-reset enable stays put across restarts.
        manager().clearAllPreferences()
        manager().updatePreferencesForPackage(PerAppPreferencesManager.WHATSAPP) {
            copy(autoCopy = true)
        }
        manager().migrateWhatsAppAutoCopyDefaultToOff()
        assertTrue(
            "a deliberate enable after Reset All must survive a restart",
            manager().getCurrentPreferences(PerAppPreferencesManager.WHATSAPP).autoCopy)
    }
}
