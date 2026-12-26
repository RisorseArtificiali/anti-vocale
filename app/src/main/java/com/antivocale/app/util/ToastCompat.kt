package com.antivocale.app.util

import android.content.Context
import android.view.Gravity
import android.widget.Toast
import com.antivocale.app.BuildConfig

/**
 * Shows a [Toast] positioned above the navigation bar so it doesn't overlap
 * with gesture navigation in edge-to-edge mode.
 *
 * The one toast owner of the app (TASK-1159): every production toast rides
 * these overloads, which in debug builds also feed the process-local
 * recording the `toast_read` test-SPI op reads back.
 */
object ToastCompat {

    /**
     * TASK-1159: the last message shown, written only in debug builds
     * ([BuildConfig.DEBUG]; release never writes, the TestTags gating
     * convention). Process RAM, not persisted: a restart clears it. The
     * recorded value is the app-rendered message text (a localized string or
     * template), never transcription text; no toast in the app carries
     * transcription text.
     */
    @Volatile
    private var lastDebugMessage: CharSequence? = null

    /** The `toast_read` op's read side; debug-only recording, but readable
     *  from any build that links the (debug-only shipped) op engine. */
    internal fun lastShownMessage(): CharSequence? = lastDebugMessage

    /** JVM-suite isolation for the process-global recording above, the
     *  [com.antivocale.app.util.NativeKeepAlive.isTimerActiveForTest] family
     *  of internal suite affordances: the recording is process-wide and JVM
     *  tests share it, so each test starts from the nothing-recorded arm it
     *  must be able to prove. */
    internal fun clearLastShownMessageForTest() {
        lastDebugMessage = null
    }

    fun show(context: Context, message: CharSequence, duration: Int = Toast.LENGTH_SHORT) {
        if (BuildConfig.DEBUG) lastDebugMessage = message
        Toast.makeText(context, message, duration).apply {
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, navBarHeight(context))
            show()
        }
    }

    fun show(context: Context, resId: Int, duration: Int = Toast.LENGTH_SHORT) {
        // The resolved string, not the resource number: the readback answers
        // the text the user saw.
        if (BuildConfig.DEBUG) lastDebugMessage = context.getString(resId)
        Toast.makeText(context, resId, duration).apply {
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, navBarHeight(context))
            show()
        }
    }

    private fun navBarHeight(context: Context): Int {
        val resourceId = context.resources.getIdentifier("navigation_bar_height", "dimen", "android")
        return if (resourceId > 0) context.resources.getDimensionPixelSize(resourceId) else 0
    }
}
