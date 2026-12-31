package com.antivocale.app.ui.tabs

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.R
import com.antivocale.app.entities.EntityChipFormatter
import com.antivocale.app.entities.EntityType
import com.antivocale.app.entities.ExtractedEntity
import com.antivocale.app.ui.TestTags
import com.antivocale.app.ui.viewmodel.LogEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * TASK-1125 tranche 6: the History row's entity chips, variant A (the
 * TASK-1403 decision). The rendered arms: three chips and the "+N" reveal
 * (the criterion's cap), the reveal showing the rest in place, the a11y
 * verb contract on a chip, and the no-handler launch answering the
 * localized toast. The gate pins ([showsEntityChips]) carry the
 * toggle-off arm: OFF is false BEFORE the extraction lane, so the branch,
 * its lane call and its chips never compose.
 *
 * NATIVE graphics (tranche 6b): the long-label pin reads the chip's REAL
 * text layout through the semantics action Compose installs on every Text;
 * under Robolectric's default LEGACY mode the shadowed layout reports one
 * line for everything, which would make that pin vacuous.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HistoryEntityChipsRowTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val zone = ZoneId.systemDefault()

    private fun dateEntity(hour: Int) = ExtractedEntity.create(
        transcript = "copertura", start = 0, end = 9,
        type = EntityType.DATE_TIME,
        dateTime = com.antivocale.app.entities.ResolvedDateTime(
            ZonedDateTime.of(2027, 1, 1, hour, 0, 0, 0, zone).toInstant().toEpochMilli(),
            null, hasExplicitTime = true,
        ),
    )!!

    private fun phoneEntity(suffix: String) = ExtractedEntity.create(
        transcript = "335 123456$suffix", start = 0, end = 11,
        type = EntityType.PHONE, normalizedValue = "335123456$suffix",
    )!!

    private fun entry(taskId: String = "t1", status: LogEntry.Status = LogEntry.Status.SUCCESS) =
        LogEntry(taskId = taskId, type = LogEntry.Type.AUDIO, status = status, timestamp = 0L, result = "x")

    private fun fiveEntities() = listOf(
        dateEntity(9), dateEntity(10), dateEntity(11),
        phoneEntity("7"), phoneEntity("8"),
    )

    @Test
    fun `five entities render three chips and the more chip`() {
        composeRule.setContent {
            EntityChipsRow(
                log = entry(),
                entityChipsOf = { _, _ -> fiveEntities() },
                speakerAnnotated = null,
                context = ApplicationProvider.getApplicationContext(),
            )
        }
        for (index in 0..2) {
            composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", index)).assertIsDisplayed()
        }
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 3)).assertIsDisplayed()
    }

    @Test
    fun `tapping the more chip reveals the remaining chips in place`() {
        composeRule.setContent {
            EntityChipsRow(
                log = entry(),
                entityChipsOf = { _, _ -> fiveEntities() },
                speakerAnnotated = null,
                context = ApplicationProvider.getApplicationContext(),
            )
        }
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 3)).performClick()
        composeRule.waitForIdle()
        // The fourth visible chip is now a real entity chip, and no +N chip
        // remains (the indices shifted by the reveal).
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 3)).assertIsDisplayed()
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 5)).assertDoesNotExist()
    }

    @Test
    fun `a chip's description carries the action verb with the label`() {
        val entity = dateEntity(17)
        val expectedLabel = EntityChipFormatter.label(entity, zone, Locale.getDefault())
        composeRule.setContent {
            EntityChipsRow(
                log = entry(),
                entityChipsOf = { _, _ -> listOf(entity) },
                speakerAnnotated = null,
                context = ApplicationProvider.getApplicationContext(),
            )
        }
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 0))
            .assertIsDisplayed()
        val node = composeRule.onAllNodesWithTag(TestTags.historyEntityChip("t1", 0))[0]
        val expected = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.entity_chips_calendar_a11y, expectedLabel)
        // The semantics merge under the button: assert through the tag's node.
        assertTrue(
            node.fetchSemanticsNode().config.getOrNull(
                SemanticsProperties.ContentDescription
            )?.contains(expected) == true,
        )
    }

    @Test
    fun `a launch with no handler shows the localized toast`() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val throwing = object : ContextWrapper(base) {
            override fun startActivity(intent: android.content.Intent) {
                throw ActivityNotFoundException("no handler")
            }
        }
        composeRule.setContent {
            EntityChipsRow(
                log = entry(),
                entityChipsOf = { _, _ -> listOf(phoneEntity("7")) },
                speakerAnnotated = null,
                context = throwing,
            )
        }
        composeRule.onNodeWithTag(TestTags.historyEntityChip("t1", 0)).performClick()
        assertEquals(
            base.getString(R.string.entity_chips_no_app_toast),
            ShadowToast.getTextOfLatestToast(),
        )
    }

    @Test
    fun `a long link renders one line while its description stays full`() {
        // Tranche 6b defect D: a resolved URL wider than the card used to
        // wrap inside the 28dp chip and render cut in half. In a narrow box
        // the URL chip's text stays ONE line (the same height as a short
        // chip's text), while the spoken description keeps the whole URL.
        val url = "https://www.example.org/very/long/path/with/many/segments/that/never/fits/one/chip"
        val urlEntity = ExtractedEntity.create(
            transcript = url, start = 0, end = url.length,
            type = EntityType.URL, normalizedValue = url,
        )!!
        composeRule.setContent {
            Box(modifier = Modifier.width(240.dp)) {
                EntityChipsRow(
                    log = entry(),
                    entityChipsOf = { _, _ -> listOf(phoneEntity("7"), urlEntity) },
                    speakerAnnotated = null,
                    context = ApplicationProvider.getApplicationContext(),
                )
            }
        }
        composeRule.waitForIdle()
        // One line: under Robolectric's NATIVE graphics the semantics action
        // reports the REAL layout, and the same URL that wraps over three
        // lines inside the 28dp chip without the clamp (the emulator defect)
        // lays out one line with the fix.
        assertEquals(1, lineCountOf(url))
        val node = composeRule.onAllNodesWithTag(TestTags.historyEntityChip("t1", 1))[0]
        val expected = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.entity_chips_url_a11y, url)
        assertTrue(
            node.fetchSemanticsNode().config.getOrNull(
                SemanticsProperties.ContentDescription
            )?.contains(expected) == true,
        )
    }

    /** The REAL text layout of one text node, reported by the semantics action Compose installs on every Text. */
    private fun lineCountOf(text: String): Int {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(results)
        return requireNotNull(results.firstOrNull()) { "the text node reports its layout" }.lineCount
    }

    @Test
    fun `the gate is false when the master switch is off`() {
        // OFF means false BEFORE the extraction lane: the branch never
        // composes, the lane never runs, no chip renders.
        assertFalse(showsEntityChips(entityChipsEnabled = false, log = entry()))
    }

    @Test
    fun `the gate is true only for a delivered row with the switch on`() {
        assertTrue(showsEntityChips(entityChipsEnabled = true, log = entry()))
        assertFalse(showsEntityChips(entityChipsEnabled = true, log = entry(status = LogEntry.Status.ERROR)))
        assertFalse(showsEntityChips(entityChipsEnabled = true, log = entry(status = LogEntry.Status.PROCESSING)))
    }
}
