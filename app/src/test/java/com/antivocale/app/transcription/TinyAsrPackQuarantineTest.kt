package com.antivocale.app.transcription

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * TASK-1409 B2 (criterion 3): the set-aside store's own laws, on the real
 * SharedPreferences Robolectric serves (the JVM orchestrator suites cannot
 * exercise the store through their relaxed context mocks).
 */
@RunWith(RobolectricTestRunner::class)
class TinyAsrPackQuarantineTest {

    private lateinit var context: Context

    /** TASK-1419: this class builds on a sweep-consumed store; see the rule. */
    @get:Rule
    val startupSweepBarrier = com.antivocale.app.testing.StartupSweepBarrierRule()

    @Before
    fun setUp() {
        // The real catalog (from the repo tree): the key derivation reads
        // the variant's pin set for a RECOGNIZED dir name, and the pinned
        // key form is part of what these tests exercise.
        seedCatalogForTest()
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("tinyasr_pack_quarantine", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private val packDir: String
        get() = File(context.filesDir, "tinyasr/tinyasr-en-es-it-pt").absolutePath

    @Test
    fun `quarantine marks the pack for this version and lift removes it`() {
        assertFalse(TinyAsrPackQuarantine.isQuarantined(context, packDir))
        TinyAsrPackQuarantine.quarantine(context, packDir)
        assertTrue("the pack is set aside after the crash", TinyAsrPackQuarantine.isQuarantined(context, packDir))
        TinyAsrPackQuarantine.lift(context, packDir)
        assertFalse("the user's explicit command lifts the set-aside",
            TinyAsrPackQuarantine.isQuarantined(context, packDir))
    }

    // TASK-1409 B2-fix (rule 1, below API 30): ApplicationExitInfo needs
    // R, so the marker alone cannot separate an abort from a swipe; TWO
    // consecutive deaths naming the SAME pack are the requirement.

    @Test
    fun `one marker death does not quarantine, two consecutive do`() {
        assertFalse("first death: one swipe is still possible",
            TinyAsrPackQuarantine.noteMarkerDeathAtColdStart(context, packDir))
        assertFalse(TinyAsrPackQuarantine.isQuarantined(context, packDir))
        assertTrue("second consecutive death: the pack is the suspect",
            TinyAsrPackQuarantine.noteMarkerDeathAtColdStart(context, packDir))
        assertTrue("quarantined on the second death",
            TinyAsrPackQuarantine.isQuarantined(context, packDir))
    }

    @Test
    fun `a different pack or an evidence-free start resets the streak`() {
        TinyAsrPackQuarantine.noteMarkerDeathAtColdStart(context, packDir)
        // A cold start whose evidence names another pack: the streak restarts.
        assertFalse(TinyAsrPackQuarantine.noteMarkerDeathAtColdStart(context,
            File(context.filesDir, "tinyasr/tinyasr-en").absolutePath))
        assertFalse(TinyAsrPackQuarantine.isQuarantined(context, packDir))
        // And an explicit reset (no tinyasr marker at all) clears it too.
        TinyAsrPackQuarantine.clearMarkerStreak(context)
        assertFalse(TinyAsrPackQuarantine.noteMarkerDeathAtColdStart(context, packDir) ||
            TinyAsrPackQuarantine.isQuarantined(context, packDir))
    }

    @Test
    fun `quarantine never duplicates the same key`() {
        TinyAsrPackQuarantine.quarantine(context, packDir)
        TinyAsrPackQuarantine.quarantine(context, packDir)
        val keys = TinyAsrPackQuarantine.read(context).filter { it.contains(packDir) }
        assertEquals("one key per pack, the B2 store is insertion-ordered",
            1, keys.size)
    }

    @Test
    fun `a different version code is not set aside`() {
        TinyAsrPackQuarantine.quarantine(context, packDir)
        val key = TinyAsrPackQuarantine.read(context).single()
        // The key carries the CURRENT version code; a key written under a
        // different one (an app update happened in between) can never match
        // the read's needle.
        val otherVersion = key.substringBeforeLast('|') + "|999999"
        val rewritten = context.getSharedPreferences("tinyasr_pack_quarantine", Context.MODE_PRIVATE)
        rewritten.edit().putString("packs", otherVersion).commit()
        assertFalse("an other-version key never answers the current read",
            TinyAsrPackQuarantine.isQuarantined(context, packDir))
    }

    @Test
    fun `lift matches by dir regardless of pins and version`() {
        TinyAsrPackQuarantine.quarantine(context, packDir)
        val key = TinyAsrPackQuarantine.read(context).single()
        // Simulate the same dir under an older version's key: the lift
        // (a re-download after an update, say) must still clear it.
        val stale = key.substringBefore('|') + "|stalepins|1"
        context.getSharedPreferences("tinyasr_pack_quarantine", Context.MODE_PRIVATE)
            .edit().putString("packs", listOf(key, stale).joinToString("\n")).commit()
        TinyAsrPackQuarantine.lift(context, packDir)
        assertTrue("every key naming the dir is gone",
            TinyAsrPackQuarantine.read(context).isEmpty())
    }

    @Test
    fun `the store keeps at most the newest four keys`() {
        // TASK-1409 B2-fix (rule 3): distinct dirs bound the store; the
        // old shape (repeated quarantines of the SAME dir appending
        // copies) was the duplication the dedupe removes. Five distinct
        // packs, newest wins.
        val dirs = (1..5).map { File(context.filesDir, "tinyasr/tinyasr-zh$it").absolutePath }
        dirs.forEach { TinyAsrPackQuarantine.quarantine(context, it) }
        val kept = TinyAsrPackQuarantine.read(context)
        assertEquals(TinyAsrPackQuarantine.MAX_ENTRIES, kept.size)
        assertTrue("the newest write survives", kept.last().startsWith(dirs.last()))
    }

    @Test
    fun `the simulated crash marker is one-shot`() {
        val dir = File(context.filesDir, "tinyasr/tinyasr-el").absolutePath
        TinyAsrPackQuarantine.simulateNativeCrash(context, dir)
        assertEquals("the first consume answers the planted dir", dir,
            TinyAsrPackQuarantine.consumeSimulatedNativeCrash(context))
        assertEquals("the marker is spent", null,
            TinyAsrPackQuarantine.consumeSimulatedNativeCrash(context))
    }

    @Test
    fun `a degraded pin segment still answers quarantined by dir and version`() {
        TinyAsrPackQuarantine.quarantine(context, packDir)
        val key = TinyAsrPackQuarantine.read(context).single()
        // The write carried pins; a read whose catalog degraded derives an
        // empty pin segment. Fail safe: the dir+version match suffices.
        val degraded = key.substringBefore('|') + "||" + key.substringAfterLast('|')
        context.getSharedPreferences("tinyasr_pack_quarantine", Context.MODE_PRIVATE)
            .edit().putString("packs", degraded).commit()
        assertTrue("a maybe must not reload the pack",
            TinyAsrPackQuarantine.isQuarantined(context, packDir))
    }
}
