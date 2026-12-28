package com.antivocale.app.testing

import android.content.Context
import org.json.JSONObject

/**
 * TASK-1315: the SPI's bridge to the seven dialog surfaces slice C of
 * TASK-1159 tagged but left without ops. A dumb handle bag in the
 * [ExternalImportSpiBridge] shape (the twin's own wiring still awaits
 * the same gate, TASK-1340): the owning ViewModel or composable
 * registers its read and act handles and the debug SPI drives them;
 * every production write sits behind a BuildConfig.DEBUG gate
 * (TASK-1338), so release never references the object at all and R8
 * strips it.
 *
 * Handle semantics per surface:
 * - the read handle answers the dialog's STRUCTURAL state (which dialog,
 *   which arm, which row); transcript text never crosses it;
 * - the act handles ARE the dialog buttons' own calls, so an op action
 *   exercises the production path;
 * - `null` while the owning surface has never composed answers the
 *   not-wired envelope (the import-bridge convention).
 *
 * The LongAudio/duplicate/browseIntake and clearHistory handles belong to
 * LogsViewModel (wire in init, unwire in onCleared, the ModelViewModel
 * import-bridge story); deleteConfirm belongs to ModelViewModel;
 * shareFormat/voices register from their History row composition and
 * shareDuplicate from ShareReceiverActivity's dialog surface (the
 * ToastCompat recording convention's provenance).
 */
internal object DialogSpiBridge {

    /** Long-audio advisory (LogsViewModel-owned StateFlow). */
    @Volatile var longAudio: (() -> JSONObject?)? = null

    /** confirmLongAudioWarning's own call; false when nothing is pending
     *  (the op answers the error envelope, never a hollow ok). */
    @Volatile var confirmLongAudio: (() -> Boolean)? = null

    /** cancelLongAudioWarning's own call; false when nothing is pending. */
    @Volatile var cancelLongAudio: (() -> Boolean)? = null

    /** The History browse FAB's real intake (transcribeLocalFiles), the
     *  ONE honest opener for both intake-gated dialogs: a staged file rides
     *  copy, hash and the duration/duplicate gates exactly as a pick does. */
    @Volatile var browseIntake: ((context: Context, path: String) -> Unit)? = null

    /** Browse-arm duplicate pending state (LogsViewModel). */
    @Volatile var browseDuplicate: (() -> JSONObject?)? = null

    /** onBrowseDuplicateOpen (the dialog's Open arm); false with nothing pending. */
    @Volatile var openBrowseDuplicate: (() -> Boolean)? = null

    /** reprocessPendingBrowseDuplicate (the Reprocess arm); false with nothing pending. */
    @Volatile var reprocessBrowseDuplicate: (() -> Boolean)? = null

    /** Share-arm duplicate pending list (ShareReceiverActivity). */
    @Volatile var shareDuplicate: (() -> org.json.JSONArray?)? = null

    /** The pending entry's Open arm, addressed by the entry's taskId; false when no entry matches. */
    @Volatile var openShareDuplicate: ((taskId: String) -> Boolean)? = null

    /** The pending entry's Reprocess arm, addressed by the entry's taskId; false when no entry matches. */
    @Volatile var reprocessShareDuplicate: ((taskId: String) -> Boolean)? = null

    /** Model delete confirm state (ModelViewModel): which arm is up. */
    @Volatile var deleteConfirm: (() -> JSONObject?)? = null

    /** showDeleteDialog(entryId, variant): opens the dialog; false for an unknown entry. */
    @Volatile var openDeleteConfirm: ((entryId: String, variant: String) -> Boolean)? = null

    /** confirmDelete's own call; false with no dialog pending. */
    @Volatile var confirmDelete: (() -> Boolean)? = null

    /** The dialog's Cancel/dismiss call; false with no dialog pending. */
    @Volatile var dismissDelete: (() -> Boolean)? = null

    /** Clear-all confirm state (LogsViewModel-owned open flag). */
    @Volatile var clearHistory: (() -> JSONObject?)? = null

    /** Raises the dialog (sets the open flag only; no delete). */
    @Volatile var openClearHistory: (() -> Boolean)? = null

    /** The Confirm button's own call (clearLogs + close); false when the dialog is not open. */
    @Volatile var confirmClearHistory: (() -> Boolean)? = null

    /** The Cancel/outside-tap call; false when the dialog was not open. */
    @Volatile var cancelClearHistory: (() -> Boolean)? = null

