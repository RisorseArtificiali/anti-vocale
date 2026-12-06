package com.antivocale.app.transcription.diarization

/**
 * TASK-1060.4: what a decode hands the speaker-labeling pass, naming the
 * arm the pass takes. A decode that cannot hand either (remote offload,
 * which decodes nothing on the phone) hands nothing and the pass skips.
 */
sealed interface SpeakerTimeline {

    /** The decode's own contiguous chunks, kept in memory for the whole-file pass. */
    class Retained(val chunks: List<FloatArray>, val sampleRate: Int) : SpeakerTimeline

    /**
     * Holding the chunks was not possible, or (a VAD-segmented decode) they
     * never shared the cues' original timeline, so the pass re-decodes the
     * file and runs window by window. A windowed timeline exists only for a
     * file decode, so the type carries the source path itself.
     *
     * @param totalSamples the 16 kHz length the producer knows: exact for
     *        decode-measured arms, the container-metadata estimate (an
     *        over- or under-count on a stale tag; the diarizer grows or
     *        ends on the actual decode) for the TASK-1091 VAD arm; null
     *        when unknown
     */
    data class Windowed(
        val reason: Reason,
        val totalSamples: Long?,
        val filePath: String,
    ) : SpeakerTimeline

    companion object {

        /**
         * TASK-1058: stable DB tokens for why a run with speaker labels on
         * delivered unlabeled text, the same law as SummaryPolicy's skip
         * reasons. Rendered localized at the single HistoryTab caption
         * mapping; never persisted as user text. The windowed arms that DO
         * label their cues carry no token: a token only lands on a row whose
         * pass never produced labels (the timeline-absent skips at the
         * delivery gate, or a windowed arm that degraded).
         */
        const val SKIP_NO_TIMELINE = "no_timeline"
        const val SKIP_NATIVE_LABELS = "native_labels"
        const val SKIP_MEMORY_BUDGET = "memory_budget"
        const val SKIP_RESUMED_STINT = "resumed_stint"

        /**
         * The default degrade token (simplify altitude round 2026-12-07): an
         * arm whose timeline EXISTED but whose pass failed (download
         * failure, native OOM, clustering error) is its own honest class,
         * distinct from [SKIP_NO_TIMELINE] (the timeline was never built)
         * and from the windowed resource reasons. [speakerPass] stamps it
         * when an arm carries no more specific token.
         */
        const val SKIP_PASS_FAILED = "pass_failed"

        /**
         * The skip token a WINDOWED arm stamps on a degraded row (the pass
         * could not complete, and the arm's own reason is the honest class).
         * VAD_SEGMENTED maps to none: its arm's windowed shape is the VAD
         * toggle's choice, not a resource limit, and a failed pass there has
         * no single honest caption (see the degrade caller).
         */
        fun skipTokenFor(reason: Reason): String? = when (reason) {
            Reason.OVER_BUDGET, Reason.RETENTION_ABANDONED -> SKIP_MEMORY_BUDGET
            Reason.RESUMED_SESSION -> SKIP_RESUMED_STINT
            Reason.VAD_SEGMENTED -> null
        }
    }

    enum class Reason(val logText: String) {
        /** The TASK-597 metadata gate: the source is longer than the whole-file budget. */
        OVER_BUDGET("the audio exceeds the whole-file memory budget (TASK-597 gate)"),

        /** The TASK-728 runtime guard: the retained chunks crossed the budget mid-run. */
        RETENTION_ABANDONED("the retained chunks crossed the memory budget mid-run (TASK-728 guard)"),

        /** A TASK-1037 resumed session: its earlier stints' audio was never retained. */
        RESUMED_SESSION("a resumed session holds no earlier stint's audio (TASK-1037)"),

        /**
         * TASK-1091: VAD segmented the decode, so its gap-stripped chunks
         * never shared the cues' original timeline and nothing was retained.
         */
        VAD_SEGMENTED("the decode segmented by VAD, so no contiguous chunks were retained (TASK-1091)"),
    }
}
