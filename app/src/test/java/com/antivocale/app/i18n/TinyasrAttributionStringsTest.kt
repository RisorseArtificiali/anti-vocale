package com.antivocale.app.i18n

import com.antivocale.app.testing.RepoFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * TASK-1411 AC3 pins for the TinyASR attribution strings. The licence line
 * on the TinyASR card carries its dataset-card link through an
 * <annotation link="yodas"> tag: annotatedStringResource turns that tag
 * into the range the card wires LinkAnnotation onto, and getString()
 * DROPS spans, so a locale that drops or renames the tag renders the line
 * linkless without any resource error. The uz pack description carries the
 * upstream kotib.ai credit; a locale missing the string silently falls
 * back to English through the normal resource pipeline, so a fallback-
 * based guard cannot see the gap either. Both pins therefore read the
 * locale XML FILES, not resolved resources.
 */
class TinyasrAttributionStringsTest {

    /** Every shipped locale file: the default plus every values-* dir. */
    private fun localeFiles(): List<Pair<String, File>> {
        val res = RepoFiles.resolve("src/main/res")
        val dirs = res.listFiles { f -> f.isDirectory }
            ?.map { it.name }
            ?.filter { it.startsWith("values-") }
            ?.sorted() ?: emptyList()
        return (listOf("values" to RepoFiles.resolve("src/main/res/values/strings.xml")) +
            dirs.map { it to res.resolve("$it/strings.xml") })
            .filter { it.second.isFile }
    }

    private fun stringElement(file: File, name: String): Element? {
        val doc = DocumentBuilderFactory.newInstance()
            .also { it.isNamespaceAware = false }
            .newDocumentBuilder()
            .parse(file)
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length)
            .map { nodes.item(it) as Element }
            .firstOrNull { it.getAttribute("name") == name }
    }

    /** The flattened text of a string element, including child-annotation
     *  markup reconstructed as `<annotation link="value">text</annotation>`. */
    private fun flattened(el: Element): String {
        val sb = StringBuilder()
        var node = el.firstChild
        while (node != null) {
            when (node) {
                is org.w3c.dom.Text -> sb.append(node.wholeText)
                is Element -> {
                    val attrs = (0 until node.attributes.length)
                        .joinToString(" ") { i ->
                            val a = node.attributes.item(i)
                            "${a.nodeName}=\"${a.nodeValue}\""
                        }
                    sb.append("<${node.tagName} $attrs>${flattened(node)}</${node.tagName}>")
                }
            }
            node = node.nextSibling
        }
        return sb.toString()
    }

    @Test
    fun `every shipped locale defines both TinyASR attribution strings`() {
        val files = localeFiles()
        assertTrue("no locale files found", files.isNotEmpty())
        files.forEach { (dir, file) ->
            assertTrue("$dir is missing tinyasr_license_attribution",
                stringElement(file, "tinyasr_license_attribution") != null)
            assertTrue("$dir is missing tinyasr_variant_description_uz",
                stringElement(file, "tinyasr_variant_description_uz") != null)
        }
    }

    @Test
    fun `the licence line keeps its link annotation and proper nouns in every locale`() {
        localeFiles().forEach { (dir, file) ->
            val el = stringElement(file, "tinyasr_license_attribution")
                ?: return@forEach // the coverage test names the missing file
            val flat = flattened(el)
            // Exactly one dataset-card link tag around the dataset name.
            assertEquals("$dir: tinyasr_license_attribution must carry exactly one " +
                "<annotation link=\"yodas\">YODAS v3</annotation> span (the card wires the " +
                "dataset-card LinkAnnotation onto that range)", 1,
                Regex("<annotation link=\"yodas\">YODAS v3</annotation>").findAll(flat).count())
            // Proper nouns and licence names stay untranslated.
            listOf("Apache License 2.0", "CC BY 3.0", "ESPnet", "YODAS v3").forEach { noun ->
                assertTrue("$dir: tinyasr_license_attribution lost the untranslated " +
                    "proper noun $noun: $flat", flat.contains(noun))
            }
        }
    }

    @Test
    fun `the uz pack description keeps the kotib credit and its catalog slots in every locale`() {
        localeFiles().forEach { (dir, file) ->
            val el = stringElement(file, "tinyasr_variant_description_uz")
                ?: return@forEach // the coverage test names the missing file
            val flat = flattened(el)
            assertTrue("$dir: tinyasr_variant_description_uz lost the kotib.ai credit: $flat",
                flat.contains("kotib.ai"))
            // The catalog declares size + langs slots on this description, so
            // the runtime formats %1$d and %2$s into it (ModelSizePlaceholder-
            // GuardTest pins the formatting; this pins the FILE carries them,
            // which fallback-based resolution cannot see).
            assertTrue("$dir: tinyasr_variant_description_uz lost the %1\$d size slot: $flat",
                flat.contains("%1\$d"))
            assertTrue("$dir: tinyasr_variant_description_uz lost the %2\$s langs slot: $flat",
                flat.contains("%2\$s"))
        }
    }
}
