package com.antivocale.app.transcription.diarization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-670 (GH #83): threshold behavior and the cluster-naming path. The
 * embedder is a fake (identity lookup by marker), so these tests pin the
 * DECISIONS, not the native extractor.
 */
class SpeakerNamerTest {

    private fun identity(name: String, vararg values: Float): SpeakerIdentity =
        SpeakerIdentity(id = name, name = name, embedding = values, sampleSeconds = 5f)

    private val alice = identity("Alice", 1f, 0f)
    private val bob = identity("Bob", 0f, 1f)

    // --- cosineSimilarity ---

    @Test
    fun `identical vectors score one and opposite vectors score minus one`() {
        assertEquals(1f, SpeakerNamer.cosineSimilarity(floatArrayOf(1f, 2f), floatArrayOf(1f, 2f))!!, 1e-6f)
        assertEquals(-1f, SpeakerNamer.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(-1f, 0f))!!, 1e-6f)
        assertEquals(0f, SpeakerNamer.cosineSimilarity(floatArrayOf(1f, 0f), floatArrayOf(0f, 1f))!!, 1e-6f)
    }

    @Test
    fun `a dimension mismatch or zero vector has no similarity, never a match`() {
        assertNull(SpeakerNamer.cosineSimilarity(floatArrayOf(1f), floatArrayOf(1f, 2f)))
        assertNull(SpeakerNamer.cosineSimilarity(floatArrayOf(0f, 0f), floatArrayOf(1f, 2f)))
    }

    // --- bestMatch: match / no-match / borderline ---

    @Test
    fun `a similarity above the threshold matches`() {
        val query = floatArrayOf(0.99f, 0.14f) // cos ~ 0.99 with Alice
        assertEquals("Alice", SpeakerNamer.bestMatch(query, listOf(alice, bob))?.name)
    }

    @Test
    fun `a similarity below the threshold matches nobody`() {
        val query = floatArrayOf(1f, 1f).let { v -> // 45 degrees from both
            FloatArray(v.size) { i -> v[i] / kotlin.math.sqrt(2f) }
        }
        // cos(45deg) ~ 0.707 > 0.60 default; force a high threshold to pin
        // the no-match arm instead of relying on the default's value.
        assertNull(SpeakerNamer.bestMatch(query, listOf(alice, bob), threshold = 0.9f))
    }

    @Test
    fun `an exact tie is ambiguous and the boundary stays inclusive`() {
        // TASK-1070: the margin rule replaced the first-listed tie rule;
        // two prints the query cannot tell apart are the wrong-name case
        // the house rule forbids, so an exact tie names NOTHING. The
        // boundary semantics stay: a similarity exactly AT the threshold
        // still matches when no runner-up competes.
        val threshold = 0.6f
        val sine = kotlin.math.sqrt(1f - threshold * threshold)
        val query = floatArrayOf(threshold, sine) // unit vector, cos = 0.6 with (1,0)
        assertEquals("the boundary stays inclusive",
            "Alice", SpeakerNamer.bestMatch(query, listOf(alice), threshold)?.name)
        val bob = alice.copy(name = "Bob") // same embedding: an exact tie
        assertNull("a tie names nobody",
            SpeakerNamer.bestMatch(query, listOf(alice, bob), threshold))
    }

    // --- bestMatch: the TASK-1070 margin rule ---

    @Test
    fun `a near-tie within the margin names nobody even above the threshold`() {
        // The probe's observed inversion shape: a cross print outscoring
        // the true print by +0.013 while both clear 0.60. Query (1,0);
        // Alice's print scores 0.88, Bob's 0.87: gap 0.01 < 0.09.
        val aliceClose = identity("Alice", 0.88f, 0.475f)
        val bobClose = identity("Bob", 0.87f, 0.4930f)
        assertNull(SpeakerNamer.bestMatch(floatArrayOf(1f, 0f), listOf(aliceClose, bobClose)))
    }

    @Test
    fun `a true pair with a clear margin still names`() {
        // The probe's canonical true margins were +0.34 and +0.092; 0.95
        // vs 0.80 is the comfortable shape that must keep naming.
        val aliceTrue = identity("Alice", 0.95f, 0.3122f)
        val bobTrue = identity("Bob", 0.80f, 0.60f)
        assertEquals("Alice",
            SpeakerNamer.bestMatch(floatArrayOf(1f, 0f), listOf(bobTrue, aliceTrue))?.name)
    }

    @Test
    fun `a gap of exactly the margin still names`() {
        // Inclusive boundary on the margin rule, mirroring the threshold's.
        // The gap is COMPUTED from the same vectors the assertion uses, so
        // float rounding in the unit-vector construction cannot quietly
        // move the case off the boundary.
        val query = floatArrayOf(1f, 0f)
        val aliceTrue = identity("Alice", 0.95f, 0.3122f)
        val bobTrue = identity("Bob", 0.86f, 0.5103f)
        val gap = SpeakerNamer.cosineSimilarity(query, aliceTrue.embedding)!! -
            SpeakerNamer.cosineSimilarity(query, bobTrue.embedding)!!
        assertEquals("Alice", SpeakerNamer.bestMatch(query, listOf(aliceTrue, bobTrue), margin = gap)?.name)
        assertNull(SpeakerNamer.bestMatch(query, listOf(aliceTrue, bobTrue), margin = gap + 1e-4f))
    }

    @Test
    fun `a runner-up below the threshold still counts against the winner`() {
        // TASK-1070 quality review: the runner-up is the second-best
        // COMPARABLE identity whether or not it reaches the gate. A noisy
        // enrolled neighbor at 0.55 against a winner at 0.62 is exactly
        // the ambiguity the rule refuses to guess on: no name.
        val winner = identity("Alice", 0.62f, 0.7846f) // cos 0.62 with (1,0)
        val neighbor = identity("Bob", 0.55f, 0.8352f) // cos 0.55
        assertNull(SpeakerNamer.bestMatch(floatArrayOf(1f, 0f), listOf(winner, neighbor)))
    }

    @Test
    fun `the same voice enrolled under two names names nothing`() {
        // A duplicate enrollment puts the runner-up AT the winner's score,
        // gap 0: the query cannot tell the two entries apart, so no name
        // (the store keys by id; nothing prevents the same clip twice).
        val alice = identity("Alice", 0.95f, 0.3122f)
        val alias = identity("Ali", 0.95f, 0.3122f)
        assertNull(SpeakerNamer.bestMatch(floatArrayOf(1f, 0f), listOf(alice, alias)))
    }

    @Test
    fun `the best of several above-threshold identities wins`() {
        // Closer to Alice than to Bob.
        val query = floatArrayOf(0.95f, 0.31f)
        assertEquals("Alice", SpeakerNamer.bestMatch(query, listOf(bob, alice))?.name)
    }

    // --- nameClusters: the diarization-time path ---

    private fun seg(startSec: Float, endSec: Float, speaker: Int) =
        DiarizedSegment(startSec, endSec, speaker, null)

    @Test
    fun `a matched cluster is named and an unrecognized cluster stays out`() {
        val segments = listOf(
            seg(0f, 4f, 0), // an unrecognized voice
            seg(5f, 9f, 1), // Bob's span
        )
        val samples = FloatArray(16_000 * 10)
        samples[0] = 1f // marker: the first embed call is cluster 0's slice
        // Cluster 0 embeds at 45 degrees from both identities (cos ~0.707),
        // cluster 1 embeds as Bob exactly; at threshold 0.8 only Bob clears.
        val embed: (FloatArray, Int) -> FloatArray = { buffer, _ ->
            if (buffer.first() == 1f) {
                FloatArray(2) { 1f / kotlin.math.sqrt(2f) }
            } else {
                floatArrayOf(0f, 1f)
            }
        }
        val names = SpeakerNamer.nameClusters(
            segments, samples, 16_000, listOf(alice, bob), embed = embed, threshold = 0.8f)

        assertEquals(mapOf(1 to "Bob"), names)
    }

    @Test
    fun `the fake embedder keyed on content separates the clusters`() {
        val segments = listOf(seg(0f, 4f, 0), seg(5f, 9f, 1))
        // 10 s of samples; speaker 0 talks in 0..4 s, speaker 1 in 5..9 s.
        val samples = FloatArray(16_000 * 10)
        samples[0] = 1f // speaker 0's marker in their slice
        val embed: (FloatArray, Int) -> FloatArray = { buffer, _ ->
            if (buffer.first() == 1f) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
        }
        val names = SpeakerNamer.nameClusters(
            segments, samples, 16_000, listOf(alice, bob), embed = embed)

        assertEquals(mapOf(0 to "Alice", 1 to "Bob"), names)
    }

    @Test
    fun `a cluster under the speech floor is never embedded`() {
        val segments = listOf(seg(0f, 0.5f, 0)) // 0.5 s < MIN_CLUSTER_SECONDS
        var embedCalls = 0
        val embed: (FloatArray, Int) -> FloatArray = { _, _ -> embedCalls++; floatArrayOf(1f, 0f) }

        val names = SpeakerNamer.nameClusters(
            segments, FloatArray(16_000), 16_000, listOf(alice), embed = embed)

        assertTrue(names.isEmpty())
        assertEquals(0, embedCalls)
    }

    @Test
    fun `an extraction failure on one cluster leaves the others named`() {
        val segments = listOf(seg(0f, 4f, 0), seg(5f, 9f, 1))
        val embed: (FloatArray, Int) -> FloatArray = { buffer, _ ->
            if (buffer.first() == 1f) throw IllegalStateException("native boom")
            floatArrayOf(0f, 1f)
        }
        val samples = FloatArray(16_000 * 10)
        samples[0] = 1f

        val names = SpeakerNamer.nameClusters(
            segments, samples, 16_000, listOf(alice, bob), embed = embed)

        assertEquals(mapOf(1 to "Bob"), names)
    }

    @Test
    fun `no enrolled identities names nothing`() {
        val segments = listOf(seg(0f, 4f, 0))
        val names = SpeakerNamer.nameClusters(
            segments, FloatArray(16_000 * 5), 16_000, emptyList(),
            embed = { _, _ -> floatArrayOf(1f) })
        assertTrue(names.isEmpty())
    }

    @Test
    fun `a dimension-mismatched enrollment never matches`() {
        // The enrolled embedding lives in another model's space (dim 3 vs 2).
        val foreign = identity("Foreign", 0.5f, 0.5f, 0.7f)
        val segments = listOf(seg(0f, 4f, 0))
        val names = SpeakerNamer.nameClusters(
            segments, FloatArray(16_000 * 5), 16_000, listOf(foreign),
            embed = { _, _ -> floatArrayOf(1f, 0f) })
        assertTrue(names.isEmpty())
    }

    @Test
    fun `slices are clamped to the buffer's real extent`() {
        // Segments past the buffer's end must not throw or wrap around.
        val segments = listOf(seg(0f, 2f, 0), seg(100f, 200f, 0))
        val names = SpeakerNamer.nameClusters(
            segments, FloatArray(16_000 * 3), 16_000, listOf(alice),
            embed = { _, _ -> floatArrayOf(1f, 0f) })
        assertEquals(mapOf(0 to "Alice"), names)
    }

    @Test
    fun `centroids name matched clusters under the same floor, threshold, and margin`() {
        val segments = listOf(
            DiarizedSegment(0f, 5f, 0, null),
            DiarizedSegment(5f, 9f, 1, null),
            // Under the 1 s speech floor: never named, even on a perfect match.
            DiarizedSegment(9f, 9.5f, 2, null),
            DiarizedSegment(10f, 15f, 3, null),
        )
        val centroids = mapOf(
            0 to floatArrayOf(0.9f, 0.1f),
            1 to floatArrayOf(0.5f, 0.5f), // cosine 0.71 to BOTH: an exact tie, TASK-1070 names nothing
            2 to floatArrayOf(0f, 1f),
            3 to floatArrayOf(-1f, 0.2f), // nobody at or above 0.60
        )
        assertEquals(
            mapOf(0 to "Alice"),
            SpeakerNamer.nameCentroids(segments, centroids, listOf(alice, bob)),
        )
    }

    @Test
    fun `a cluster without a centroid or without identities stays generic`() {
        val segments = listOf(DiarizedSegment(0f, 5f, 0, null), DiarizedSegment(5f, 9f, 1, null))
        assertEquals(
            mapOf(1 to "Bob"),
            SpeakerNamer.nameCentroids(segments, mapOf(1 to floatArrayOf(0f, 1f)), listOf(alice, bob)),
        )
        assertTrue(SpeakerNamer.nameCentroids(segments, mapOf(0 to floatArrayOf(1f, 0f)), emptyList()).isEmpty())
    }
}
