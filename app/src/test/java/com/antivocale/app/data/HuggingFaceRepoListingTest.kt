package com.antivocale.app.data

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * URL-import tests (plan v2a, Task 8): repo-id parsing, HF tree listing (LFS oid vs
 * plain file), catalog-entry JSON parsing with mandatory hashes, and the end-to-end
 * importer path against a MockWebServer (canonical landing, verified vs TOFU pins,
 * hashless-entry rejection).
 */
class HuggingFaceRepoListingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var listing: HuggingFaceRepoListing
    private lateinit var fake: FakePreferencesManager
    private lateinit var store: ExternalModelStore
    private lateinit var filesRoot: File
    private lateinit var importer: ExternalModelImporter

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        listing = HuggingFaceRepoListing(apiBase = server.url("/").toString().trimEnd('/'))
        fake = FakePreferencesManager()
        store = ExternalModelStore(fake)
        filesRoot = tmp.newFolder("external-root")
        importer = ExternalModelImporter(
            store = store,
            filesRoot = { filesRoot },
            uuid = { "fedcba9876543210" },
            repoListing = listing,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---- parsing ----

    @Test
    fun `parseRepoId accepts repo urls and rejects others`() {
        assertEquals("pantinor/gigaam-v3", HuggingFaceRepoListing.parseRepoId("https://huggingface.co/pantinor/gigaam-v3"))
        assertEquals("pantinor/gigaam-v3", HuggingFaceRepoListing.parseRepoId("https://huggingface.co/pantinor/gigaam-v3/tree/main"))
        assertEquals("istupakov/gigaam-v3-onnx", HuggingFaceRepoListing.parseRepoId("istupakov/gigaam-v3-onnx"))
        assertNull(HuggingFaceRepoListing.parseRepoId("https://huggingface.co/only-owner"))
        assertNull(HuggingFaceRepoListing.parseRepoId("https://example.com/a/b"))
    }

    // ---- TASK-1181: tree-subpath parsing ----

    @Test
    fun `parseRepoTarget captures the tree subpath and keeps repo roots null`() {
        fun target(url: String) = HuggingFaceRepoListing.parseRepoTarget(url)
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("udgamlabs/Shruti-ONNX", null),
            target("https://huggingface.co/udgamlabs/Shruti-ONNX"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("udgamlabs/Shruti-ONNX", null),
            target("https://huggingface.co/udgamlabs/Shruti-ONNX/tree/main"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("udgamlabs/Shruti-ONNX", "as/sherpa-onnx"),
            target("https://huggingface.co/udgamlabs/Shruti-ONNX/tree/main/as/sherpa-onnx"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "sub/deep"),
            target("https://huggingface.co/o/r/tree/main/sub/deep"))
        // Other branches parse (their subpath is addressable on main, which
        // the listing and resolve URLs always use) and blob views parse like
        // tree views.
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "x"),
            target("https://huggingface.co/o/r/tree/v2/x"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "as/sherpa-onnx"),
            target("https://huggingface.co/o/r/blob/main/as/sherpa-onnx"))
        // Bare form carries tail segments as the subpath (the HfUrls catalog
        // repo grammar), trailing slash and query drop away.
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "a/b"),
            target("o/r/a/b"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", null),
            target("https://www.huggingface.co/o/r/tree/main/"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "x"),
            target("https://huggingface.co/o/r/tree/main/x?raw=true"))
        assertNull(target("https://evil.com/huggingface.co/x/y"))
        assertNull(target("https://huggingface.co/only-owner/tree/main/x"))
        // Query and fragment never reach the parsed target (the http branch
        // drops them via URI.path, the bare form strips them by hand).
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", null),
            target("o/r?tab=readme"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", null),
            target("https://huggingface.co/o/r?tab=readme#files"))
        // Encoded segments decode exactly once: the http branch rides
        // URI.getPath's own decode (a literal % folder name must survive),
        // the bare form decodes segment-wise with '+' kept literal.
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "zh Hans"),
            target("https://huggingface.co/o/r/tree/main/zh%20Hans"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "zh Hans/sherpa-onnx"),
            target("o/r/zh%20Hans/sherpa-onnx"))
        assertEquals(
            HuggingFaceRepoListing.RepoTarget("o/r", "c++/sherpa-onnx"),
            target("o/r/c%2B%2B/sherpa-onnx"))
        // parseRepoId keeps its contract: the subpath is dropped, the repo
        // id survives (the LitertLmUrlImporter and URL classification arm).
        assertEquals("o/r", HuggingFaceRepoListing.parseRepoId("https://huggingface.co/o/r/tree/main/as/sherpa-onnx"))
    }

    @Test
    fun `blob entry urls keep the canonicalizer rewrite and stay out of the repo arm`() {
        // The entry-JSON canonicalizer (TASK-900) is untouched by subpath
        // parsing: a blob url to a .json file still classifies as a catalog
        // entry and rewrites to the raw resolve form.
        val blob = "https://huggingface.co/owner/repo/blob/main/entry.json"
        assertTrue(ExternalModelImporter.isCatalogEntryUrl(blob))
        assertEquals(
            "https://huggingface.co/owner/repo/resolve/main/entry.json",
            ExternalModelImporter.canonicalizeEntryUrl(blob))
    }

    @Test
    fun `tree listing maps lfs and plain files`() = runTest {
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"gigaam_v3_e2e_rnnt_encoder_int8.onnx","lfs":{"oid":"${"a".repeat(64)}","size":318995997},"size":318995997},
              {"type":"file","path":"tokens.txt","size":13353},
              {"type":"directory","path":"subdir"}
            ]
        """.trimIndent()))

        val files = listing.listFiles("pantinor/gigaam-v3")

        assertEquals(2, files.size)
        val lfs = files[0] as HuggingFaceRepoListing.HfFile.Lfs
        assertEquals("gigaam_v3_e2e_rnnt_encoder_int8.onnx", lfs.name)
        assertEquals("a".repeat(64), lfs.sha256)
        assertEquals(318995997L, lfs.size)
        assertTrue(files[1] is HuggingFaceRepoListing.HfFile.Plain)
        assertEquals("tokens.txt", (files[1] as HuggingFaceRepoListing.HfFile.Plain).name)
    }

    @Test
    fun `recursive listing prefers the sherpa-onnx subtree when it exists (GH 186)`() = runTest {
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":".gitattributes","size":100},
              {"type":"file","path":"Fritter.nemo","size":999},
              {"type":"file","path":"onnx/int8/encoder-model.int8.onnx","lfs":{"oid":"${"b".repeat(64)}","size":100},"size":100},
              {"type":"file","path":"onnx/int8/decoder_joint-model.int8.onnx","lfs":{"oid":"${"c".repeat(64)}","size":100},"size":100},
              {"type":"file","path":"sherpa-onnx/int8/encoder.int8.onnx","lfs":{"oid":"${"d".repeat(64)}","size":200},"size":200},
              {"type":"file","path":"sherpa-onnx/int8/decoder.int8.onnx","lfs":{"oid":"${"e".repeat(64)}","size":50},"size":50},
              {"type":"file","path":"sherpa-onnx/int8/joiner.int8.onnx","lfs":{"oid":"${"f".repeat(64)}","size":10},"size":10},
              {"type":"file","path":"sherpa-onnx/int8/tokens.txt","size":200}
            ]
        """.trimIndent()))

        val files = listing.listFiles("danielrosehill/Fritter")

        // Only the sherpa-onnx subtree, flattened to bare names: the NeMo
        // export's decoder_joint would satisfy both "decoder" and "joint"
        // keywords in the copy plan but is not two separate files. The
        // repoPath carries the original subdirectory for URL construction.
        assertEquals(4, files.size)
        assertTrue(files.none { it.name.contains("/") })
        assertTrue(files.all { it.repoPath.startsWith("sherpa-onnx/") })
        assertEquals("encoder.int8.onnx", files[0].name)
        assertEquals("sherpa-onnx/int8/encoder.int8.onnx", files[0].repoPath)
    }

    @Test
    fun `recursive listing keeps all files when no sherpa-onnx subtree exists`() = runTest {
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"encoder.int8.onnx","lfs":{"oid":"${"a".repeat(64)}","size":100},"size":100},
              {"type":"file","path":"subdir/decoder.int8.onnx","lfs":{"oid":"${"b".repeat(64)}","size":50},"size":50},
              {"type":"file","path":"subdir/tokens.txt","size":100}
            ]
        """.trimIndent()))

        val files = listing.listFiles("someone/flat-repo")

        // No sherpa-onnx subtree: everything survives (the flat-repo path).
        assertEquals(3, files.size)
    }

    // ---- TASK-1181: subpath restriction, nested subtrees, ambiguity ----

    /** The Shruti-ONNX shape, scaled to two languages. */
    private fun twoLanguageMonorepoListing(): String {
        fun entries(lang: String): String {
            val files = listOf(
                Triple("preprocess.onnx", "p".repeat(64).replaceRange(0, 2, lang), 100),
                Triple("encode.int8.onnx", "e".repeat(64).replaceRange(0, 2, lang), 100),
                Triple("uncached_decode.int8.onnx", "u".repeat(64).replaceRange(0, 2, lang), 100),
                Triple("cached_decode.int8.onnx", "c".repeat(64).replaceRange(0, 2, lang), 100),
                Triple("tokens.txt", null, 100),
            )
            return files.joinToString(",\n") { (name, oid, size) ->
                if (oid == null) {
                    """{"type":"file","path":"$lang/sherpa-onnx/$name","size":$size}"""
                } else {
                    """{"type":"file","path":"$lang/sherpa-onnx/$name","lfs":{"oid":"$oid","size":$size},"size":$size}"""
                }
            }
        }
        return "[\n${entries("as")},\n${entries("ur")}\n]"
    }

    @Test
    fun `nested language sherpa subtree is preferred when exactly one exists`() = runTest {
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"README.md","size":10},
              {"type":"file","path":"as/sherpa-onnx/encode.int8.onnx","lfs":{"oid":"${"a".repeat(64)}","size":100},"size":100},
              {"type":"file","path":"as/sherpa-onnx/tokens.txt","size":100},
              {"type":"file","path":"other/export/encode.onnx","lfs":{"oid":"${"b".repeat(64)}","size":100},"size":100}
            ]
        """.trimIndent()))

        val files = listing.listFiles("udgamlabs/Shruti-ONNX")

        // The nested <lang>/sherpa-onnx subtree wins over both the root
        // files and sibling exports (GH #186's rule generalized to depth).
        assertEquals(2, files.size)
        assertTrue(files.all { it.repoPath.startsWith("as/sherpa-onnx/") })
        assertEquals("encode.int8.onnx", files[0].name)
    }

    @Test
    fun `subpath restricts the listing to that subtree`() = runTest {
        server.enqueue(MockResponse().setBody(twoLanguageMonorepoListing()))

        val files = listing.listFiles("udgamlabs/Shruti-ONNX", "ur/sherpa-onnx")

        assertEquals(5, files.size)
        assertTrue(files.all { it.repoPath.startsWith("ur/sherpa-onnx/") })
        assertTrue(files.none { it.repoPath.startsWith("as/") })
        // Bare names for the consumers, full repoPath for the URL builder.
        assertTrue(files.all { !it.name.contains('/') })
        assertEquals("ur/sherpa-onnx/tokens.txt", files.last().repoPath)
    }

    @Test
    fun `subpath with no files errors clearly`() = runTest {
        server.enqueue(MockResponse().setBody(twoLanguageMonorepoListing()))

        val error = runCatching { listing.listFiles("udgamlabs/Shruti-ONNX", "xx/sherpa-onnx") }

        assertTrue(error.isFailure)
        assertTrue(
            "error must name the empty subpath: ${error.exceptionOrNull()?.message}",
            error.exceptionOrNull()?.message?.contains("no files under 'xx/sherpa-onnx'") == true)
    }

    @Test
    fun `multiple sherpa subtrees throw the typed ambiguity error, not a dump`() = runTest {
        server.enqueue(MockResponse().setBody(twoLanguageMonorepoListing()))

        val error = runCatching { listing.listFiles("udgamlabs/Shruti-ONNX") }

        val e = error.exceptionOrNull()
        assertTrue("expected AmbiguousSherpaSubtreeException, got: $e", e is AmbiguousSherpaSubtreeException)
        assertEquals(2, (e as AmbiguousSherpaSubtreeException).subtreeCount)
        // The refusal names the count and the fix; it never lists files.
        assertTrue(e.message!!.contains("2 sherpa-onnx model folders"))
        assertTrue(e.message!!.contains("tree/main"))
    }

    @Test
    fun `subpath resolving inside one subtree of a monorepo never sees the ambiguity`() = runTest {
        server.enqueue(MockResponse().setBody(twoLanguageMonorepoListing()))
        assertEquals(5, listing.listFiles("udgamlabs/Shruti-ONNX", "as/sherpa-onnx").size)
    }

    @Test
    fun `encoded subpath segments match the decoded listing paths`() = runTest {
        // The tree API returns DECODED paths, and parseRepoTarget hands the
        // importer a decoded subpath (URI decode on the http branch,
        // segment-wise decode on the bare form); the prefix filter therefore
        // matches the raw listing paths. '+' never decodes to a space.
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"zh Hans/sherpa-onnx/tokens.txt","size":100},
              {"type":"file","path":"c++/sherpa-onnx/tokens.txt","size":100}
            ]
        """.trimIndent()))
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"zh Hans/sherpa-onnx/tokens.txt","size":100},
              {"type":"file","path":"c++/sherpa-onnx/tokens.txt","size":100}
            ]
        """.trimIndent()))

        assertEquals(1, listing.listFiles("o/r", "zh Hans/sherpa-onnx").size)
        assertEquals(1, listing.listFiles("o/r", "c++/sherpa-onnx").size)
    }

    @Test
    fun `entry json parses and demands hashes`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"GigaAM v3","modelType":"nemo_transducer","languages":["ru"],
             "files":[{"name":"some_encoder.onnx","url":"https://x/e.onnx","sha256":"${"b".repeat(64)}","size":100},
                      {"name":"decoder.onnx","url":"https://x/d.onnx","sha256":"${"c".repeat(64)}","size":50},
                      {"name":"joiner.onnx","url":"https://x/j.onnx","sha256":"${"d".repeat(64)}","size":50},
                      {"name":"tokens.txt","url":"https://x/t.txt","sha256":"${"e".repeat(64)}","size":10}]}
        """.trimIndent())
        assertEquals("GigaAM v3", entry.name)
        assertEquals("nemo_transducer", entry.modelType)
        assertEquals(4, entry.files.size)

        val hashless = runCatching {
            ExternalModelEntryJson.parse("""{"name":"x","files":[{"name":"a.onnx","url":"https://x/a"}]}""")
        }
        assertTrue(hashless.isFailure)

        // Sizes are mandatory too: they feed the unconditional disk pre-flight.
        val sizeless = runCatching {
            ExternalModelEntryJson.parse(
                """{"name":"x","files":[{"name":"a.onnx","url":"https://x/a","sha256":"${"f".repeat(64)}"}]}""")
        }
        assertTrue(sizeless.isFailure)
    }

    @Test
    fun `entry file history parses with the shared validation`() {
        // TASK-1226 slice 1: the community-entry schema carries the same
        // per-file superseded-pin history the built-in catalog does. The
        // import still verifies against the CURRENT pin; the record pins the
        // actual bytes, so this is schema surface for the reading slices.
        val entry = ExternalModelEntryJson.parse("""
            {"name":"GigaAM v3","modelType":"nemo_transducer","languages":["ru"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100,
                       "history":[{"name":"encoder.onnx","sha256":"${"b".repeat(64)}","size":99},
                                  {"name":"encoder.onnx","sha256":"${"c".repeat(64)}"}]},
                      {"name":"tokens.txt","url":"https://x/t.txt","sha256":"${"d".repeat(64)}","size":10}]}
        """.trimIndent())
        val encoder = entry.files.first()
        assertEquals(
            listOf(
                com.antivocale.app.data.catalog.CatalogPin("encoder.onnx", "b".repeat(64), 99L),
                com.antivocale.app.data.catalog.CatalogPin("encoder.onnx", "c".repeat(64), null),
            ),
            encoder.pinHistory)
        assertEquals(emptyList<com.antivocale.app.data.catalog.CatalogPin>(), entry.files[1].pinHistory)

        // A row naming another file is rejected through the shared parser.
        val misnamed = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"x","files":[{"name":"encoder.onnx","url":"https://x/e","sha256":"${"a".repeat(64)}","size":1,
                  "history":[{"name":"other.onnx","sha256":"${"b".repeat(64)}"}]}]}
            """)
        }
        assertTrue(misnamed.isFailure)
        assertTrue(misnamed.exceptionOrNull()?.message?.contains("history row names another file") == true)

        // A row duplicating the current pin is rejected too (the acceptance
        // set never grows from a duplicate).
        val duplicated = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"x","files":[{"name":"encoder.onnx","url":"https://x/e","sha256":"${"a".repeat(64)}","size":1,
                  "history":[{"name":"encoder.onnx","sha256":"${"A".repeat(64)}"}]}]}
            """)
        }
        assertTrue(duplicated.isFailure)
    }

    @Test
    fun `entry without family parses as TRANSDUCER`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Old Model","languages":["en"],"modelType":"nemo_transducer",
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals(ModelFamily.TRANSDUCER, entry.family)
    }

    @Test
    fun `entry with WHISPER family parses correctly`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Arabic Whisper","family":"WHISPER","languages":["ar"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals(ModelFamily.WHISPER, entry.family)
        assertEquals("", entry.modelType)
    }

    @Test
    fun `entry with unknown family throws IllegalArgumentException`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"Bad","family":"UNKNOWN_FAMILY","languages":["en"],
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("UNKNOWN_FAMILY") == true)
        assertTrue(
            "error must be the named unknown-family message, not a bare enum error: ${error.exceptionOrNull()?.message}",
            error.exceptionOrNull()?.message?.contains("unknown family") == true)
    }

    @Test
    fun `entry with options parses correctly`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Whisper Arabic","family":"WHISPER","languages":["ar"],
             "options":{"whisper.language":"ar","whisper.task":"transcribe"},
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals(2, entry.options.size)
        assertEquals("ar", entry.options["whisper.language"])
        assertEquals("transcribe", entry.options["whisper.task"])
    }

    @Test
    fun `WHISPER entry without modelType defaults to empty`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Whisper","family":"WHISPER","languages":["en"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals("", entry.modelType)
    }

    @Test
    fun `TRANSDUCER entry without modelType defaults to nemo_transducer`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Transducer","family":"TRANSDUCER","languages":["en"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals("nemo_transducer", entry.modelType)
    }

    @Test
    fun `entry with family but no languages is rejected`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"Bad","family":"WHISPER",
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("languages") == true)
    }

    @Test
    fun `WHISPER entry with non-empty transducer modelType is rejected`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"Bad","family":"WHISPER","modelType":"nemo_transducer","languages":["en"],
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("modelType") == true)
    }

    @Test
    fun `CTC entry with valid modelType parses correctly`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"CTC Model","family":"CTC","modelType":"nemo_ctc","languages":["en"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals("nemo_ctc", entry.modelType)
    }

    @Test
    fun `CTC entry without modelType is rejected with clear error`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"CTC No Type","family":"CTC","languages":["en"],
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("CTC family requires an explicit modelType") == true)
    }

    @Test
    fun `CTC entry with invalid modelType is rejected`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"Bad","family":"CTC","modelType":"bad_type","languages":["en"],
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("modelType") == true)
    }

    @Test
    fun `TRANSDUCER entry with conformer_transducer parses correctly`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"Conformer","family":"TRANSDUCER","modelType":"conformer_transducer","languages":["en"],
             "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
        """.trimIndent())
        assertEquals("conformer_transducer", entry.modelType)
    }

    @Test
    fun `TRANSDUCER entry with invalid modelType is rejected`() {
        val error = runCatching {
            ExternalModelEntryJson.parse("""
                {"name":"Bad","family":"TRANSDUCER","modelType":"whisper","languages":["en"],
                 "files":[{"name":"encoder.onnx","url":"https://x/e.onnx","sha256":"${"a".repeat(64)}","size":100}]}
            """.trimIndent())
        }
        assertTrue(error.isFailure)
        assertTrue(error.exceptionOrNull()?.message?.contains("modelType") == true)
    }

    @Test
    fun `legacy entry without family or languages defaults correctly`() {
        val entry = ExternalModelEntryJson.parse("""
            {"name":"legacy","files":[{"name":"a.onnx","url":"https://x/a","sha256":"${"a".repeat(64)}","size":1}]}
        """.trimIndent())
        assertEquals(ModelFamily.TRANSDUCER, entry.family)
        assertEquals(emptyList<String>(), entry.languages)
    }

    // ---- end-to-end against the mock server ----

    private val encoderBytes = ByteArray(2048) { if (it == 0) 8 else 1 } + "vocab_size=1024 subsampling_factor=8 model_type=nemo_transducer".toByteArray()
    private val decoderBytes = ByteArray(2048) { if (it == 0) 8 else 2 }
    private val joinerBytes = ByteArray(2048) { if (it == 0) 8 else 3 }
    private val tokensBytes = (0..99).joinToString("\n") { "tok$it $it" }.toByteArray()

    @Test
    fun `importFromHuggingFaceRepo downloads under canonical names with TOFU for non-LFS`() = runTest {
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"gigaam_encoder_int8.onnx","lfs":{"oid":"${sha256(encoderBytes)}","size":${encoderBytes.size}},"size":${encoderBytes.size}},
              {"type":"file","path":"gigaam_decoder.onnx","lfs":{"oid":"${sha256(decoderBytes)}","size":${decoderBytes.size}},"size":${decoderBytes.size}},
              {"type":"file","path":"gigaam_joiner.onnx","lfs":{"oid":"${sha256(joinerBytes)}","size":${joinerBytes.size}},"size":${joinerBytes.size}},
              {"type":"file","path":"tokens.txt","size":${tokensBytes.size}}
            ]
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(encoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))

        val record = importer.importFromHuggingFaceRepo("https://huggingface.co/pantinor/gigaam-v3")

        assertEquals(ExternalModelSource.URL, record.source)
        assertEquals(4, record.files.size)
        assertTrue(File(record.dir, "encoder.int8.onnx").exists())
        assertTrue(File(record.dir, "decoder.int8.onnx").exists())
        assertTrue(File(record.dir, "joiner.int8.onnx").exists())
        assertTrue(File(record.dir, "tokens.txt").exists())
        assertTrue("LFS pins verified", record.files["encoder.int8.onnx"]!!.verified)
        assertTrue("non-LFS pin computed (TOFU)", !record.files["tokens.txt"]!!.verified)
        assertEquals(sha256(tokensBytes), record.files["tokens.txt"]!!.sha256)
    }

    @Test
    fun `importFromHuggingFaceRepo of a streaming zipformer without a streaming declaration imports as streaming`() = runTest {
        // The URL twin of the folder case: the repo listing carries no
        // streaming flag, the encoder graph does (k2 streaming markers, no
        // NeMo vocab_size/subsampling_factor).
        val streamingEncoder = ByteArray(2048) { if (it == 0) 8 else 1 } +
            "comment".toByteArray() + byteArrayOf(0x12, 20) + "streaming zipformer2".toByteArray() +
            "decode_chunk_len".toByteArray() + byteArrayOf(0x12, 2) + "32".toByteArray()
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"encoder-epoch-99-avg-1.int8.onnx","lfs":{"oid":"${sha256(streamingEncoder)}","size":${streamingEncoder.size}},"size":${streamingEncoder.size}},
              {"type":"file","path":"decoder-epoch-99-avg-1.onnx","lfs":{"oid":"${sha256(decoderBytes)}","size":${decoderBytes.size}},"size":${decoderBytes.size}},
              {"type":"file","path":"joiner-epoch-99-avg-1.int8.onnx","lfs":{"oid":"${sha256(joinerBytes)}","size":${joinerBytes.size}},"size":${joinerBytes.size}},
              {"type":"file","path":"tokens.txt","size":${tokensBytes.size}}
            ]
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(streamingEncoder)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))

        val result = runCatching {
            importer.importFromHuggingFaceRepo("https://huggingface.co/someone/zipformer2-streaming-66m")
        }

        assertTrue("streaming zipformer URL import must succeed, got: ${result.exceptionOrNull()?.message}",
            result.isSuccess)
        val record = result.getOrThrow()
        assertTrue(record.streaming)
        assertEquals("", record.modelType)
    }

    @Test
    fun `importFromEntryJson downloads all files and verifies their hashes`() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        server.enqueue(MockResponse().setBody("""
            {"name":"GigaAM v3","modelType":"nemo_transducer",
             "files":[{"name":"my_encoder.onnx","url":"$base/e","sha256":"${sha256(encoderBytes)}","size":${encoderBytes.size}},
                      {"name":"decoder.onnx","url":"$base/d","sha256":"${sha256(decoderBytes)}","size":${decoderBytes.size}},
                      {"name":"joiner.onnx","url":"$base/j","sha256":"${sha256(joinerBytes)}","size":${joinerBytes.size}},
                      {"name":"tokens.txt","url":"$base/t","sha256":"${sha256(tokensBytes)}","size":${tokensBytes.size}}]}
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(encoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))

        val record = importer.importFromEntryJson("$base/entry.json")

        assertEquals("GigaAM v3", record.displayName)
        assertTrue(record.files.values.all { it.verified })
        assertTrue(File(record.dir, "encoder.int8.onnx").exists())
        assertEquals(ModelFamily.TRANSDUCER, record.family)
    }

    @Test
    fun `hf repo import downloads the onnx sidecar as an extra LFS-pinned triple`() = runTest {
        val sidecarBytes = ByteArray(24) { 9 }
        server.enqueue(MockResponse().setBody("""
            [
              {"type":"file","path":"gigaam_encoder_int8.onnx","lfs":{"oid":"${sha256(encoderBytes)}","size":${encoderBytes.size}},"size":${encoderBytes.size}},
              {"type":"file","path":"gigaam_encoder_int8.onnx.data","lfs":{"oid":"${sha256(sidecarBytes)}","size":${sidecarBytes.size}},"size":${sidecarBytes.size}},
              {"type":"file","path":"gigaam_decoder.onnx","lfs":{"oid":"${sha256(decoderBytes)}","size":${decoderBytes.size}},"size":${decoderBytes.size}},
              {"type":"file","path":"gigaam_joiner.onnx","lfs":{"oid":"${sha256(joinerBytes)}","size":${joinerBytes.size}},"size":${joinerBytes.size}},
              {"type":"file","path":"tokens.txt","size":${tokensBytes.size}}
            ]
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(encoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))
        // Sidecars are appended after the roles in the download plan.
        server.enqueue(MockResponse().setBody(okio.Buffer().write(sidecarBytes)))

        val record = importer.importFromHuggingFaceRepo("https://huggingface.co/pantinor/gigaam-v3")
        assertTrue(File(record.dir, "gigaam_encoder_int8.onnx.data").exists())
        assertEquals(sha256(sidecarBytes), record.files["gigaam_encoder_int8.onnx.data"]!!.sha256)
        assertTrue("LFS sidecar pin verified", record.files["gigaam_encoder_int8.onnx.data"]!!.verified)
    }

    @Test
    fun `entry missing the onnx sidecar its encoder references fails loudly`() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        // Split encoder: the protobuf references its external-data file by name.
        val splitEncoder = ByteArray(2048) { if (it == 0) 8 else 1 } +
            "vocab_size=1024 subsampling_factor=8 model_type=nemo_transducer some_encoder.onnx.data".toByteArray()
        server.enqueue(MockResponse().setBody("""
            {"name":"GigaAM split","modelType":"nemo_transducer",
             "files":[{"name":"some_encoder.onnx","url":"$base/e","sha256":"${sha256(splitEncoder)}","size":${splitEncoder.size}},
                      {"name":"decoder.onnx","url":"$base/d","sha256":"${sha256(decoderBytes)}","size":${decoderBytes.size}},
                      {"name":"joiner.onnx","url":"$base/j","sha256":"${sha256(joinerBytes)}","size":${joinerBytes.size}},
                      {"name":"tokens.txt","url":"$base/t","sha256":"${sha256(tokensBytes)}","size":${tokensBytes.size}}]}
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(splitEncoder)))

        val result = runCatching { importer.importFromEntryJson("$base/entry.json") }

        assertTrue(result.isFailure)
        assertTrue(
            "error must name the missing sidecar: ${result.exceptionOrNull()?.message}",
            result.exceptionOrNull()?.message?.contains("some_encoder.onnx.data") == true)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `importFromEntryJson drives family, options and languages from the entry`() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        // Protobuf-framed metadata prop so the value-aware whisper validation reads it.
        val whisperEncoder = ByteArray(2048) { if (it == 0) 8 else 1 } +
            "model_type".toByteArray() + byteArrayOf(0x12, 0x0B) + "whisper-tiny".toByteArray()
        val whisperDecoder = ByteArray(2048) { if (it == 0) 8 else 2 }
        val whisperTokens = (0..99).joinToString("\n") { "tok$it $it" }.toByteArray()
        server.enqueue(MockResponse().setBody("""
            {"name":"Arabic Whisper","family":"WHISPER","languages":["ar"],
             "options":{"whisper.language":"ar","whisper.task":"transcribe"},
             "files":[{"name":"w_encoder.onnx","url":"$base/we","sha256":"${sha256(whisperEncoder)}","size":${whisperEncoder.size}},
                      {"name":"w_decoder.onnx","url":"$base/wd","sha256":"${sha256(whisperDecoder)}","size":${whisperDecoder.size}},
                      {"name":"tokens.txt","url":"$base/t","sha256":"${sha256(whisperTokens)}","size":${whisperTokens.size}}]}
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(whisperEncoder)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(whisperDecoder)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(whisperTokens)))

        val record = importer.importFromEntryJson("$base/entry.json")

        assertEquals(ModelFamily.WHISPER, record.family)
        assertEquals("", record.modelType)
        assertEquals(listOf("ar"), record.languages)
        assertEquals("ar", record.options["whisper.language"])
        assertEquals("transcribe", record.options["whisper.task"])
    }

    @Test
    fun `same-hash entry reimport dedupes onto the record and refreshes its sourceUrl`() = runTest {
        val base = server.url("/").toString().trimEnd('/')
        fun enqueueEntryPlusBodies() {
            server.enqueue(MockResponse().setBody("""
                {"name":"GigaAM v3","modelType":"nemo_transducer",
                 "files":[{"name":"my_encoder.onnx","url":"$base/e","sha256":"${sha256(encoderBytes)}","size":${encoderBytes.size}},
                          {"name":"decoder.onnx","url":"$base/d","sha256":"${sha256(decoderBytes)}","size":${decoderBytes.size}},
                          {"name":"joiner.onnx","url":"$base/j","sha256":"${sha256(joinerBytes)}","size":${joinerBytes.size}},
                          {"name":"tokens.txt","url":"$base/t","sha256":"${sha256(tokensBytes)}","size":${tokensBytes.size}}]}
            """.trimIndent()))
            server.enqueue(MockResponse().setBody(okio.Buffer().write(encoderBytes)))
            server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
            server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
            server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))
        }

        enqueueEntryPlusBodies()
        val first = importer.importFromEntryJson("$base/entry.json")
        assertEquals("$base/entry.json", first.sourceUrl)

        // Same file hashes (same pins) from a different entry URL: dedupe must land
        // on the existing record WITH the fresh entry url, not keep the stale one.
        enqueueEntryPlusBodies()
        val second = importer.importFromEntryJson("$base/entry-v2.json")

        assertEquals(first.id, second.id)
        assertEquals(1, store.records().size)
        assertEquals("$base/entry-v2.json", second.sourceUrl)
        assertEquals("$base/entry-v2.json", store.records().single().sourceUrl)
    }

    @Test
    fun `folder reimport over a URL record keeps its provenance`() = runTest {
        // Code review 2026-09-03: importFromDirectory registers with
        // sourceUrl=null; the dedup copy must not erase a URL-imported
        // record's provenance while leaving source=URL behind.
        val base = server.url("/").toString().trimEnd('/')
        server.enqueue(MockResponse().setBody("""
            {"name":"GigaAM v3","modelType":"nemo_transducer",
             "files":[{"name":"my_encoder.onnx","url":"$base/e","sha256":"${sha256(encoderBytes)}","size":${encoderBytes.size}},
                      {"name":"decoder.onnx","url":"$base/d","sha256":"${sha256(decoderBytes)}","size":${decoderBytes.size}},
                      {"name":"joiner.onnx","url":"$base/j","sha256":"${sha256(joinerBytes)}","size":${joinerBytes.size}},
                      {"name":"tokens.txt","url":"$base/t","sha256":"${sha256(tokensBytes)}","size":${tokensBytes.size}}]}
        """.trimIndent()))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(encoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(decoderBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(joinerBytes)))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))
        val urlRecord = importer.importFromEntryJson("$base/entry.json")
        assertEquals("$base/entry.json", urlRecord.sourceUrl)

        // A FOLDER reimport of the identical files (same pins): dedupe must
        // keep the URL, not overwrite it with null.
        val dir = tmp.newFolder("mirror")
        java.io.File(dir, "my_encoder.onnx").writeBytes(encoderBytes)
        java.io.File(dir, "decoder.onnx").writeBytes(decoderBytes)
        java.io.File(dir, "joiner.onnx").writeBytes(joinerBytes)
        java.io.File(dir, "tokens.txt").writeBytes(tokensBytes)
        val folderRecord = importer.importFromDirectory(dir)
        assertEquals(urlRecord.id, folderRecord.id)
        assertEquals(1, store.records().size)
        assertEquals("$base/entry.json", store.records().single().sourceUrl)
    }

    // ---- TASK-1181: subpath import end to end ----

    /** Per-language transducer bytes: same shape, different content (the pin
     *  set is how the proof tells the languages apart). */
    private fun langEncoder(lang: String) =
        ByteArray(2048) { if (it == 0) 8 else 1 } +
            "vocab_size=1024 subsampling_factor=8 model_type=nemo_transducer lang=$lang".toByteArray()
    private fun langDecoder(lang: String) = ByteArray(2048) { if (it == 0) 8 else 2 } + lang.toByteArray()
    private fun langJoiner(lang: String) = ByteArray(2048) { if (it == 0) 8 else 3 } + lang.toByteArray()

    /** One language's subtree entries (no array brackets, so callers compose
     *  multiple languages into ONE JSON array). */
    private fun langSubtreeEntries(lang: String): String {
        data class F(val name: String, val bytes: ByteArray)
        val files = listOf(
            F("encoder.int8.onnx", langEncoder(lang)),
            F("decoder.int8.onnx", langDecoder(lang)),
            F("joiner.int8.onnx", langJoiner(lang)),
            F("tokens.txt", tokensBytes),
        )
        return files.joinToString(",\n") { f ->
            if (f.name == "tokens.txt") {
                """{"type":"file","path":"$lang/sherpa-onnx/${f.name}","size":${f.bytes.size}}"""
            } else {
                """{"type":"file","path":"$lang/sherpa-onnx/${f.name}","lfs":{"oid":"${sha256(f.bytes)}","size":${f.bytes.size}},"size":${f.bytes.size}}"""
            }
        }
    }

    @Test
    fun `subpath tree url imports the named subtree, not the alphabetically first`() = runTest {
        server.enqueue(MockResponse().setBody(
            "[" + langSubtreeEntries("as") + "," + langSubtreeEntries("ur") + "]"))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(langEncoder("ur"))))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(langDecoder("ur"))))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(langJoiner("ur"))))
        server.enqueue(MockResponse().setBody(okio.Buffer().write(tokensBytes)))

        val record = importer.importFromHuggingFaceRepo(
            "https://huggingface.co/udgamlabs/Shruti-ONNX/tree/main/ur/sherpa-onnx")

        // The pins are the URDU files: the pre-fix behavior (files.first{}
        // over the flattened monorepo) would have imported the as/ set.
        assertEquals(sha256(langEncoder("ur")), record.files["encoder.int8.onnx"]!!.sha256)
        assertEquals(sha256(langDecoder("ur")), record.files["decoder.int8.onnx"]!!.sha256)
        assertEquals(sha256(langJoiner("ur")), record.files["joiner.int8.onnx"]!!.sha256)
        assertEquals(sha256(tokensBytes), record.files["tokens.txt"]!!.sha256)
        // The download URLs address the named subtree via the full repoPath.
        val listingRequest = server.takeRequest()
        assertEquals("/api/models/udgamlabs/Shruti-ONNX/tree/main?recursive=true", listingRequest.path)
        val downloadPaths = (1..4).map { server.takeRequest().path!! }
        assertTrue(downloadPaths.all { it.startsWith("/udgamlabs/Shruti-ONNX/resolve/main/ur/sherpa-onnx/") })
        assertTrue(downloadPaths.none { it.contains("/as/") })
    }

    @Test
    fun `repo root paste of a multi subtree repo answers the typed refusal`() = runTest {
        server.enqueue(MockResponse().setBody(
            "[" + langSubtreeEntries("as") + "," + langSubtreeEntries("ur") + "]"))

        val result = runCatching {
            importer.importFromHuggingFaceRepo(
                "https://huggingface.co/udgamlabs/Shruti-ONNX",
                family = ModelFamily.MOONSHINE)
        }

        val e = result.exceptionOrNull()
        assertTrue("expected AmbiguousSherpaSubtreeException, got: $e", e is AmbiguousSherpaSubtreeException)
        assertEquals(2, (e as AmbiguousSherpaSubtreeException).subtreeCount)
        assertEquals(0, store.records().size)
    }

    @Test
    fun `missing roles error lists distinct names and caps the found list`() = runTest {
        // A flat repo (no sherpa subtree) whose subdirs repeat the same 20
        // junk names: the pre-fix error dumped every flattened duplicate.
        val entries = (1..20).flatMap { dir ->
            (1..20).map { f ->
                """{"type":"file","path":"d$dir/junk$f.bin","size":1}"""
            }
        }.joinToString(",\n", "[", "]")
        server.enqueue(MockResponse().setBody(entries))

        val result = runCatching {
            importer.importFromHuggingFaceRepo("https://huggingface.co/o/flat-wide")
        }

        val message = result.exceptionOrNull()?.message ?: ""
        assertTrue("expected the missing-roles error, got: $message", message.contains("missing required files"))
        // Each distinct name appears exactly once (400 flattened entries, 20 names).
        assertEquals(1, Regex("\\bjunk7\\.bin\\b").findAll(message).count())
        assertTrue("overflow marker must cap at ${ExternalModelImporter.FOUND_LIST_CAP}: $message",
            message.contains("(+8 more)"))
        assertTrue("message stays short: ${message.length} chars", message.length < 700)
    }
}
