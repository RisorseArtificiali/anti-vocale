package com.antivocale.app.data

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the bundled external-model catalog index: the pure query matcher
 * and the index parsing (TASK-331 Task 13). The matcher is deliberately dumb and
 * token-based: it must stay pure so the URL-dialog autocomplete is testable.
 */
class ExternalCatalogTest {

    companion object {
        /**
         * The app's bundled index path, derived from the same constant the
         * repository uses (TASK-643): a pure version bump with no entry
         * changes must not leave the tests validating the previous
         * release's file.
         */
        private val BUNDLED_INDEX_PATH =
            "src/main/assets/" + ExternalCatalogRepository.BUNDLED_INDEX
    }

    @Test
    fun `query matches language code exactly and by prefix`() {
        assertTrue(ExternalCatalog.matchesQuery("Arabic Whisper", listOf("ar"), "ar"))
        assertTrue(ExternalCatalog.matchesQuery("Portuguese", listOf("pt-BR"), "pt"))
        assertTrue(ExternalCatalog.matchesQuery("Portuguese", listOf("pt-BR"), "pt-br"))
        assertFalse(ExternalCatalog.matchesQuery("Arabic Whisper", listOf("ar"), "ru"))
    }

    @Test
    fun `query matches name case-insensitively`() {
        assertTrue(ExternalCatalog.matchesQuery("Whisper Large v3 Turbo Arabic", listOf("ar"), "arabic"))
        assertTrue(ExternalCatalog.matchesQuery("Whisper Large v3 Turbo Arabic", listOf("ar"), "Whisper"))
        assertFalse(ExternalCatalog.matchesQuery("Whisper Large v3 Turbo Arabic", listOf("ar"), "gigaam"))
    }

    @Test
    fun `name tokens match whole words or their prefixes, never inner substrings`() {
        // "ar" sits inside "Canary" but is not a word or word prefix there; it
        // must not surface Canary names when the user is filtering by language.
        assertFalse(ExternalCatalog.matchesQuery("Canary Flash 180M (German)", listOf("de"), "ar"))
        // "ry" and "ca" are inner substrings of "Canary" as well
        assertFalse(ExternalCatalog.matchesQuery("Canary Flash 180M (German)", listOf("de"), "ry"))
        // word prefixes do match, at any token length
        assertTrue(ExternalCatalog.matchesQuery("Canary Flash 180M (German)", listOf("de"), "can"))
        assertTrue(ExternalCatalog.matchesQuery("Canary Flash 180M (German)", listOf("de"), "german"))
        // short words of a name stay searchable ("v3" in three catalog names)
        assertTrue(ExternalCatalog.matchesQuery("Whisper v3 Turbo German", listOf("de"), "v3"))
    }

    @Test
    fun `multi-token query requires every token to match`() {
        assertTrue(ExternalCatalog.matchesQuery("Whisper Arabic", listOf("ar"), "whisper ar"))
        assertFalse(ExternalCatalog.matchesQuery("Whisper Arabic", listOf("ar"), "whisper ru"))
    }

    @Test
    fun `blank query matches everything`() {
        assertTrue(ExternalCatalog.matchesQuery("Anything", emptyList(), ""))
        assertTrue(ExternalCatalog.matchesQuery("Anything", emptyList(), "   "))
    }

    @Test
    fun `index parses entries with name languages family and entry url`() {
        val index = """
            {"entries": [
              {"name": "Whisper Arabic", "languages": ["ar"], "family": "WHISPER",
               "entryUrl": "https://example.com/arabic.json"}
            ]}
        """.trimIndent()
        val entries = ExternalCatalog.parseIndex(index)
        assertEquals(1, entries.size)
        val e = entries[0]
        assertEquals("Whisper Arabic", e.name)
        assertEquals(listOf("ar"), e.languages)
        assertEquals(ModelFamily.WHISPER, e.family)
        assertEquals("https://example.com/arabic.json", e.entryUrl)
    }