    /** Advanced format picker state (which History row opened it). */
    @Volatile var shareFormat: (() -> JSONObject?)? = null

    /** Opens the picker for the row whose taskId is passed; false for an unknown row. */
    @Volatile var openShareFormat: ((taskId: String) -> Boolean)? = null

    /** A format option's own share dispatch, registered by the dialog's
     *  composition while open (its closure carries the row context). */
    @Volatile var pickShareFormat: ((format: String) -> Boolean)? = null

    /** The picker's Cancel call; false when no picker is open. */
    @Volatile var cancelShareFormat: (() -> Boolean)? = null

    /** Voices count picker state (which History row opened it). */
    @Volatile var voices: (() -> JSONObject?)? = null

    /** Opens the picker for the row whose taskId is passed; false for an unknown row. */
    @Volatile var openVoices: ((taskId: String) -> Boolean)? = null

    /** A count option's own re-run dispatch, registered by the dialog's
     *  composition while open. */
    @Volatile var pickVoices: ((count: Int) -> Boolean)? = null

    /** The picker's Cancel call; false when no picker is open. */
    @Volatile var cancelVoices: (() -> Boolean)? = null

    private var shareOwner: Any? = null

    /** ShareReceiverActivity's handles: the share-arm duplicate pending
     *  list and its Open/Reprocess arms. */
    fun wireShare(owner: Any) {
        shareOwner = owner
    }

    fun unwireShare(owner: Any) {
        if (shareOwner !== owner) return
        shareOwner = null
        shareDuplicate = null
        openShareDuplicate = null
        reprocessShareDuplicate = null
    }

    // ------------------------------------------------------------------
    // Owner-scoped wire/unwire (the ExternalImportSpiBridge story: an
    // unwire only acts for its owner, so overlapping lifetimes cannot
    // wipe a live surface's registration).
    // ------------------------------------------------------------------

    private var logsOwner: Any? = null

    /** LogsViewModel's handles: long-audio, browse intake, browse-arm
     *  duplicate and the clear-history confirm. */
    fun wireLogs(owner: Any) {
        logsOwner = owner
    }

    fun unwireLogs(owner: Any) {
        if (logsOwner !== owner) return
        logsOwner = null
        longAudio = null
        confirmLongAudio = null
        cancelLongAudio = null
        browseIntake = null
        browseDuplicate = null
        openBrowseDuplicate = null
        reprocessBrowseDuplicate = null
        clearHistory = null
        openClearHistory = null
        confirmClearHistory = null
        cancelClearHistory = null
        shareFormat = null
        openShareFormat = null
        cancelShareFormat = null
        voices = null
        openVoices = null
        cancelVoices = null
    }

    private var modelsOwner: Any? = null

    /** ModelViewModel's handles: the delete confirm (both arms). */
    fun wireModels(owner: Any) {
        modelsOwner = owner
    }

    fun unwireModels(owner: Any) {
        if (modelsOwner !== owner) return
        modelsOwner = null
        deleteConfirm = null
        openDeleteConfirm = null
        confirmDelete = null
        dismissDelete = null
    }

    /**
     * The JVM tests' cleanup: process-global state, so every test starts
     * from the unwired state (ToastCompat.clearLastShownMessageForTest's
     * convention). INVARIANT: this must enumerate the union of the three
     * unwire groups (logs, models, share) PLUS the composition-owned pick
     * handles (pickShareFormat/pickVoices, whose DisposableEffect onDispose
     * covers production but not a test that never composes the dialog). A
     * handle added to a wire group without a line here leaks between tests.
     */
    fun resetForTest() {
        longAudio = null
        confirmLongAudio = null
        cancelLongAudio = null
        browseIntake = null
        browseDuplicate = null
        openBrowseDuplicate = null
        reprocessBrowseDuplicate = null
        shareDuplicate = null
        openShareDuplicate = null
        reprocessShareDuplicate = null
        deleteConfirm = null
        openDeleteConfirm = null
        confirmDelete = null
        dismissDelete = null
        clearHistory = null
        openClearHistory = null
        confirmClearHistory = null
        cancelClearHistory = null
        shareFormat = null
        openShareFormat = null
        pickShareFormat = null
        cancelShareFormat = null
        voices = null
        openVoices = null
        pickVoices = null
        cancelVoices = null
    }
}
