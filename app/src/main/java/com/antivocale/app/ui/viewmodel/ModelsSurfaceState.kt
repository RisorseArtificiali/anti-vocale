package com.antivocale.app.ui.viewmodel

import kotlinx.coroutines.flow.MutableStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * TASK-1159: the Models tab's process-lifetime UI surface state, the one
 * place both the tab and the debug SPI read it from.
 *
 * Born as the single owner of the device-fit suggestion chip's selection:
 * the value used to be composable-local rememberSaveable, unreachable from
 * the SPI's receiver (an activity-scoped HiltViewModel is not
 * receiver-injectable), so a readback (op=models_state) would have needed a
 * parallel mirror state, which the slice's dispatch forbids. The tab's
 * ViewModel exposes this holder's flow; the receiver injects the same
 * holder and hands the ops engine a read lambda: one storage, two readers.
 *
 * Deliberately NOT persisted: the chip is the session-scoped advisory
 * TASK-1021 pinned (default OFF, never a pre-emptive limit). The one
 * behavior change versus the rememberSaveable form: a process death resets
 * the selection to the default instead of restoring it; in-session it now
 * also survives ViewModel recreation.
 */
@Singleton
class ModelsSurfaceState @Inject constructor() {
    /** The suggestion filter's on/off; false is the "Tutti i modelli" chip. */
    val fitFilterOn = MutableStateFlow(false)
}
