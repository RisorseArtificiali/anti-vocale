package com.antivocale.app.receiver

import android.net.Uri
import com.antivocale.app.data.VoiceNoteSource
import com.antivocale.app.util.SourceDay
import java.time.Instant
import java.time.ZoneId

/**
 * TASK-1316 slice 2: the ORIGINAL moment a share carries, decided. The
 * provider's own last-modified (the TASK-1040 read, unchanged) wins; when
 * the provider offers none (the WhatsApp shape: only _display_name and
 * _size, the slice-1 live proof), the day comes from the display name's
 * date run and, when the sharing client's voice-notes tree grant exists,
 * the same-named file's last-modified gives day AND time. A mismatch
 * between the name's day and the file's day keeps the NAME's day and
 * drops the time: a wrong hour is worse than no hour. [DayOnly] carries
 * the day's UTC START (a zone-independent encoding of the calendar day,
 * read back in UTC at every render) and renders as a date without a time;
 * the value never fabricates an hour.
 */
sealed interface ShareOrigin {
    /** The carried moment, null only for [None] (a day-only value always has its day). */
    val timestampMs: Long?

    /** The source's own moment: provider timestamp, or a tree file whose day agrees with the name. */
    data class Full(override val timestampMs: Long) : ShareOrigin

    /** Day known, time unknown: [timestampMs] is the day's UTC start. */
    data class DayOnly(override val timestampMs: Long) : ShareOrigin

    /** No honest moment: the origin stays empty, exactly as before. */
    object None : ShareOrigin {
        override val timestampMs: Long? get() = null
    }

    companion object {
        /**
         * The decision table over the inputs the IO lane gathers. Pure:
         * [zone] is injected (the device default in production) and feeds
         * ONLY the file-day arbitration; the stored day itself is
         * zone-independent.
         */
        fun resolve(
            providerTimestampMs: Long?,
            displayName: String?,
            sameNameFileMs: Long?,
            zone: ZoneId = ZoneId.systemDefault(),
        ): ShareOrigin {
            if (providerTimestampMs != null) return Full(providerTimestampMs)
            val nameDay = displayName?.let(SourceDay::yyyymmddDayOrNull)
            if (sameNameFileMs != null) {
                // AC#8's match arm is unconditional on the match itself
                // (the exact name is the evidence); the name's day, when
                // present, arbitrates the hour.
                val fileDay = Instant.ofEpochMilli(sameNameFileMs).atZone(zone).toLocalDate()
                return if (nameDay == null || fileDay == nameDay) {
                    Full(sameNameFileMs)
                } else {
                    DayOnly(SourceDay.dayStartUtcMs(nameDay))
                }
            }
            return if (nameDay != null) {
                DayOnly(SourceDay.dayStartUtcMs(nameDay))
            } else {
                None
            }
        }
    }
}

/**
 * The IO orchestration around [ShareOrigin.resolve]: the provider moment
 * first (unchanged TASK-1040 read, and no further provider query when it
 * answers), then the display name, then the sharing client's tree only
 * when the URI's authority belongs to a WhatsApp client
 * ([VoiceNoteSource.forShareAuthority]; a Telegram or Files share never
 * touches any voice-notes tree). Each read is injected so the JVM suite
 * drives the table with fake cursors and a fake tree; the production
 * wiring lives in ShareReceiverActivity's origin IO block.
 */
class ShareOriginReader(
    private val providerLastModified: (Uri) -> Long?,
    private val displayNameOf: (Uri) -> String?,
    private val sameNameFileMs: suspend (source: VoiceNoteSource, displayName: String) -> Long?,
) {
    suspend fun read(uri: Uri): ShareOrigin {
        val providerMs = providerLastModified(uri)
        if (providerMs != null) return ShareOrigin.Full(providerMs)
        val name = displayNameOf(uri) ?: return ShareOrigin.None
        val fileMs = VoiceNoteSource.forShareAuthority(uri.authority)
            ?.let { sameNameFileMs(it, name) }
        return ShareOrigin.resolve(providerMs, name, fileMs)
    }
}
