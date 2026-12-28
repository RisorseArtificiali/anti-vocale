package com.antivocale.app.ui.onboarding

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * TASK-1315: the welcome tour's step state, hoisted here from MainScreen's
 * composable-local `remember` so the debug SPI can read and advance it
 * (the maintainer decision 2026-12-27 that reopened TASK-1159's slice E
 * reduction). A process-wide holder whose single MutableStateFlow IS the
 * same state MainScreen renders: nothing about the tour's user-facing
 * behaviour changes, release included (the holder is inert state, no
 * debug gate needed, and the tour logic stays in MainScreen).
 *
 * MainScreen keeps finishTour (the onboarding write and the AC#3
 * arrival-dismissal stay where they are); it only reads and writes this
 * flow instead of a local `remember`.
 */
internal object TourStepState {

    /** null = the tour is not showing (finished or never armed). */
    val step = MutableStateFlow<TourStep?>(null)

    /** The JVM tests' cleanup (process-global state). */
    fun resetForTest() {
        step.value = null
    }
}
