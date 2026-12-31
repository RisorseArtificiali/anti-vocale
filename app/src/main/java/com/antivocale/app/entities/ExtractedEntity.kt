package com.antivocale.app.entities

/**
 * TASK-1125 slice 1: the pure extraction result model. One [ExtractedEntity]
 * is ONE actionable mention found in a transcript: what it is ([type]), where
 * it is ([start], [end], half-open, into the transcript the extraction ran
 * on), the exact text covered, and the payload the mention carries (a
 * normalized contact value, a resolved date and time, or neither for the
 * address type that a later model-backed slice owns).
 *
 * THE SUBSTRING LAW (the task's criterion 4, made structural): [coveredText]
 * is never a free field. The only construction path reachable from outside
 * is [create], which derives it as transcript.substring(start, end), so no
 * engine (grammar today, Gemma tomorrow) can surface an entity whose text
 * is not a substring of the transcript at the declared interval. An engine
 * with an invalid interval gets null and drops the candidate. The same
 * factory refuses payload shapes that do not belong to the type, so a phone
 * without a normalized number or a date without a resolution is
 * unrepresentable.
 *
 * SLICE 2 closure: the constructor is private and the data class carries
 * [ConsistentCopyVisibility], so the generated copy() is private too and
 * cannot be used to build an entity the factory never vetted (a public
 * copy() on a private-constructor data class is the classic Kotlin
 * encapsulation hole; the coordinator's slice 1 review caught it open).
 * The class stays a data class for the generated equals, hashCode and
 * toString, which tests and future callers use; the reflection test pins
 * that no public constructor and no public copy survives a refactor.
 *
 * Pure JVM: no Android import, no clock, no locale machinery. The reference
 * time and zone arrive through [ExtractionContext] at the grammar seam; this
 * type only carries results.
 */
enum class EntityType { DATE_TIME, PHONE, EMAIL, URL, ADDRESS }

/**
 * The resolved moment of a date or time mention, in epoch millis. [startMs]
 * is always present; [endMs] is null for a point in time (domani alle cinque)
 * and set for an interval (tra le dieci e mezzogiorno, la settimana prossima).
 * [hasExplicitTime] answers whether the mention itself carried a clock time:
 * true for every mention with hours in it, false for day-level mentions
 * (domani, il 14 gennaio, domenica ventidue), whose [startMs] is the start of
 * the resolved day. The calendar action reads this flag to choose a timed
 * event against an all-day one.
 */
data class ResolvedDateTime(
    val startMs: Long,
    val endMs: Long?,
    val hasExplicitTime: Boolean,
)

@ConsistentCopyVisibility
data class ExtractedEntity private constructor(
    val type: EntityType,
    val start: Int,
    val end: Int,
    val coveredText: String,
    val normalizedValue: String?,
    val dateTime: ResolvedDateTime?,
) {
    companion object {
        /**
         * The only construction path (see the class KDoc for the substring
         * law). Returns null when the interval is not a valid non-empty
         * in-bounds span of [transcript], when the covered text is blank, or
         * when the payload does not match the type: a resolved [dateTime]
         * belongs to [EntityType.DATE_TIME] alone, and [normalizedValue] is
         * required for PHONE, EMAIL and URL, refused for DATE_TIME and
         * ADDRESS.
         */
        fun create(
            transcript: String,
            start: Int,
            end: Int,
            type: EntityType,
            normalizedValue: String? = null,
            dateTime: ResolvedDateTime? = null,
        ): ExtractedEntity? {
            if (start !in 0 until end || end > transcript.length) return null
            val covered = transcript.substring(start, end)
            if (covered.isBlank()) return null
            val payloadOk = when (type) {
                EntityType.DATE_TIME -> dateTime != null && normalizedValue == null
                EntityType.PHONE, EntityType.EMAIL, EntityType.URL -> normalizedValue != null && dateTime == null
                EntityType.ADDRESS -> normalizedValue == null && dateTime == null
            }
            if (!payloadOk) return null
            return ExtractedEntity(
                type = type,
                start = start,
                end = end,
                coveredText = covered,
                normalizedValue = normalizedValue,
                dateTime = dateTime,
            )
        }
    }
}