    @Test
    fun `index entry without family defaults to transducer and malformed entries are skipped`() {
        val index = """
            {"entries": [
              {"name": "GigaAM", "languages": ["ru"], "entryUrl": "https://example.com/ru.json"},
              {"name": "broken"}
            ]}
        """.trimIndent()
        val entries = ExternalCatalog.parseIndex(index)
        assertEquals(1, entries.size)
        assertEquals(ModelFamily.TRANSDUCER, entries[0].family)
        assertEquals("ru", entries[0].languages.single())
    }

    @Test
    fun `unknown family string is skipped rather than crashing the dialog`() {
        val index = """
            {"entries": [
              {"name": "X", "languages": ["en"], "family": "FIRERED", "entryUrl": "https://example.com/x.json"}
            ]}
        """.trimIndent()
        assertEquals(0, ExternalCatalog.parseIndex(index).size)
    }

    @Test
    fun `filter returns entries matching the query in input order`() {
        val entries = listOf(
            ExternalCatalog.CatalogEntry("Whisper Arabic", listOf("ar"), "u1", ModelFamily.WHISPER),
            ExternalCatalog.CatalogEntry("GigaAM v3", listOf("ru"), "u2", ModelFamily.TRANSDUCER),
        )
        assertEquals(listOf("u1"), ExternalCatalog.filter(entries, "ar").map { it.entryUrl })
        assertEquals(entries, ExternalCatalog.filter(entries, ""))
        assertEquals(emptyList<ExternalCatalog.CatalogEntry>(), ExternalCatalog.filter(entries, "zh"))
    }

    @Test
    fun `filterByLanguage keeps only declaring entries, blank keeps everything`() {
        val entries = listOf(
            ExternalCatalog.CatalogEntry("Swiss German", listOf("de", "gsw"), "u1", ModelFamily.WHISPER),
            ExternalCatalog.CatalogEntry("Russian", listOf("ru"), "u2", ModelFamily.TRANSDUCER),
        )
        // regional prefix match: de-CH declared, de selected
        val regional = listOf(
            ExternalCatalog.CatalogEntry("Regional", listOf("de-CH"), "u3", ModelFamily.WHISPER))
        // TASK-790: a true filter hides non-matching entries (the former
        // partition-below-separator form read as a no-op)
        assertEquals(listOf("u1"), ExternalCatalog.filterByLanguage(entries, "de").map { it.entryUrl })
        assertEquals(listOf("u3"), ExternalCatalog.filterByLanguage(regional, "de").map { it.entryUrl })
        assertEquals(entries, ExternalCatalog.filterByLanguage(entries, ""))
        assertEquals(emptyList<ExternalCatalog.CatalogEntry>(), ExternalCatalog.filterByLanguage(entries, "ja"))
    }

