package com.antivocale.app.ui.viewmodel

import com.antivocale.app.ui.components.RevisionNoticeUi
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * TASK-1346: the revision notices' process-lifetime storage, the ONE place
 * the gesture, the update state machine and the debug SPI's plant op all
 * read and write.
 *
 * Born from the [ModelsSurfaceState] problem: the notices were a
 * ViewModel-private flow until the TASK-1226 device leg needed the debug
 * SPI to plant the gesture's own verdict for an installed variant, and an
 * activity-scoped HiltViewModel is not receiver-injectable, so the only
 * alternatives were a parallel mirror state (a second source of truth the
 * dispatch forbids) or lifting the storage. The ViewModel exposes this
 * holder's flow; the ops engine writes the same map through the holder the
 * debug receiver injects: one storage, the gesture's writers, and the
 * planter.
 *
 * Deliberately NOT persisted (the slice-2 handoff contract): the notices
 * are memory-only, so a process restart clears them exactly as before. The
 * one behavior change versus the ViewModel-local form: the notices now
 * survive ViewModel recreation in-process, consistent with the update
 * state machine's own recreation goal (a ViewModel recreated mid-update
 * keeps the update's terminal arms).
 */
@Singleton
class RevisionNoticesState @Inject constructor() {
    /** The probe verdicts, keyed [RevisionNoticeUi.key] ("$entryId/$variantName"). */
    val notices = MutableStateFlow<Map<String, RevisionNoticeUi>>(emptyMap())
}
