package com.antivocale.app.ui.onboarding

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.util.RegisterComponentActivityRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1210 review: the picker card's offer/preselect contract is the
 * reading-mode gate's UI face. Below the bubble API floor the card must
 * offer exactly the two viable modes (a stored BUBBLE preselect degrades
 * through [ReadingMode.fromName], so it never renders as picked), and
 * Done must report the picked mode while Skip reports nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
class ReadingModeTourCardTest {

    @get:Rule(order = 0)
    val registerComponentActivityRule = RegisterComponentActivityRule()

    @get:Rule(order = 1)
    val compose = createComposeRule()

    @Test
    fun `below the bubble gate the picker offers two options and no bubble`() {
        compose.setContent {
            ReadingModeTourCard(
                preselected = ReadingMode.fromName("BUBBLE"),
                onDone = {},
                onSkip = {},
            )
        }
        compose.onNodeWithText("Open the app").assertExists()
        compose.onNodeWithText("Sheet over the current app").assertExists()
        compose.onNodeWithText("Floating bubble").assertDoesNotExist()
    }

    @Test
    fun `done reports the picked mode and skip reports nothing`() {
        var saved: ReadingMode? = null
        var skipped = false
        compose.setContent {
            ReadingModeTourCard(
                preselected = ReadingMode.NOTIFICATION,
                onDone = { saved = it },
                onSkip = { skipped = true },
            )
        }
        compose.onNodeWithText("Sheet over the current app").performClick()
        compose.onNodeWithText("Got it").performClick()
        compose.runOnIdle {
            assertEquals(ReadingMode.SHEET, saved)
            assertFalse(skipped)
        }
    }
}
