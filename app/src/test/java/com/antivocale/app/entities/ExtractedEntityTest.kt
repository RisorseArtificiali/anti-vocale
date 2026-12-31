package com.antivocale.app.entities

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * TASK-1125 slice 1: the substring law and the payload shape rules of the
 * extraction model. coveredText is derived, never supplied, so the pins here
 * are the structural guarantee the task's criterion 4 demands of every
 * future engine: an entity whose text is not the transcript at the declared
 * interval cannot exist.
 */
class ExtractedEntityTest {

    private val transcript = "Ci vediamo domani alle cinque, chiama il 347 5550142"

    @Test
    fun coveredTextIsDerivedFromTheTranscriptAtTheDeclaredInterval() {
        val entity = ExtractedEntity.create(
            transcript = transcript,
            start = 11,
            end = 17,
            type = EntityType.DATE_TIME,
            dateTime = ResolvedDateTime(0L, null, hasExplicitTime = true),
        )!!
        assertEquals("domani", entity.coveredText)
        assertEquals(transcript.substring(entity.start, entity.end), entity.coveredText)
    }

    @Test
    fun invalidIntervalsAreRefused() {
        assertNull(ExtractedEntity.create(transcript, -1, 5, EntityType.ADDRESS))
        assertNull(ExtractedEntity.create(transcript, 5, 5, EntityType.ADDRESS))
        assertNull(ExtractedEntity.create(transcript, 5, 2, EntityType.ADDRESS))
        assertNull(ExtractedEntity.create(transcript, 0, transcript.length + 1, EntityType.ADDRESS))
    }

    @Test
    fun blankCoveredTextIsRefused() {
        assertNull(ExtractedEntity.create("a  b", 1, 2, EntityType.ADDRESS))
    }

    @Test
    fun dateTimeBelongsToDateTimeEntitiesAlone() {
        val resolution = ResolvedDateTime(10L, null, hasExplicitTime = false)
        assertNull(ExtractedEntity.create(transcript, 0, 6, EntityType.ADDRESS, dateTime = resolution))
        assertNull(ExtractedEntity.create(transcript, 0, 6, EntityType.DATE_TIME))
        val entity = ExtractedEntity.create(transcript, 0, 6, EntityType.DATE_TIME, dateTime = resolution)!!
        assertEquals(resolution, entity.dateTime)
    }

    @Test
    fun contactTypesRequireANormalizedValueAndRefuseAResolution() {
        val resolution = ResolvedDateTime(10L, null, hasExplicitTime = false)
        for (type in listOf(EntityType.PHONE, EntityType.EMAIL, EntityType.URL)) {
            assertNull(ExtractedEntity.create(transcript, 0, 6, type))
            assertNull(ExtractedEntity.create(transcript, 0, 6, type, normalizedValue = "x", dateTime = resolution))
            assertEquals("x", ExtractedEntity.create(transcript, 0, 6, type, normalizedValue = "x")!!.normalizedValue)
        }
    }

    @Test
    fun addressCarriesNoPayload() {
        assertNull(ExtractedEntity.create(transcript, 0, 6, EntityType.ADDRESS, normalizedValue = "x"))
        val entity = ExtractedEntity.create(transcript, 0, 6, EntityType.ADDRESS)!!
        assertNull(entity.normalizedValue)
        assertNull(entity.dateTime)
    }

    /**
     * TASK-1125 slice 2: create is the ONLY construction path. The slice 1
     * review found the data class constructor and copy() public, so the
     * substring law was a factory convention, not a structure. This pin
     * survives refactors: whatever form the type takes, no public
     * constructor and no public copy may exist (a public copy() on a
     * private-constructor data class is the classic Kotlin hole, closed
     * here by ConsistentCopyVisibility). Synthetic members are excluded
     * because they are compiler plumbing no Kotlin or Java source can
     * reach: this class's compiled bytecode carries a public synthetic
     * DefaultConstructorMarker delegating constructor (observed with
     * javap on the built class), but the marker type has no public
     * constructor of its own, so calling that path needs the same
     * privileged reflection that would reach the private constructor
     * directly.
     */
    @Test
    fun createIsTheOnlyConstructionPath() {
        assertTrue(
            "no public constructor may exist",
            ExtractedEntity::class.java.declaredConstructors.none {
                !it.isSynthetic && Modifier.isPublic(it.modifiers)
            },
        )
        assertTrue(
            "no public copy may exist",
            ExtractedEntity::class.java.declaredMethods.none {
                it.name == "copy" && !it.isSynthetic && Modifier.isPublic(it.modifiers)
            },
        )
    }
}
