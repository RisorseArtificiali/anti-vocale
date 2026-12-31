package com.antivocale.app.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import com.antivocale.app.R
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.entities.EntityType
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * TASK-1125 tranche 6: the chip's launch posture is fire-and-catch (the
 * TASK-1406 maintainer decision): the standard intent starts, and a launch
 * with NO handler answers the localized toast instead of crashing the row.
 * The failure arm drives a Context whose startActivity throws
 * [ActivityNotFoundException], the exact system answer to an implicit
 * intent no application resolves, so the test pins OUR handling, not a
 * Robolectric resolution artifact.
 */
@RunWith(RobolectricTestRunner::class)
class EntityActionLauncherTest {

    private fun phoneEntity() = ExtractedEntity.create(
        transcript = "335 1234567", start = 0, end = 11,
        type = EntityType.PHONE, normalizedValue = "3351234567",
    )!!

    @Test
    fun `a resolvable launch starts the standard intent and reports success`() {
        // Chips launch from the History tab's ACTIVITY context (LocalContext
        // inside the card); the application-context form would need
        // FLAG_ACTIVITY_NEW_TASK and would test a posture the app never has.
        val activity = org.robolectric.Robolectric
            .buildActivity(androidx.activity.ComponentActivity::class.java).setup().get()
        val context: Context = activity
        assertTrue(EntityActionLauncher.launch(context, phoneEntity()))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_DIAL, started.action)
        assertEquals(android.net.Uri.parse("tel:3351234567"), started.data)
    }

    @Test
    fun `a launch with no handler shows the localized toast and reports failure`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val throwing = object : ContextWrapper(base) {
            override fun startActivity(intent: android.content.Intent) {
                throw ActivityNotFoundException("no handler")
            }
        }
        assertFalse(EntityActionLauncher.launch(throwing, phoneEntity()))
        val expected = base.getString(R.string.entity_chips_no_app_toast)
        assertEquals(expected, org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

}
