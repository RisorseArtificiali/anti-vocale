package com.antivocale.app.util

import android.content.ActivityNotFoundException
import android.content.Context
import com.antivocale.app.R
import com.antivocale.app.entities.EntityAction
import com.antivocale.app.entities.EntityActions
import com.antivocale.app.entities.ExtractedEntity

/**
 * TASK-1125 tranche 6: the chip's launch posture, the ONE place a chip
 * touches the activity manager. The mapping is [EntityActionIntents]; the
 * decision recorded on TASK-1406 (maintainer, 2026-12-31) is FIRE AND CATCH:
 * no resolvability pre-check, so no <queries> entries either and the
 * manifest stays untouched. The API 30+ package-visibility filtering does
 * not apply to an implicit startActivity (verified on the docs when the
 * intents slice shipped), so the launch reaches whichever handler exists;
 * when none does, the system throws [ActivityNotFoundException] and this
 * answers the localized failure toast instead of crashing the row.
 *
 * Deliberately NOT caught: SecurityException and everything else. A
 * security exception means the platform refused the launch on policy
 * grounds and a toast saying "no app" would lie; the brief scopes the
 * handling to the no-handler case alone.
 */
object EntityActionLauncher {

    /** True when a handler started; false after the localized no-app toast. */
    fun launch(context: Context, entity: ExtractedEntity): Boolean {
        val action: EntityAction = EntityActions.forEntity(entity)
        return try {
            context.startActivity(EntityActionIntents.toIntent(action))
            true
        } catch (_: ActivityNotFoundException) {
            // The app's ONE toast owner (edge-to-edge gravity; the debug
            // toast_read SPI op records the message for device trials).
            ToastCompat.show(context, R.string.entity_chips_no_app_toast)
            false
        }
    }
}