    @Test
    fun `bundled asset index carries the sherpa-compatible arabic mirror entry`() {
        // The OpenVoiceOS optimum export was replaced by the validated mirror
        // pantinor/whisper-arabic-dialectal-sherpa (TASK-332: desktop-verified
        // transcripts on 6 dialectal samples, 2026-08-19). The entry must parse
        // and surface via both name and language-code search.
        val text = RepoFiles.readText(BUNDLED_INDEX_PATH)
        val entries = ExternalCatalog.parseIndex(text)
        // arabic + russian-small + spanish streaming + german streaming (TASK-366/368)
        // + swiss german whisper (TASK-397, Flurin17 re-export)
        // + german whisper (TASK-404, primeline re-export)
        // + canary flash per language en/de/es/fr (TASK-408, renamed from
        // "NeMo Flash" to NVIDIA's canonical family naming)
        // + whisper tiny multilingual (TASK-475, low-RAM) + sense voice
        // small multilingual (TASK-476, zh/en/yue/ja/ko)
        // + shenava persian transducer (TASK-550, desktop-validated on FLEURS fa)
        // + orukeet multilingual parakeet fine-tune (2026-09-20; the Italian
        //   FLEURS gain is the PUBLISHER's self-report - our eval references
        //   are Parakeet pseudo-refs, not ground truth)
        // + omnilingual 300M CTC multilingual (TASK-635/643: version-scoped
        //   index; the unsuffixed index.json stays frozen at 14 for <=1.13.x)
        // + indicconformer per-language CTC hi/bn/mr/gu/ta/te (TASK-652:
        //   the India gap, validated 5.8-13.7% CER on FLEURS)
        // + dolphin 19 Asian languages, parakeet 110m English, zipformer ko
        //   (TASK-663: vocaphone gap entries, pins verified byte-for-byte
        //   against their catalog, desktop-decoded on sherpa 1.13.8)
        // + zipformer vietnamese (TASK-719: the text.lowercase option,
        // uppercase-trained model)
        // + moonshine base uk/es/vi (TASK-619, maintainer "tieni": the light
        // NC-licensed tier accepted for the external catalog; pins hashed
        // from the downloaded artifacts)
        // + arabic small v2 dialectal light option (TASK-770)
        // + whisper small turkish fine-tune (TASK-863: beats the whisper-small
        // baseline on FLEURS tr, WER 11.0% vs 15.5%; Tinlera's shipped sherpa
        // int8 files, pins hashed from the downloaded artifacts)
        // + distil whisper large v3 ptbr (TASK-862: our conversion of
        // freds0's fine-tune, WER 6.35% on FLEURS pt_br, hosted at
        // pantinor/distil-whisper-large-v3-ptbr-sherpa)
        // + transcribepsy 250m eu transducer (GH #160/TASK-855: qvac's
        // parakeet-v3 distill, our sherpa int8 with CAFE adapters folded;
        // FLEURS-verified on all 25 claimed locales, 20 cleared the bar
        // (es 6.5 it 7.1 pt 9.4 de 10.4 .. hr 26.0); el/lt/mt/sl/uk
        // measured 30.7-70.3 and are NOT claimed; smallest EU-wide tier
        // at ~285 MB)
        // - zipformer korean REMOVED (TASK-864: measured CER 48.41% on
        // FLEURS ko vs SenseVoice 8.44% and whisper-small 21.19%; the
        // entry promised quality it does not have on general speech.
        // Still importable by URL; SenseVoice is the ko path)
        // + whisper large v3 finnish (TASK-769: our conversion of
        // Finnish-NLP/whisper-large-finnish-v3, FLEURS fi 7.09 vs
        // turbo's 9.05; the on-device pass stays a separate gate,
        // hosted at pantinor/sherpa-onnx-whisper-large-finnish-v3)
        // + canary 1b v2 dutch int8 (TASK-954: bnoordhuis' prebuilt
        // conversion; our FLEURS nl measurement 6.08 vs turbo 8.29
        // and 2.4x faster decode; device pass pending)
        // + whisper large v3 french distil int8 (TASK-953: our conversion
        // of bofenghuang's distil-dec16, FLEURS fr 6.54 vs turbo 8.59
        // and vs the full fine-tune's 7.10, at 1.35GB; hosted at
        // pantinor/sherpa-onnx-whisper-large-v3-french-distil;
        // device pass pending)
        // + whisper large v3 german full fine-tune (GH #183 decision:
        // ships beside turbo as the training-domain pick; FLEURS de
        // 7.48 vs turbo 6.01, CV15 3.00 on its own domain; hosted at
        // pantinor/sherpa-onnx-whisper-large-v3-german; device pass
        // pending)
        // + fritter english (2026-11-07 schema-1 CDN manifest import:
        // Parakeet TDT v2 fine-tune, non-commercial CC-BY-NC-4.0, hosted on
        // the publisher's CDN at a floating latest manifest) + sabich
        // english-hebrew (Hebrish transducer, non-commercial Hebrish terms,
        // same floating-manifest pattern). NOT shipped entry files: the
        // entryUrl IS the schema-1 manifest the importer sniffs.
        // Round 2: + fritter streaming english (Nemotron 0.6B streaming
        // transducer, same manifest dialect; the INDEX entry carries the
        // streaming flag, the manifest has no such field).
        // + parakeet tdt ultra int8 (TASK-970: moondream fine-tune; our 11-language
        // FLEURS bench: 11/11 wins over v3 stock (avg 9.95 vs 12.40 WER); real
        // WhatsApp audio: v3 wins (the read-speech vs real-audio tradeoff) ->
        // catalog alternative, default stays v3; hosted at csukuangfj repo)
        // + canary 1b v2 finnish int8 (TASK-981: the SAME bnoordhuis files
        // as the Dutch entry with fi pinned; our FLEURS fi 9.35 vs Ultra
        // 14.48 vs v3 20.66; device pass done - RSS peak 1.75GB, warm RTF
        // 1.35; it 4.25 and en 5.83 bench legs beside it)
        // - parakeet tdt redux REMOVED (2026-11-12, review round on the
        // push: the entry's name claimed a 327MB download but the catalog
        // dialect fetches loose files totaling 671MB, the same as Ultra,
        // which beats it on quality in every measured language: strictly
        // dominated, false advertising as shipped. The 327MB was the
        // TARBALL size; no tarball path exists in the entry dialect.)
        // + gigaam v4 russian english (TASK-1082, 2026-12-01: the RU quality
        // pick, ~236MB, Altushkins' e2e-rnnt export, MIT; desktop-validated
        // on sherpa 2.0.2 via the nemo_transducer subtype, because the
        // generic transducer path needs decoder-file vocab_size metadata
        // these exports do not carry; pins hashed from the downloaded
        // artifacts, bpe.vocab included so dictionary biasing can arm)
        assertEquals(43, entries.size)

        // TASK-1082: the GigaAM v4 entry surfaces under "ru" and "en";
        // its entryUrl pin is the generic our-repo + committed-asset rule
        // in the asset-pairing test (trimmed here per the simplify round).
        val gigaam = ExternalCatalog.filter(entries, "gigaam")
        assertEquals(1, gigaam.size)
        assertEquals(ModelFamily.TRANSDUCER, gigaam[0].family)
        assertEquals(listOf("ru", "en"), gigaam[0].languages)
        // "ru" matches gigaam + zipformer russian + the two multilingual
        // catalogs that declare ru (parakeet ultra, transcribepsy).
        assertEquals(4, ExternalCatalog.filter(entries, "ru").size)

        // The three schema-1 manifest entries: family/languages from the index,
        // entryUrl is the live manifest (no committed asset; see the
        // asset-pairing test's exemption).
        // TASK-968 follow-up: the streaming twin is BACK. The 7a23e80c pull
        // rested on a refuted premise (the encoder IS a streaming NeMo
        // export: cache tensors, works through OnlineRecognizer; the
        // bundled streaming Nemotron ALSO lacks decode_chunk_len, it is a
        // zipformer-only key). The real bug was the TASK-720 gate applying
        // the zipformer probe to a NeMo export; it now discriminates NeMo
        // exports (model_type "EncDec*") on chunk_shift instead.
        val fritter = ExternalCatalog.filter(entries, "fritter")
        assertEquals(2, fritter.size)
        assertEquals(ModelFamily.TRANSDUCER, fritter[0].family)
        assertEquals(listOf("en"), fritter[0].languages)
        assertEquals("https://models.carrotcakeai.com/asr/fritter/latest/manifest.json",
            fritter[0].entryUrl)
        assertFalse(fritter[0].streaming)
        // The streaming twin: index-authored streaming flag is the ONLY
        // streaming transport for a schema-1 manifest.
        assertEquals("Fritter Streaming English int8 (Nemotron 0.6B, CC-BY-NC)", fritter[1].name)
        assertEquals(ModelFamily.TRANSDUCER, fritter[1].family)
        assertEquals(listOf("en"), fritter[1].languages)
        assertEquals("https://models.carrotcakeai.com/asr/fritter-streaming/latest/manifest.json",
            fritter[1].entryUrl)
        assertTrue(fritter[1].streaming)
        val sabich = ExternalCatalog.filter(entries, "sabich")
        assertEquals(1, sabich.size)
        assertEquals(ModelFamily.TRANSDUCER, sabich[0].family)
        assertEquals(listOf("en", "he"), sabich[0].languages)
        assertEquals("https://cdn.hebrish.app/models/sabich/latest.json", sabich[0].entryUrl)
        assertFalse(sabich[0].streaming)
        // All three carry no authored licence in the index: the manifest's own
        // licence/terms field supplies it at import time.
        assertEquals(null, fritter[0].licence)
        assertEquals(null, sabich[0].licence)

        // TASK-635/643: the omnilingual entry ships in the VERSIONED index
        // (the bundled asset); the unsuffixed index.json is the frozen legacy
        // set for installed apps <=1.13.x.
        val omnilingual = ExternalCatalog.filter(entries, "omnilingual")
        assertEquals(1, omnilingual.size)
        assertEquals(ModelFamily.CTC, omnilingual[0].family)
        // The entry FILE carries the modelType the index cannot: pin it so a
        // drift fails here instead of at install time on a user device.
        val omnilingualJson = java.io.File(
            "src/main/assets/external-catalog/omnilingual-300m.json").readText()
        val omnilingualEntry = org.json.JSONObject(omnilingualJson)
        assertTrue(omnilingualEntry.getString("name").startsWith("Omnilingual ASR 300M"))
        assertEquals("CTC", omnilingualEntry.getString("family"))
        assertEquals("omnilingual_ctc", omnilingualEntry.getString("modelType"))
        assertEquals(2, omnilingualEntry.getJSONArray("files").length())

        val sense = ExternalCatalog.filter(entries, "sense")
        assertEquals(1, sense.size)
        assertEquals(ModelFamily.SENSE_VOICE, sense[0].family)
        // the reporter's Asian-language path: zh finds it via the language
        // code. TASK-663: Dolphin declares zh too, so zh surfaces BOTH
        // (asserted by lookup, not index position: order is the sortedness
        // test's contract, not this one's).
        val zh = ExternalCatalog.filter(entries, "zh")
        assertEquals(2, zh.size)
        assertEquals(setOf(ModelFamily.SENSE_VOICE, ModelFamily.DOLPHIN),
            zh.map { it.family }.toSet())
        assertTrue(zh.any { it == sense[0] })
        // the dolphin entry itself: one by name, and th is dolphin-only
        assertEquals(1, ExternalCatalog.filter(entries, "dolphin").size)
        assertEquals(1, ExternalCatalog.filter(entries, "th").size)

        // TASK-663: pin the three staged entry FILES' family/modelType (the
        // index cannot carry modelType; a drift here fails in CI, not at
        // import time on a user device; the TASK-652 precedent).
        listOf(
            Triple("parakeet-110m-english.json", "CTC" to "nemo_ctc", 2),
            Triple("dolphin-small.json", "DOLPHIN" to "", 2),
            Triple("zipformer-korean.json", "TRANSDUCER" to "", 4),
            Triple("zipformer-vietnamese.json", "TRANSDUCER" to "", 4),
            // TASK-619: the three moonshine entries share the v2 .ort shape
            // (encoder_model.ort + decoder_model_merged.ort + tokens.txt);
            // MOONSHINE takes no modelType.
            Triple("moonshine-spanish.json", "MOONSHINE" to "", 3),
            Triple("moonshine-ukrainian.json", "MOONSHINE" to "", 3),
            Triple("moonshine-vietnamese.json", "MOONSHINE" to "", 3),
            Triple("arabic-small.json", "WHISPER" to "", 3),
            // TASK-769: the Finnish quality pick rides the same pin tripwire
            // as its siblings (family/modelType, file count, sha/size shape).
            Triple("finnish.json", "WHISPER" to "", 3),
            // TASK-954: the Dutch quality pick, same tripwire.
            Triple("dutch.json", "CANARY" to "", 3),
            // TASK-953: the French distil pick (the heavy tier lost to it on
            // every axis and is NOT published).
            Triple("french.json", "WHISPER" to "", 3),
            // TASK-970: the Ultra quality alternative (4-file transducer).
            Triple("parakeet-ultra.json", "TRANSDUCER" to "nemo_transducer", 4),
            // TASK-1082: the RU quality pick; nemo_transducer is
            // load-critical (the generic transducer path needs decoder
            // vocab_size metadata these exports do not carry).
            Triple("gigaam-v4-russian.json", "TRANSDUCER" to "nemo_transducer", 5),
            // GH #183 maintainer decision: the German full fine-tune ships
            // ALONGSIDE turbo (domain pick: CV15 3.00 on its training
            // domain, FLEURS 7.48 vs turbo 6.01 on ours).
            Triple("german-large.json", "WHISPER" to "", 3),
        ).forEach { (file, pin, fileCount) ->
            val obj = org.json.JSONObject(
                RepoFiles.readText("src/main/assets/external-catalog/$file"))
            assertEquals("$file family", pin.first, obj.getString("family"))
            assertEquals("$file modelType", pin.second, obj.getString("modelType"))
            val files = obj.getJSONArray("files")
            assertEquals("$file files pinned", fileCount, files.length())
            if (file == "zipformer-vietnamese.json") {
                // TASK-719: the uppercase-trained model must ship with the
                // lowering option or its transcripts arrive shouting-case.
                assertEquals("true",
                    obj.getJSONObject("options").getString("text.lowercase"))
            }
            // sha/size pins: a flipped hex digit must fail HERE, not at
            // download verification on a user device (review round 2).
            for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                assertTrue("$file files[$i] sha256 must be 64 hex chars",
                    Regex("^[0-9a-f]{64}$").matches(f.getString("sha256")))
                assertTrue("$file files[$i] size must be positive", f.getLong("size") > 0)
            }
        }
        // TASK-619 review: pin each moonshine entry file's OWN languages
        // array (the coverage pins below read the INDEX, and the uk and vi
        // files differ only by URL and hashes, so a copy-paste drift would
        // ship wrong metadata with every test green; the indicconformer
        // precedent pins languages in-file too).
        listOf(
            "moonshine-spanish.json" to "es",
            "moonshine-ukrainian.json" to "uk",
            "moonshine-vietnamese.json" to "vi",
            "finnish.json" to "fi",
            "dutch.json" to "nl",
            "french.json" to "fr",
            "parakeet-ultra.json" to "en",
            "german-large.json" to "de",
            "gigaam-v4-russian.json" to "ru",
        ).forEach { (file, lang) ->
            val obj = org.json.JSONObject(
                RepoFiles.readText("src/main/assets/external-catalog/$file"))
            assertEquals("$file language", lang, obj.getJSONArray("languages").getString(0))
        }
        // TASK-770: TWO arabic entries now (the v1 turbo quality pick and
        // the small v2 light option); both surface via "arabic" and "ar".
        val arabic = ExternalCatalog.filter(entries, "arabic")
        assertEquals(2, arabic.size)
        val byCode = ExternalCatalog.filter(entries, "ar")
        assertEquals(arabic, byCode)
        assertEquals(ModelFamily.WHISPER, arabic[0].family)
        assertEquals(ModelFamily.WHISPER, arabic[1].family)

