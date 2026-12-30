package com.antivocale.app.entities

import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * TASK-1125 slice 1: the AC1 corpus reference, Wednesday 2026-12-30 10:00
 * Europe/Rome. One owner, so the "same reference as the spike" claim of
 * every test class is structural rather than prose: a change here moves
 * every pin at once, and no class can drift to another instant silently.
 */
object Ac1Reference {
    val zone: ZoneId = ZoneId.of("Europe/Rome")
    val reference: ZonedDateTime = ZonedDateTime.of(2026, 12, 30, 10, 0, 0, 0, zone)

    fun context(): ExtractionContext = ExtractionContext(reference.toInstant().toEpochMilli(), zone)

    fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, ref: ZonedDateTime = reference): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ref.zone).toInstant().toEpochMilli()
}
