package com.antivocale.app.ui.tabs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-882 pins: the POST_NOTIFICATIONS recovery hint's whole decision is
 * [showNotificationGrantHint], and the three-state contract is pinned here
 * rather than read out of the composable: granted never shows the hint
 * (the majority case must stay invisible), denied shows it only where the
 * permission exists at all (API 33+; below it POST_NOTIFICATIONS is not a
 * thing and notifications are implicitly granted, so the hint must never
 * render on old devices), and the API boundary is exactly TIRAMISU.
 */
class NotificationGrantHintGateTest {

    @Test
    fun `granted never shows the hint`() {
        assertFalse(showNotificationGrantHint(33, postNotificationsGranted = true))
        assertFalse(showNotificationGrantHint(34, postNotificationsGranted = true))
        assertFalse(showNotificationGrantHint(35, postNotificationsGranted = true))
    }

    @Test
    fun `denied shows the hint on API 33 and above`() {
        assertTrue(showNotificationGrantHint(33, postNotificationsGranted = false))
        assertTrue(showNotificationGrantHint(34, postNotificationsGranted = false))
    }

    @Test
    fun `denied never shows the hint below API 33`() {
        assertFalse(showNotificationGrantHint(31, postNotificationsGranted = false))
        assertFalse(showNotificationGrantHint(32, postNotificationsGranted = false))
    }

    @Test
    fun `the boundary is exactly TIRAMISU`() {
        val tiramisu = android.os.Build.VERSION_CODES.TIRAMISU
        assertTrue("denied on TIRAMISU itself must show the hint",
            showNotificationGrantHint(tiramisu, postNotificationsGranted = false))
        assertFalse("denied one API below TIRAMISU must not",
            showNotificationGrantHint(tiramisu - 1, postNotificationsGranted = false))
    }
}
