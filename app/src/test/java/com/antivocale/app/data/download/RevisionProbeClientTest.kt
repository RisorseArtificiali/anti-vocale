package com.antivocale.app.data.download

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * TASK-1226 slice 2 (AC#3, RICONOSCERE): the network executor against a
 * MockWebServer fake (no real network in tests). The contract under test
 * mirrors what the ONE real tokenless HEAD on the live Hub confirmed on
 * 2026-12-26: the metadata rides the 302 redirect response itself
 * (X-Linked-Etag = quoted sha256, X-Linked-Size), the redirect is NOT
 * followed, and every failure arm (auth wall, dead connection, missing
 * headers) collapses to a null or unusable metadata result so the pure
 * core answers Unknown.
 */
class RevisionProbeClientTest {

    private lateinit var server: MockWebServer
    private lateinit var probe: RevisionProbeClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        probe = RevisionProbeClient()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(path: String = "/o/r/resolve/main/f.onnx"): String =
        server.url(path).toString()

    /** The Hub's metadata-bearing redirect: the 302 every LFS file answers with. */
    private fun hubRedirect(etag: String? = quoted("a1".repeat(32)), size: String? = "882474748") =
        MockResponse().apply {
            setResponseCode(302)
            addHeader("Location", "https://cdn.example.com/f.onnx")
            etag?.let { addHeader("X-Linked-Etag", it) }
            size?.let { addHeader("X-Linked-Size", it) }
            addHeader("X-Repo-Commit", "9".repeat(40))
        }

    private fun quoted(value: String) = "\"$value\""

    @Test
    fun `a hub redirect carries the linked etag and size without following it`() = runTest {
        server.enqueue(hubRedirect())

        val metadata = probe.fetchMetadata(url())

        assertEquals(RevisionProbe.RemoteFileMetadata("a1".repeat(32), 882474748L), metadata)
        // The metadata IS the redirect response: no second request to the CDN.
        assertEquals(1, server.requestCount)
        val recorded = server.takeRequest()
        assertEquals("HEAD", recorded.method)
        // Privacy pin: the probe sends no credential, ever (gated repos will
        // answer 401 upstream, which maps to Unknown).
        assertNull(recorded.getHeader("Authorization"))
        assertNull(recorded.getHeader("Cookie"))
    }

    /**
     * The header shape CAPTURED by the one real tokenless HEAD on
     * 2026-12-26 (models_catalog pantinor/parakeet-tdt-0.6b-v3-smoothquant
     * encoder.int8.onnx at resolve/main): a quoted lowercase-hex
     * X-Linked-Etag byte-identical to the catalog's pinned sha256, a plain
     * decimal X-Linked-Size, an X-Repo-Commit, and a 302 to the CDN (the
     * signed location is trimmed here to its host; the signature is
     * time-scoped and carries nothing of ours). Pinned so a Hub-side drift
     * (header renamed, quoting changed) fails this test instead of
     * silently degrading every probe to Unknown.
     */
    @Test
    fun `the live hub capture of 2026-12-26 parses into pinned metadata`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(302)
                .addHeader("Location", "https://us.aws.cdn.hf.co/xet-bridge-us/trimmed")
                .addHeader("X-Linked-Etag", quoted("1db13b37849829eecce166bf2e1c7d4d334ceed9e3b9b95c515188dd870301ae"))
                .addHeader("X-Linked-Size", "882474748")
                .addHeader("X-Repo-Commit", "11f94071fc280831249c3d71c2a3470295f10484"))

        assertEquals(
            RevisionProbe.RemoteFileMetadata(
                "1db13b37849829eecce166bf2e1c7d4d334ceed9e3b9b95c515188dd870301ae",
                882474748L),
            probe.fetchMetadata(url()))
    }

    @Test
    fun `a redirect without a size reports a null size`() = runTest {
        server.enqueue(hubRedirect(size = null))

        assertEquals(
            RevisionProbe.RemoteFileMetadata("a1".repeat(32), null),
            probe.fetchMetadata(url()))
    }

    @Test
    fun `a redirect without a linked etag yields no content identifier`() = runTest {
        server.enqueue(hubRedirect(etag = null, size = null).setHeader("Content-Length", "1042"))

        // The 1042 bytes are the redirect BODY, not the file: the fallback
        // to Content-Length applies only to a direct 200 (huggingface_hub's
        // own is_redirect rule), so the size stays null here too.
        assertEquals(
            RevisionProbe.RemoteFileMetadata(null, null),
            probe.fetchMetadata(url()))
    }

    @Test
    fun `a direct 200 reads its size from content length and ignores a plain etag`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("x".repeat(99))
                .addHeader("ETag", quoted("f".repeat(40))))

        assertEquals(
            RevisionProbe.RemoteFileMetadata(null, 99L),
            probe.fetchMetadata(url()))
    }

    @Test
    fun `an auth wall collapses to a null metadata`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        assertNull(probe.fetchMetadata(url()))
    }

    @Test
    fun `a missing file collapses to a null metadata`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(probe.fetchMetadata(url()))
    }

    @Test
    fun `a dead connection collapses to a null metadata`() = runTest {
        server.shutdown()
        assertNull(probe.fetchMetadata(url()))
    }
}
