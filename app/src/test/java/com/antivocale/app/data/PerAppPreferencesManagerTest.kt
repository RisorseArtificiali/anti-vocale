package com.antivocale.app.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import junit.framework.TestCase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.coroutines.runBlocking

/**
 * Unit tests for PerAppPreferencesManager.
 *
 * Tests preference storage, retrieval, and updates using a test DataStore.
 * Uses Robolectric to provide Android Context for DataStore file access.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PerAppPreferencesManagerTest {

    private lateinit var context: Context
    private lateinit var manager: PerAppPreferencesManager

    @Before
    fun setup() = runBlocking {
        context = ApplicationProvider.getApplicationContext()
        manager = PerAppPreferencesManager(context)
        manager.clearAllPreferences()
    }

    @Test
    fun testDefaultPreferencesForWhatsApp() = runTest {
        val prefs = manager.getCurrentPreferences(PerAppPreferencesManager.WHATSAPP)

        // TASK-1219: auto-copy is off by default; the per-app default must
        // not silently defeat the global toggle.
        assertFalse("WhatsApp must not auto-copy by default", prefs.autoCopy)
        assertTrue("WhatsApp should show share action", prefs.showShareAction)
        assertTrue("WhatsApp should have quick share back enabled", prefs.quickShareBack)
        assertEquals("default", prefs.notificationSound)
    }

    @Test
    fun testDefaultPreferencesForWhatsAppBusiness() = runTest {
        // Review F1 pin: the Business package must inherit the WhatsApp
        // defaults family (one-tap send-back), not the generic defaults;
        // the dispatch and the KnownApp table must agree. TASK-1219:
        // auto-copy inherits the family default too (off).
        val prefs = manager.getCurrentPreferences(PerAppPreferencesManager.WHATSAPP_BUSINESS)
        assertFalse("WhatsApp Business must not auto-copy by default", prefs.autoCopy)
        assertTrue("WhatsApp Business should show share action", prefs.showShareAction)
        assertTrue("WhatsApp Business should have quick share back", prefs.quickShareBack)
    }

    @Test
    fun testDefaultPreferencesForTelegram() = runTest {
        val prefs = manager.getCurrentPreferences(PerAppPreferencesManager.TELEGRAM)

        // Telegram should have auto-copy disabled by default
        assertFalse("Telegram should not auto-copy", prefs.autoCopy)
        assertTrue("Telegram should show share action", prefs.showShareAction)
        assertTrue("Telegram should have quick share back enabled", prefs.quickShareBack)
        assertEquals("default", prefs.notificationSound)
    }

    @Test
    fun testDefaultPreferencesForUnknownApp() = runTest {
        val prefs = manager.getCurrentPreferences("com.unknown.app")

        // Unknown apps should have conservative defaults
        assertFalse("Unknown app should not auto-copy", prefs.autoCopy)
        assertTrue("Unknown app should show share action", prefs.showShareAction)
        assertFalse("Unknown app should not have quick share back enabled", prefs.quickShareBack)
        assertEquals("default", prefs.notificationSound)
    }

    @Test
    fun testUpdatePreferencesForPackage() = runTest {
        // Update WhatsApp preferences to disable auto-copy
        manager.updatePreferencesForPackage(PerAppPreferencesManager.WHATSAPP) {
            copy(autoCopy = false)
        }

        val updated = manager.getCurrentPreferences(PerAppPreferencesManager.WHATSAPP)

        assertFalse("Auto-copy should be disabled", updated.autoCopy)
        assertTrue("Share action should still be enabled", updated.showShareAction)
    }

    @Test
    fun testPreferencesPersistAcrossReads() = runTest {
        // Set a preference
        manager.updatePreferencesForPackage("com.test.app") {
            copy(autoCopy = true, showShareAction = false, notificationSound = "custom_sound")
        }

        // Read it back
        val firstRead = manager.getCurrentPreferences("com.test.app")

        // Read again to verify persistence
        val secondRead = manager.getCurrentPreferences("com.test.app")

        assertEquals("Preferences should persist", firstRead, secondRead)
        assertTrue("Auto-copy should be true", firstRead.autoCopy)
        assertFalse("Share action should be false", firstRead.showShareAction)
        assertEquals("custom_sound", firstRead.notificationSound)
    }

    @Test
    fun testPreferencesFlowEmitsOnChanges() = runTest {
        // Get the flow
        val flow = manager.getPreferencesForPackage("com.flow.test")

        // Get initial value
        val initial = flow.first()
        assertFalse("Initial auto-copy should be false", initial.autoCopy)

        // Update preference
        manager.updatePreferencesForPackage("com.flow.test") {
            copy(autoCopy = true)
        }

        // Collect updated value
        val updated = flow.first()
        assertTrue("Updated auto-copy should be true", updated.autoCopy)
    }

    @Test
    fun testClearPreferencesForPackage() = runTest {
        // Set preferences
        manager.updatePreferencesForPackage("com.clear.test") {
            copy(autoCopy = true, showShareAction = false, notificationSound = "test_sound")
        }

        // Verify they're set
        val beforeClear = manager.getCurrentPreferences("com.clear.test")
        assertTrue("Auto-copy should be set before clear", beforeClear.autoCopy)

        // Clear preferences
        manager.clearPreferencesForPackage("com.clear.test")

        // Verify they're reset to defaults
        val afterClear = manager.getCurrentPreferences("com.clear.test")
        assertFalse("Auto-copy should be default after clear", afterClear.autoCopy)
    }

    @Test
    fun testMultipleAppsIndependentPreferences() = runTest {
        // Set different preferences for two apps
        manager.updatePreferencesForPackage("com.app1") {
            copy(autoCopy = true)
        }

        manager.updatePreferencesForPackage("com.app2") {
            copy(autoCopy = false)
        }

        // Verify they're independent (get them in sequence within same coroutine)
        val app1Prefs = manager.getCurrentPreferences("com.app1")
        val app2Prefs = manager.getCurrentPreferences("com.app2")

        assertTrue("App1 should auto-copy", app1Prefs.autoCopy)
        assertFalse("App2 should not auto-copy", app2Prefs.autoCopy)
    }

    @Test
    fun testQuickShareBackDefaultForWhatsApp() = runTest {
        val prefs = manager.getCurrentPreferences(PerAppPreferencesManager.WHATSAPP)
        assertTrue("WhatsApp should have quick share back enabled by default", prefs.quickShareBack)
    }

    @Test
    fun testQuickShareBackDefaultForTelegram() = runTest {
        val prefs = manager.getCurrentPreferences(PerAppPreferencesManager.TELEGRAM)
        assertTrue("Telegram should have quick share back enabled by default", prefs.quickShareBack)
    }

    @Test
    fun testQuickShareBackDefaultForUnknownApp() = runTest {
        val prefs = manager.getCurrentPreferences("com.unknown.app")
        assertFalse("Unknown app should have quick share back disabled by default", prefs.quickShareBack)
    }

    @Test
    fun testUpdateQuickShareBackPreference() = runTest {
        // Disable quick share back for WhatsApp
        manager.updatePreferencesForPackage(PerAppPreferencesManager.WHATSAPP) {
            copy(quickShareBack = false)
        }

        val updated = manager.getCurrentPreferences(PerAppPreferencesManager.WHATSAPP)
        assertFalse("Quick share back should be disabled", updated.quickShareBack)
        // Other preferences should remain unchanged (TASK-1219: the WhatsApp
        // auto-copy default is off)
        assertFalse("Auto-copy default stays off", updated.autoCopy)
    }

    @Test
    fun testQuickShareBackPersistsAcrossReads() = runTest {
        // Enable quick share back for an unknown app
        manager.updatePreferencesForPackage("com.test.app") {
            copy(quickShareBack = true)
        }

        val firstRead = manager.getCurrentPreferences("com.test.app")
        val secondRead = manager.getCurrentPreferences("com.test.app")

        assertEquals("Quick share back should persist", firstRead.quickShareBack, secondRead.quickShareBack)
        assertTrue("Quick share back should be true", firstRead.quickShareBack)
    }

    @Test
    fun testQuickShareBackFlowEmitsOnChanges() = runTest {
        val flow = manager.getPreferencesForPackage("com.flow.test")

        val initial = flow.first()
        assertFalse("Initial quick share back should be false", initial.quickShareBack)

        manager.updatePreferencesForPackage("com.flow.test") {
            copy(quickShareBack = true)
        }

        val updated = flow.first()
        assertTrue("Updated quick share back should be true", updated.quickShareBack)
    }

    @Test
    fun testQuickShareBackClearedWithPreferences() = runTest {
        // Set quick share back to true
        manager.updatePreferencesForPackage("com.clear.test") {
            copy(quickShareBack = true)
        }

        val beforeClear = manager.getCurrentPreferences("com.clear.test")
        assertTrue("Quick share back should be set before clear", beforeClear.quickShareBack)

        manager.clearPreferencesForPackage("com.clear.test")

        val afterClear = manager.getCurrentPreferences("com.clear.test")
        assertFalse("Quick share back should be default after clear", afterClear.quickShareBack)
    }

    // --- Onboarding tests ---

    @Test
    fun testOnboardingDefaultsToUnseen() = runTest {
        assertFalse(
            "Onboarding should default to unseen for a fresh DataStore",
            manager.hasSeenOnboarding.first()
        )
    }

    @Test
    fun testMarkOnboardingSeen() = runTest {
        manager.markOnboardingSeen()

        assertTrue(
            "Onboarding should be seen after marking it",
            manager.hasSeenOnboarding.first()
        )
    }

    @Test
    fun testOnboardingPersistsAcrossReads() = runTest {
        manager.markOnboardingSeen()

        val firstRead = manager.hasSeenOnboarding.first()
        val secondRead = manager.hasSeenOnboarding.first()

        assertTrue("First read should return true", firstRead)
        assertTrue("Second read should also return true", secondRead)
    }

    @Test
    fun testOnboardingSurvivesClearAllPreferences() = runTest {
        manager.markOnboardingSeen()
        assertTrue("Onboarding should be seen before clear", manager.hasSeenOnboarding.first())

        manager.clearAllPreferences()

        assertFalse(
            "Onboarding flag should be cleared after clearAllPreferences",
            manager.hasSeenOnboarding.first()
        )
    }

    // ---- GH #192 (TASK-1050): the manually added list persists ----

    @Test
    fun testManualPackagesPersistAndDeduplicate() = runTest {
        manager.addManualPackage("com.example.app")
        manager.addManualPackage("com.example.app")
        manager.addManualPackage("org.other.app")

        val stored = manager.manualPackages.first()
        assertEquals(
            "The manual set persists and a repeated add does not duplicate",
            setOf("com.example.app", "org.other.app"), stored)
    }

    @Test
    fun testClearPreferencesForPackageDropsAManualEntry() = runTest {
        manager.addManualPackage("com.example.app")
        manager.updatePreferencesForPackage("com.example.app") { copy(autoCopy = true) }

        manager.clearPreferencesForPackage("com.example.app")

        assertTrue(
            "A reset on a manually added app drops its manual entry (GH #192)",
            manager.manualPackages.first().isEmpty())
        assertFalse(
            "And its preferences are gone too",
            manager.getCurrentPreferences("com.example.app").autoCopy)
    }

    @Test
    fun testClearAllPreferencesEmptiesTheManualSet() = runTest {
        manager.addManualPackage("com.example.app")

        manager.clearAllPreferences()

        assertTrue(
            "clearAllPreferences wipes the manual list",
            manager.manualPackages.first().isEmpty())
    }

}
