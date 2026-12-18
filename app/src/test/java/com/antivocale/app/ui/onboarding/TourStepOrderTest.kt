package com.antivocale.app.ui.onboarding

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1210: the reading-mode picker is the tour's LAST step. The order is
 * the lesson's narrative (model first, then sharing, then browsing, then
 * what happens when a result arrives), and MainScreen's overlay branch
 * special-cases the final step to render the picker card instead of the
 * text card, so a reordering silently changes which card the last step
 * shows. This pin makes that reordering a deliberate edit.
 */
class TourStepOrderTest {

    @Test
    fun `the reading-mode picker closes the tour`() {
        assertEquals(
            listOf(
                TourStep.Welcome,
                TourStep.ModelsTab,
                TourStep.HistoryTab,
                TourStep.BrowseFab,
                TourStep.ReadingMode,
            ),
            TourStep.entries.toList(),
        )
    }

    @Test
    fun `step keys are unique for the reveal routing`() {
        // The overlay renders BY THE REVEALED KEY (the cycle-back bug in the
        // TASK-1210 emulator trial), so a duplicated key would route two
        // steps' cards to one cutout.
        assertEquals(
            TourStep.entries.size,
            TourStep.entries.map { it.key }.toSet().size,
        )
    }
}
