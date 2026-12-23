package com.antivocale.app.ui

import com.antivocale.app.data.local.TranscriptTextStore

/**
 * TASK-506 / TASK-1034 / TASK-1121: the shared transcript-render sizing.
 *
 * MAX_RENDERED_TRANSCRIPT_CHARS is the panel threshold's BASELINE for the
 * History surfaces, not a truncation: below it a card renders full height
 * (the short branch's full-height single node, guarded since TASK-1250 by
 * a line-count bound that routes line-dense monsters to the panel); above
 * it the card renders the bounded, scrollable panel (position indicator,
 * reading-progress line). Since TASK-1034 the panel renders EVERY
 * character. The SAME constant is also a live render cap inside
 * PipTranscriptionView, scaled by fontScale and the app text step: a
 * different consumer, unchanged meaning there.
 *
 * TASK-1121: the render side is tier-keyed in principle (downward only,
 * every tier returns this baseline today, pending the measured frame-time
 * comparison that may lower CONSTRAINED), and the panel BLOCK bounds are
 * a pure function of the effective text scale. Both decisions live in
 * TranscriptRenderSizing (whose test pins the baseline and the pixel
 * invariant); this file keeps only the baseline alias.
 */
internal const val MAX_RENDERED_TRANSCRIPT_CHARS = TranscriptTextStore.PREVIEW_CHARS
