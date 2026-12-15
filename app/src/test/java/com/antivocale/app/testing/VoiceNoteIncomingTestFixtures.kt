package com.antivocale.app.testing

import com.antivocale.app.audio.AudioPreprocessor
import com.antivocale.app.receiver.VoiceNoteIdentityCache
import com.antivocale.app.receiver.VoiceNoteIdentityExtractor
import io.mockk.every
import io.mockk.mockk

/**
 * TASK-1187: the shared fixtures of the received-only gate's two test
 * files (the JVM truth tables and the choke-point tables). The blind-vs-
 * sighted matrix keys on the cache's accepting + connected-at shape, so
 * one definition keeps the two files from drifting on what "sighted"
 * means. Every placement is relative to an EXPLICIT anchor the caller
 * reads from the real clock (the cache TTL-prunes against
 * System.currentTimeMillis, so a fixed epoch would evict every candidate;
 * a shared per-test anchor keeps the window's edge assertions exact).
 */

/** The duration probe's mock: 6.0s agrees with the fixtures' notes. */
fun incomingDurationProbe(): AudioPreprocessor = mockk {
    every { getAudioDuration(any()) } returns 6.0
}

/**
 * A SIGHTED cache: accepting, connected [connectedBeforeAnchorMs] before
 * [anchorMs] (the default clears the 10-minute lookback with margin).
 */
fun sightedIdentityCache(
    anchorMs: Long,
    connectedBeforeAnchorMs: Long = 60 * 60_000L,
    vararg notes: VoiceNoteIdentityExtractor.VoiceNote,
) = VoiceNoteIdentityCache().apply {
    accepting = true
    listenerConnectedAtMs = anchorMs - connectedBeforeAnchorMs
    notes.forEach { remember(it) }
}

/** One WhatsApp voice-note notification at [postedAtMs] (place it relative to the anchor). */
fun waIdentityNote(
    postedAtMs: Long,
    durationSeconds: Long = 6,
    sender: String = "Anna",
    packageName: String = "com.whatsapp",
) = VoiceNoteIdentityExtractor.VoiceNote(
    packageName = packageName,
    sender = sender,
    durationSeconds = durationSeconds,
    postedAtMs = postedAtMs,
)
