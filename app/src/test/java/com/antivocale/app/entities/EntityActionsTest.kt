package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * TASK-1125 slice 1: the entity-to-action mapping as pure data. Total over
 * the five types, no intent construction anywhere. The all-day flag is the
 * resolution's own hasExplicitTime negation, so the calendar side of a later
 * slice never re-derives it.
 */
class EntityActionsTest {

    private val transcript = "domani alle cinque, chiama il 347 5550142, scrivi a info@esempio.it, guarda www.esempio.it, via Roma 1"

    private fun entity(start: Int, end: Int, type: EntityType, normalized: String? = null, dt: ResolvedDateTime? = null) =
        ExtractedEntity.create(transcript, start, end, type, normalizedValue = normalized, dateTime = dt)!!

    @Test
    fun dateTimeBecomesATimedCalendarEvent() {
        val action = EntityActions.forEntity(
            entity(0, 17, EntityType.DATE_TIME, dt = ResolvedDateTime(100L, null, hasExplicitTime = true)),
        )
        assertEquals(EntityAction.CalendarEvent(startMs = 100L, endMs = null, allDay = false), action)
    }

    @Test
    fun dayOnlyDateTimeBecomesAnAllDayCalendarEvent() {
        val action = EntityActions.forEntity(
            entity(0, 6, EntityType.DATE_TIME, dt = ResolvedDateTime(100L, null, hasExplicitTime = false)),
        )
        assertEquals(EntityAction.CalendarEvent(startMs = 100L, endMs = null, allDay = true), action)
    }

    @Test
    fun intervalsCarryTheirEndIntoTheCalendarEvent() {
        val action = EntityActions.forEntity(
            entity(0, 6, EntityType.DATE_TIME, dt = ResolvedDateTime(100L, 4600L, hasExplicitTime = true)),
        )
        assertEquals(EntityAction.CalendarEvent(startMs = 100L, endMs = 4600L, allDay = false), action)
    }

    @Test
    fun everyContactTypeMapsToItsOwnActionWithItsOwnField() {
        assertEquals(
            EntityAction.DialPhoneNumber("3475550142"),
            EntityActions.forEntity(entity(26, 38, EntityType.PHONE, normalized = "3475550142")),
        )
        assertEquals(
            EntityAction.WriteEmail("info@esempio.it"),
            EntityActions.forEntity(entity(47, 62, EntityType.EMAIL, normalized = "info@esempio.it")),
        )
        assertEquals(
            EntityAction.OpenUrl("www.esempio.it"),
            EntityActions.forEntity(entity(70, 84, EntityType.URL, normalized = "www.esempio.it")),
        )
    }

    @Test
    fun addressBecomesAMapsQueryOverTheCoveredText() {
        assertEquals(
            EntityAction.OpenMap(query = "domani"),
            EntityActions.forEntity(entity(0, 6, EntityType.ADDRESS)),
        )
    }
}
