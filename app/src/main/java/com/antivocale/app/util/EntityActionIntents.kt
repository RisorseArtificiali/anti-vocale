package com.antivocale.app.util

import android.content.Intent
import android.net.Uri
import android.provider.CalendarContract
import com.antivocale.app.entities.EntityAction
import java.time.Instant
import java.time.ZoneId

/**
 * TASK-1125 slice 3: the entity-action-to-intent adapter (criterion 6:
 * STANDARD intents, NO new permission). Every form below was verified against
 * the current Android documentation on 2026-12-31, not recalled:
 * developer.android.com/guide/components/intents-common (page updated
 * 2026-12-24) for ACTION_INSERT on Events.CONTENT_URI with the
 * CalendarContract time extras, ACTION_VIEW with geo:0,0?q= (every string in
 * a geo URI encoded), ACTION_DIAL with tel: (ACTION_CALL is the direct-call
 * variant that requires the CALL_PHONE permission and is banned here by
 * construction), ACTION_SENDTO with mailto: and ACTION_VIEW with an http(s)
 * URL; developer.android.com/reference/android/provider/CalendarContract for
 * EXTRA_EVENT_ALL_DAY ("set this to true to create an all-day event by
 * default", a boolean extra; the time extras are epoch milliseconds), read
 * again 2026-12-31 for the all-day mapping (tranche 6c, TASK-1412): the
 * Events "Writing to Events" rule "If allDay is set to 1 eventTimezone must
 * be \"UTC\" and the time must correspond to a midnight boundary", and the
 * insert requirement "dtend if the event is non-recurring".
 *
 * PACKAGE VISIBILITY (Android 11+, verified on
 * developer.android.com/training/package-visibility the same day): the
 * filtering affects methods that LIST other apps (queryIntentActivities,
 * getPackageInfo, getInstalledApplications) and starting another app's
 * SERVICE, not an implicit startActivity, so fire-and-catch needs no
 * <queries> entry. A wiring slice that pre-checks resolvability would need
 * queries for the calendar INSERT, geo, tel and http(s) signatures on API
 * 30+ (the SENDTO/mailto shape is already covered by the TASK-341 feedback
 * entry); that addition is deliberately NOT made here, it is the recorded
 * decision of the follow-up task.
 *
 * Nothing here starts an activity: the eventual chip layer owns the launch
 * and its failure handling, riding the ONE existing open-URL posture
 * (FeedbackHelper.openUrlOrToast, TASK-693) rather than growing a new one,
 * and this file only builds the intents, so the whole mapping is
 * Robolectric-testable with no device.
 */
object EntityActionIntents {

    /** The one mapping from a pure [EntityAction] to its standard intent. */
    fun toIntent(entity: EntityAction): Intent = when (entity) {
        // entity, not action, on purpose: inside apply the receiver Intent
        // has its own action property, and a parameter named action would
        // sit one future edit away from silently binding it.
        is EntityAction.CalendarEvent -> Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            if (!entity.allDay) {
                // A timed mention keeps its zone-local millis; the receiver
                // attaches its own zone through the event's timezone field.
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, entity.startMs)
                entity.endMs?.let { putExtra(CalendarContract.EXTRA_EVENT_END_TIME, it) }
            } else {
                // The documented all-day convention (see the header): UTC
                // midnights. The pure entity stays zone-local by design; the
                // calendar date is recovered here in the device zone, the
                // same zone the grammar resolved the mention in. A mention
                // with no end gains the next midnight so the event occupies
                // exactly its day and the dtend insert requirement holds
                // (the all-day end is exclusive).
                val begin = utcMidnightOf(entity.startMs)
                val endMs = entity.endMs?.let(::utcMidnightOf) ?: (begin + MILLIS_PER_DAY)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
                // The quoted rule's "eventTimezone must be UTC" half has NO
                // intent surface: CalendarContract's extra list (read
                // 2026-12-31) carries exactly begin/end/allDay, the column
                // name is not an extras key, and the intents-common example
                // sets no timezone. The UTC midnights ARE the intent-surface
                // expression of that rule; the receiving app writes the row.
                // (A real insertion is the maintainer's device proof.)
            }
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, entity.allDay)
        }
        // The 0,0 form is the documented free-text query: the address is the
        // search, not a coordinate the transcript never carried.
        is EntityAction.OpenMap -> Intent(
            Intent.ACTION_VIEW,
            Uri.parse("geo:0,0?q=" + Uri.encode(entity.query)),
        )
        is EntityAction.DialPhoneNumber -> Intent(
            Intent.ACTION_DIAL,
            Uri.parse("tel:" + entity.number),
        )
        is EntityAction.WriteEmail -> Intent(
            Intent.ACTION_SENDTO,
            Uri.parse("mailto:" + entity.address),
        )
        is EntityAction.OpenUrl -> Intent(Intent.ACTION_VIEW, viewUri(entity.url))
    }

    /**
     * The URL grammar's normalized value is the text as written, so a www.
     * form carries no scheme; the documented browser form is an http(s) URL,
     * and https is the prefix this app's own links use. Scheme presence is
     * decided by [HAS_WEB_SCHEME] below, never through Uri.parse: AOSP's
     * parser takes the substring before the first colon with no character
     * validation, so a colon in the path or query
     * (www.site.org/video?t=12:30) would read as a bogus non-null scheme
     * and skip the prefix, leaving the intent unresolvable.
     *
     * INPUT CONTRACT: the shipped URL grammar emits only lowercase http(s)
     * and www forms, so any OTHER scheme a future producer could surface
     * (a spoken-URL grammar, a model slice) reaches the https prefix and
     * becomes an unresolvable double scheme. A producer that can emit such
     * values owes this seam a decision: route them to the no-handler toast
     * instead of letting viewUri mangle them.
     */
    private fun viewUri(url: String): Uri =
        if (HAS_WEB_SCHEME.containsMatchIn(url)) Uri.parse(url) else Uri.parse("https://$url")

    /** UTC midnight of the same calendar date [epochMs] carries in the device zone; the stored form is [SourceDay]'s day-only convention. */
    private fun utcMidnightOf(epochMs: Long): Long =
        SourceDay.dayStartUtcMs(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).toLocalDate())

    private const val MILLIS_PER_DAY = 86_400_000L

    /**
     * Only http and https count as a scheme already present; everything else
     * is schemeless and reaches the browser form through the https prefix.
     * The general RFC 3986 production was NOT enough: a host with a port and
     * no scheme (example.com:8080/x) matches it, because "example.com" is a
     * valid scheme shape, and was fired as written, unresolvable by any app.
     * The per-letter alternation instead of RegexOption.IGNORE_CASE is the
     * tranche 5b cross-engine discipline: the JVM folds ASCII-only without
     * the UNICODE_CASE flag while Android always Unicode-folds, and the
     * explicit classes give both engines byte-identical behavior with no
     * flag to argue about.
     */
    private val HAS_WEB_SCHEME = Regex("""^[hH][tT][tT][pP][sS]?:""")
}