        // TASK-550: the fa code surfaces the Persian entry alone. The matcher
        // prefix-matches name WORDS and language codes: no OTHER entry may
        // declare fa, and no name word OUTSIDE the two arabic entries starts
        // with "ar" (the arabic pair matches "ar" BY DESIGN since TASK-770,
        // so filter("ar") == filter("arabic") == both).
        val persian = ExternalCatalog.filter(entries, "fa")
        // TASK-997: the streaming Nemotron joins the Shenava entry under fa.
        assertEquals(2, persian.size)
        assertEquals(ModelFamily.TRANSDUCER, persian[0].family)
        // "ry" is an inner substring of "Canary": word matching keeps it silent
        assertTrue(ExternalCatalog.filter(entries, "ry").isEmpty())
        // a real name word still finds the four flash entries plus the
        // Dutch 1B pick (TASK-954) and the Finnish 1B twin (TASK-981)...
        assertEquals(6, ExternalCatalog.filter(entries, "canary").size)
        // ...and the "de" code surfaces every German-capable entry via
        // languages (TASK-596: orukeet now declares its full 24-language
        // set, so it joins the German results; TASK-855: transcribepsy
        // EU declares de too)
        assertEquals(8, ExternalCatalog.filter(entries, "de").size)
        // TASK-652: the six IndicConformer entries surface via their codes.
        // TASK-663: Dolphin declares the same six codes, so each surfaces
        // exactly the IndicConformer entry plus Dolphin (order: Dolphin first).
        listOf("bn", "gu", "hi", "mr", "ta", "te").forEach { code ->
            assertEquals("filter($code) must surface IndicConformer and Dolphin",
                2, ExternalCatalog.filter(entries, code).size)
        }
        assertEquals(6, ExternalCatalog.filter(entries, "indicconformer").size)
        // TASK-619: the moonshine light tier. By family name all three; by
        // code: uk = omnilingual + orukeet + moonshine, vi = dolphin +
        // zipformer + moonshine, es gains its very-light row alongside
        // canary/kroko/orukeet.
        val moonshine = ExternalCatalog.filter(entries, "moonshine")
        assertEquals(3, moonshine.size)
        assertEquals(setOf(ModelFamily.MOONSHINE), moonshine.map { it.family }.toSet())
        assertEquals(4, ExternalCatalog.filter(entries, "uk").size)
        assertEquals(3, ExternalCatalog.filter(entries, "vi").size)
        // TASK-855: transcribepsy EU declares es (and the other 19).
        assertEquals(6, ExternalCatalog.filter(entries, "es").size)
    }

    /** TASK-652 review: pin the six entry files like the omnilingual
     *  precedent (a typo in modelType, sha, or size must fail HERE, not at
     *  import time on a user device), and pair every index entryUrl
     *  basename with a committed asset file (hebrew.json has been dead
     *  weight since 2026-09-20 because nothing performs this check). */
    @Test
    fun `indicconformer entry files carry the expected shape and every index entry has its asset`() {
        // ONE parse of the bundled index feeds both the name set and the
        // entryUrl lookup below (review round 2: the previous shape read the
        // file twice inside this test).
        val parsedIndex = ExternalCatalog.parseIndex(RepoFiles.readText(BUNDLED_INDEX_PATH))
        val indexNames = parsedIndex.map { it.name }.toSet()
        for (code in listOf("bn", "gu", "hi", "mr", "ta", "te")) {
            val json = RepoFiles.readText("src/main/assets/external-catalog/indicconformer-$code.json")
            val obj = org.json.JSONObject(json)
            assertEquals("CTC", obj.getString("family"))
            assertEquals("nemo_ctc", obj.getString("modelType"))
            assertEquals(code, obj.getJSONArray("languages").getString(0))
            assertEquals(2, obj.getJSONArray("files").length())
        }
        // OUR entries' entryUrl basenames must be committed assets. Entries
        // hosted elsewhere (the schema-1 CDN manifests since 2026-11-07, and
        // any future publisher-hosted entry) are exempt: their entryUrl IS
        // the live document, fetched and sniffed at import time, so there is
        // deliberately no committed asset. The rule is inverted from the
        // original all-entries form so a new CDN entry is auto-admitted
        // without touching this test; our-repo URLs stay enforced (index
        // parsed ONCE, not per entry).
        val ourRawPrefix = "https://raw.githubusercontent.com/RisorseArtificiali/"
        val assetDir = RepoFiles.resolve("src/main/assets/external-catalog")
        val assets = assetDir.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        val byName = parsedIndex.associateBy { it.name }
        indexNames.forEach { name ->
            val entry = requireNotNull(byName[name]) { "index entry $name missing" }
            if (!entry.entryUrl.startsWith(ourRawPrefix)) return@forEach
            val basename = java.io.File(entry.entryUrl).name
            assertTrue("our-repo index entry $name references $basename but no such asset exists",
                basename in assets)
        }
    }

    @Test
    fun `every index entryUrl is an absolute URL`() {
        // TASK-652: the dialog fetches entryUrl via OkHttp with no base
        // resolution; a relative path throws at tap-to-import time. The
        // simplify review caught exactly this bug in the IndicConformer
        // batch; pin it so no future entry ships relative.
        val text = RepoFiles.readText(BUNDLED_INDEX_PATH)
        ExternalCatalog.parseIndex(text).forEach {
            assertTrue("relative entryUrl: ${it.name} -> ${it.entryUrl}",
                it.entryUrl.startsWith("https://"))
        }
    }

    @Test
    fun `bundled index is alphabetically sorted by display name`() {
        // Only OUR curated file is held to the rule: parseIndex deliberately
        // keeps input order so a custom/remote catalog may ship unsorted.
        val text = RepoFiles.readText(BUNDLED_INDEX_PATH)
        val names = ExternalCatalog.parseIndex(text).map { it.name }
        assertEquals(names.sortedBy { it.lowercase() }, names)
    }

    @Test
    fun `frozen legacy index for installed base stays parseable at its frozen count`() {
        // TASK-643: index.json is the live remote index for every installed
        // app <=1.13.x. It must stay parseable, at 14 entries, and a strict
        // subset of the versioned index (a compatible fix may edit an entry,
        // nothing may be added or broken).
        val legacy = ExternalCatalog.parseIndex(
            RepoFiles.readText("src/main/assets/external-catalog/index.json"))
        assertEquals(14, legacy.size)
        val versioned = ExternalCatalog.parseIndex(RepoFiles.readText(BUNDLED_INDEX_PATH))
        val versionedByName = versioned.associateBy { it.name }
        // Shared entries must stay in SYNC (the runbook's compatible fixes
        // apply to every live file): pin entryUrl equality, the field a
        // mirror fix touches, not just name presence.
        legacy.forEach { entry ->
            val match = versionedByName[entry.name]
            assertNotNull("legacy entry missing from the versioned index: ${entry.name}", match)
            assertEquals("entryUrl drifted between legacy and versioned: ${entry.name}",
                entry.entryUrl, match!!.entryUrl)
        }
        // Exactly one versioned index ships: the running build reads only its
        // own version's file; stale ones are dead APK weight.
        val versionedFiles = RepoFiles.resolve("src/main/assets/external-catalog")
            .listFiles { f -> f.name.matches(Regex("index-.*\\.json")) }
        assertEquals(1, versionedFiles?.size)
    }

    @Test
    fun `every catalog index entry is listed in the model catalog doc`() {
        // Sync contract: adding an index entry requires its exact name to
        // appear in docs/model-catalog.md, so the user-facing model list
        // cannot drift from the catalog the app serves.
        val text = RepoFiles.readText(BUNDLED_INDEX_PATH)
        val doc = RepoFiles.readText("../docs/model-catalog.md")
        ExternalCatalog.parseIndex(text).forEach {
            assertTrue("docs/model-catalog.md community table is missing ${it.name}", doc.contains(it.name))
        }
    }
}
