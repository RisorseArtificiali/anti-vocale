package com.antivocale.app.data.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TASK-1226 slice 2 (AC#3, RICONOSCERE): the PURE core of the revision
 * probe. Remote metadata plus the slice-1 acceptable-sha set (current pin
 * first, then the shipped history) decides Unchanged / NewRevision /
 * Unknown without touching the network. Every branch the dispatch names
 * is pinned here: unchanged, new revision, a match against a HISTORY row
 * (not a new revision), missing identifier, and equal size with a
 * different identifier.
 */
class RevisionProbeTest {

    private val current = "c".repeat(64)
    private val superseded = "b".repeat(64)
    private val novel = "d".repeat(64)
    private val acceptable = listOf(current, superseded)

    private fun quoted(value: String) = "\"$value\""

    // ---- evaluate ----

    @Test
    fun `remote content matching the current pin is unchanged`() {
        assertEquals(
            RevisionProbeResult.Unchanged,
            RevisionProbe.evaluate(
                RevisionProbe.RemoteFileMetadata(current, 882474748L), acceptable))
    }

    @Test
    fun `remote content matching a superseded history row is unchanged`() {
        assertEquals(
            RevisionProbeResult.Unchanged,
            RevisionProbe.evaluate(
                RevisionProbe.RemoteFileMetadata(superseded, 1L), acceptable))
    }

    @Test
    fun `remote content matching no acceptable sha is a new revision carrying size and id`() {
        val result = RevisionProbe.evaluate(
            RevisionProbe.RemoteFileMetadata(novel, 999L), acceptable)
        assertEquals(RevisionProbeResult.NewRevision(999L, novel), result)
    }

    @Test
    fun `equal size with a different identifier is still a new revision`() {
        val result = RevisionProbe.evaluate(
            RevisionProbe.RemoteFileMetadata(novel, 882474748L), acceptable)
        assertEquals(RevisionProbeResult.NewRevision(882474748L, novel), result)
    }

    @Test
    fun `a new revision without a remote size reports a null size`() {
        val result = RevisionProbe.evaluate(
            RevisionProbe.RemoteFileMetadata(novel, null), acceptable)
        assertEquals(RevisionProbeResult.NewRevision(null, novel), result)
    }

    @Test
    fun `a mixed case remote sha reports a lowercased new revision id`() {
        val result = RevisionProbe.evaluate(
            RevisionProbe.RemoteFileMetadata(novel.uppercase(), 1L), acceptable)
        assertEquals(RevisionProbeResult.NewRevision(1L, novel), result)
    }

    @Test
    fun `a missing identifier is unknown even when a size is present`() {
        assertEquals(
            RevisionProbeResult.Unknown,
            RevisionProbe.evaluate(RevisionProbe.RemoteFileMetadata(null, 5L), acceptable))
    }

    @Test
    fun `a blank identifier is unknown, never an empty new revision`() {
        assertEquals(
            RevisionProbeResult.Unknown,
            RevisionProbe.evaluate(RevisionProbe.RemoteFileMetadata("  ", 5L), acceptable))
    }

    @Test
    fun `an unpinned file with no acceptable shas is unknown`() {
        assertEquals(
            RevisionProbeResult.Unknown,
            RevisionProbe.evaluate(
                RevisionProbe.RemoteFileMetadata(novel, 5L), emptyList()))
    }

    @Test
    fun `identifier comparison is case insensitive in both directions`() {
        assertEquals(
            RevisionProbeResult.Unchanged,
            RevisionProbe.evaluate(
                RevisionProbe.RemoteFileMetadata(current.uppercase(), 1L),
                listOf(current)))
        assertEquals(
            RevisionProbeResult.Unchanged,
            RevisionProbe.evaluate(
                RevisionProbe.RemoteFileMetadata(current, 1L),
                listOf(current.uppercase())))
    }

    // ---- parseContentSha256 ----

    @Test
    fun `a quoted 64 hex linked etag parses to the bare lowercase sha`() {
        assertEquals(
            "a1".repeat(32),
            RevisionProbe.parseContentSha256(quoted("A1".repeat(32))))
    }

    @Test
    fun `a weak quoted etag prefix is stripped like the plain quotes`() {
        assertEquals(
            "a1".repeat(32),
            RevisionProbe.parseContentSha256("W/" + quoted("a1".repeat(32))))
    }

    @Test
    fun `a missing or blank linked etag parses to null`() {
        assertNull(RevisionProbe.parseContentSha256(null))
        assertNull(RevisionProbe.parseContentSha256(""))
        assertNull(RevisionProbe.parseContentSha256("  "))
    }

    @Test
    fun `a non sha256 etag is not a content sha`() {
        // A git blob oid (40 hex), a right-length non-hex value, or a weak
        // string never compares with sha256 pins.
        assertNull(RevisionProbe.parseContentSha256(quoted("f".repeat(40))))
        assertNull(RevisionProbe.parseContentSha256(quoted("g".repeat(64))))
        assertNull(RevisionProbe.parseContentSha256("W/\"weak-string\""))
    }

    // ---- branchUrlFor (TASK-1409) ----

    @Test
    fun `a variant url source pinned to a commit revision has no branch form`() {
        // The TinyASR pack's template resolves at a frozen commit, never
        // main: no update offers, no main-by-the-side-door (and the twin
        // swap does not understand gunzip entries).
        val variant = com.antivocale.app.data.catalog.CatalogVariant(
            name = "v",
            dirName = "tinyasr-test",
            estimatedSizeMB = 1,
            source = com.antivocale.app.data.catalog.CatalogSource(
                kind = "url",
                template = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/" +
                    "0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/{file}"),
            files = listOf(com.antivocale.app.data.catalog.CatalogFile(
                name = "en-es-it-pt.tzf.gz", sha256 = "0".repeat(64))))
        assertNull(RevisionProbe.branchUrlFor(variant, variant.files.single()))
    }

    @Test
    fun `a file-level frozen url keeps the task-1226 branch rewrite`() {
        val variant = com.antivocale.app.data.catalog.CatalogVariant(
            name = "v",
            dirName = "d",
            estimatedSizeMB = 1,
            source = com.antivocale.app.data.catalog.CatalogSource(
                kind = "huggingface", repo = "o/r"),
            files = listOf(com.antivocale.app.data.catalog.CatalogFile(
                name = "f.onnx",
                url = "https://huggingface.co/o/r/resolve/" + "9".repeat(40) + "/f.onnx")))
        assertEquals(
            "https://huggingface.co/o/r/resolve/main/f.onnx",
            RevisionProbe.branchUrlFor(variant, variant.files.single()))
    }

    // ---- branchUrl ----

    @Test
    fun `a branch url stays on the branch`() {
        assertEquals(
            "https://huggingface.co/o/r/resolve/main/sub/f.onnx",
            RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/main/sub/f.onnx"))
    }

    @Test
    fun `an immutable 40 hex commit revision is rewritten to the branch`() {
        assertEquals(
            "https://huggingface.co/o/r/resolve/main/f.onnx",
            RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/" + "9".repeat(40) + "/f.onnx"))
    }

    @Test
    fun `an immutable 64 hex commit revision is rewritten to the branch`() {
        assertEquals(
            "https://huggingface.co/o/r/resolve/main/f.onnx",
            RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/" + "9".repeat(64) + "/f.onnx"))
    }

    @Test
    fun `a tag or named branch revision has no branch form`() {
        assertNull(RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/v1.2/f.onnx"))
        assertNull(RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/dev/f.onnx"))
    }

    @Test
    fun `a query survives the rewrite`() {
        assertEquals(
            "https://huggingface.co/o/r/resolve/main/f.onnx?download=true",
            RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/" + "9".repeat(40) + "/f.onnx?download=true"))
    }

    @Test
    fun `a url without a resolve segment has no branch form`() {
        assertNull(RevisionProbe.branchUrl("https://raw.githubusercontent.com/o/r/main/f.onnx"))
        assertNull(RevisionProbe.branchUrl("https://cdn.hebrish.app/models/f.cact"))
        assertNull(RevisionProbe.branchUrl("https://huggingface.co/o/r/resolve/onlyrevision"))
    }
}
