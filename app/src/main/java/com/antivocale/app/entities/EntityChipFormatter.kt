package com.antivocale.app.entities

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * TASK-1125 tranche 6 (variant A, the TASK-1403 decision): the chip's label
 * is the RESOLVED VALUE, so the user can verify at a glance that a parser's
 * date is the right one before tapping it, the property that made variant A
 * the pick over the action-verb labels. Pure JVM: no Android import, the
 * zone and the locale are parameters, exactly like the extraction seam that
 * produced the entity (a chip label can never silently disagree with the
 * resolution that decided the calendar event's instant).
 *
 * THE FORMS, one per type: a date renders "EEE d MMM" in [locale] (gio 31
 * dic), with the clock time appended only when the mention carried one
 * ([ResolvedDateTime.hasExplicitTime], the criterion's "no time if
 * hasExplicitTime is false": a day-level mention never grows an hour the
 * speaker never said); an interval ([ResolvedDateTime.endMs]) renders the
 * end joined by the en dash, only the clock time when the end falls on the
 * same calendar day, the full date plus time when it does not (la settimana
 * prossima spans a week). Contacts and links render their normalized value,
 * the address its covered text, the same shapes the intents fire.
 *
 * The pattern letters are deliberate, not convenience: the weekday-month
 * shape is what the approved mockup shows, "EEE" renders the locale's own
 * abbreviated weekday (Italian's is lowercase in CLDR), and "d" without a
 * leading zero keeps chips narrow. The clock form is literal "HH:mm" digits
 * rather than a locale time format: a 24h numeric time is unambiguous in
 * every locale this app ships and keeps the label one token wide.
 */
object EntityChipFormatter {

    private const val DATE_PATTERN = "EEE d MMM"
    private const val TIME_PATTERN = "HH:mm"
    private const val SEPARATOR = ", "
    private const val INTERVAL_JOINER = "\u2013"

    fun label(entity: ExtractedEntity, zone: ZoneId, locale: Locale): String =
        when (entity.type) {
            EntityType.DATE_TIME -> dateTimeLabel(requireNotNull(entity.dateTime), zone, locale)
            EntityType.ADDRESS -> entity.coveredText
            else -> requireNotNull(entity.normalizedValue) {
                "the entity factory guarantees a normalized value for PHONE, EMAIL and URL"
            }
        }

    private fun dateTimeLabel(resolution: ResolvedDateTime, zone: ZoneId, locale: Locale): String {
        val date = DateTimeFormatter.ofPattern(DATE_PATTERN, locale)
        val start = Instant.ofEpochMilli(resolution.startMs).atZone(zone)
        val base = start.format(date)
        if (!resolution.hasExplicitTime) return base
        val time = DateTimeFormatter.ofPattern(TIME_PATTERN, locale)
        val endTime = resolution.endMs?.let { Instant.ofEpochMilli(it).atZone(zone) }
            ?: return base + SEPARATOR + start.format(time)
        return if (endTime.toLocalDate() == start.toLocalDate()) {
            base + SEPARATOR + start.format(time) + INTERVAL_JOINER + endTime.format(time)
        } else {
            base + SEPARATOR + start.format(time) + INTERVAL_JOINER +
                endTime.format(date) + SEPARATOR + endTime.format(time)
        }
    }
}
