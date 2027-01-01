package com.antivocale.app.transcription

/**
 * TASK-1089 (TASK-1084 review finding A2): the per-request overrides and
 * frozen identity fields one transcription run carries, bundled so a new
 * field is one named argument instead of one more position in the
 * recount-prone positional list of [TranscriptionOrchestrator.processRequest]
 * (the TASK-1088 pause/resume hint loss was exactly a miscount of that
 * list).
 *
 * Boundary: what a request OVERRIDES or identifies with rides this bundle.
 * The per-invocation plumbing stays positional on processRequest: taskId,
 * requestType, filePath, the queue counters and the environment quartet
 * (context, cacheDir, listener, coroutineScope) describe THIS dispatch, not
 * the request's content, and the queue counters can differ between two
 * dispatches of the same request.
 *
 * Resume precedence (TASK-1088): a resumed stint runs under the session
 * row's frozen values, which reach this bundle through two mechanisms with
 * different precedence. The drain hydration
 * ([TranscriptionOrchestrator.prepareSessionResume] returning
 * [TranscriptionOrchestrator.SessionResumePlan.Ready], copied into the
 * queued request by InferenceService before the run starts) rewrites
 * prompt, source, sourcePackage, senderName, backendOverride,
 * languageOverride and tinyasrPackDir from the row: the hydrated request
 * wins for those seven, but only on the service drain path. The speaker-count hint is the
 * exception to AudioRequestIntent's contract sentence "the service reads
 * everything else from the session row": the orchestrator restores it
 * unconditionally from the row at resume entry, so a request-carried
 * speakerCountHint is discarded on ANY resumed stint, whatever the caller.
 * The two rules are equivalent today (the resume intent structurally
 * carries no values of its own); a resume able to carry declared values
 * would make the divergence live: row-wins for the hint, request-carried
 * values for the hydrated six. trackIndex is not part of the frozen set
 * (a resumed stint is an audio run; the subtitle arms never engage
 * sessions). speakerLabelsOverride is the same shape as the hint but with
 * NO row column behind it: a resumed identify-speakers stint falls back to
 * the speakerLabelsEnabled preference (its field KDoc names the
 * consequence).
 */
data class RequestOverrides(
    val prompt: String = "",
    val source: String?,
    val sourcePackage: String?,
    val backendOverride: String? = null,
    /** TASK-546 AC3: request-scoped language override (the chip's re-run
     *  arm). Speaks the preference vocabulary ("auto" or a concrete code),
     *  replaces the persisted preference for THIS request only, and never
     *  writes it. Null (every other caller) keeps reading the preference. */
    val languageOverride: String? = null,
    /** TASK-1084: the retranscribe speaker-count hint (0 = auto). A
     *  resumed stint always runs under the session row's frozen value
     *  (TASK-1088): on a resume this parameter is discarded. */
    val speakerCountHint: Int = 0,
    /** TASK-1060.6: force the speaker-labeling pass on for THIS request
     *  (the History row's identify-speakers action: the row it targets is
     *  typically one whose global speakerLabelsEnabled toggle is off, so
     *  the preference read alone would re-deliver unlabeled text). Null
     *  (every other caller) keeps reading the preference, the
     *  [languageOverride] idiom. Like the request-carried overrides above,
     *  this is request-scoped: a resumed stint carries no values of its
     *  own and the session row freezes no speaker-labels column, so a
     *  system-parked identify-speakers stint that later resumes falls back
     *  to the preference read; with the toggle off that resumed delivery
     *  lands unlabeled and the action can be tapped again. The honest
     *  alternative (a session-row column) is a schema change this task
     *  deliberately does not take. */
    val speakerLabelsOverride: Boolean? = null,
    val trackIndex: Int = -1,
    /** TASK-1037: the matched voice-note sender (share flow), part of a
     *  session's frozen identity; default null keeps every other caller
     *  unchanged. */
    val senderName: String? = null,
    /** TASK-1409 B1-fix3 (review rule 6): the FROZEN TinyASR pack a
     *  resumed stint must reload ([TranscriptionOrchestrator.prepareSessionResume]
     *  hands it from the session row; another note's language decision may
     *  have moved the global saved path meanwhile). Null for every other
     *  caller: the ordinary TinyASR resolution owns the pack. */
    val tinyasrPackDir: String? = null,
)
