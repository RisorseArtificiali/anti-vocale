package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: the entity-to-action mapping as PURE DATA. The task's
 * later slices turn these values into standard Android intents (calendar
 * insert, geo query, dial, mailto, browser); this file only names the action
 * and carries the fields that action needs, so the mapping is testable on
 * the JVM and no intent construction exists here by design.
 *
 * The mapping is TOTAL over [EntityType]: every entity type has exactly one
 * action type. DATE_TIME becomes a calendar event whose all-day flag is the
 * resolution's own [ResolvedDateTime.hasExplicitTime] negation; ADDRESS
 * becomes a maps query over the covered text (detection itself is the later
 * model slice's job, the type is here so the mapping cannot grow a hole);
 * PHONE, EMAIL and URL carry their normalized value, which the entity factory
 * guarantees to exist for exactly those types.
 */
sealed interface EntityAction {
    /** Calendar event: [startMs] always set; [endMs] null for a point; [allDay] true when the mention carried no clock time. */
    data class CalendarEvent(val startMs: Long, val endMs: Long?, val allDay: Boolean) : EntityAction

    /** Open the maps app searching [query]. */
    data class OpenMap(val query: String) : EntityAction

    /** Dial [number], the normalized bare digit string. */
    data class DialPhoneNumber(val number: String) : EntityAction

    /** Compose mail to [address], the normalized written address. */
    data class WriteEmail(val address: String) : EntityAction

    /** Open [url] in the browser. */
    data class OpenUrl(val url: String) : EntityAction
}

object EntityActions {
    /** The one mapping from an extracted entity to its action. Total: never null. */
    fun forEntity(entity: ExtractedEntity): EntityAction = when (entity.type) {
        EntityType.DATE_TIME -> {
            val resolution = requireNotNull(entity.dateTime) {
                "the entity factory guarantees a resolution for DATE_TIME entities"
            }
            EntityAction.CalendarEvent(
                startMs = resolution.startMs,
                endMs = resolution.endMs,
                allDay = !resolution.hasExplicitTime,
            )
        }
        EntityType.ADDRESS -> EntityAction.OpenMap(query = entity.coveredText)
        EntityType.PHONE -> EntityAction.DialPhoneNumber(
            number = requireNotNull(entity.normalizedValue) {
                "the entity factory guarantees a normalized value for PHONE entities"
            },
        )
        EntityType.EMAIL -> EntityAction.WriteEmail(
            address = requireNotNull(entity.normalizedValue) {
                "the entity factory guarantees a normalized value for EMAIL entities"
            },
        )
        EntityType.URL -> EntityAction.OpenUrl(
            url = requireNotNull(entity.normalizedValue) {
                "the entity factory guarantees a normalized value for URL entities"
            },
        )
    }
}
