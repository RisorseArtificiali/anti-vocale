package com.antivocale.app.i18n

import com.antivocale.app.testing.RepoFiles
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1221 AC8 guard (maintainer decision 2026-12-27): the Italian copy
 * names the Android bubble feature bolla in the singular and bolle in the
 * plural, never the English word bubble. Before the decision values-it
 * mixed the two spellings inside one sentence (the old gate hint read
 * "Le impostazioni bubble di sistema" and ended "fluttuare come bolle"),
 * and nothing kept the English word from re-entering the file through a
 * later edit. This guard fails on any user-facing Italian text that still
 * carries the English word, so the wording choice is enforced by the
 * suite instead of by memory: every XML file under values-it is scanned,
 * both string bodies and plurals item bodies, so a future split-out file
 * or a plurals entry cannot smuggle the word past the check. Grammatical
 * agreement (una bolla, la bolla, le impostazioni delle bolle di sistema)
 * stays a human review concern; only the word itself is checked
 * mechanically.
 *
 * Reads the res files from disk through the one repo-file locator, the
 * same convention as StringResourceParityTest (including its walk of the
 * locale directory).
 */
class ItalianBubbleCopyTest {

    private val englishWord = Regex("(?i)\\bbubbles?\\b")

    @Test
    fun `values-it never uses the English word bubble`() {
        val localeDir = RepoFiles.resolve("src/main/res/values-it")
        val offenders = localeDir.listFiles { f -> f.isFile && f.extension == "xml" }
            .orEmpty()
            .sortedBy { it.name }
            .flatMap { file ->
                val doc = parse(file)
                stringOffenders(doc) + pluralsOffenders(doc)
            }
        assertTrue(
            "Italian resources still using the English word bubble (must read bolla/bolle): $offenders",
            offenders.isEmpty()
        )
    }

    private fun parse(file: File) =
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)

    private fun stringOffenders(doc: org.w3c.dom.Document): List<String> {
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).mapNotNull { index ->
            val node = nodes.item(index)
            // Non-null access on purpose, the StringResourceParityTest stance:
            // a <string> element without a name attribute is malformed
            // resources and must fail loudly, not slip past the guard.
            val key = node.attributes.getNamedItem("name").nodeValue
            val text = node.textContent
            if (englishWord.containsMatchIn(text)) "$key: $text" else null
        }
    }

    private fun pluralsOffenders(doc: org.w3c.dom.Document): List<String> {
        val blocks = doc.getElementsByTagName("plurals")
        return (0 until blocks.length).flatMap { index ->
            val plural = blocks.item(index) as org.w3c.dom.Element
            val pluralKey = plural.attributes.getNamedItem("name").nodeValue
            val items = plural.getElementsByTagName("item")
            (0 until items.length).mapNotNull { itemIndex ->
                val item = items.item(itemIndex)
                val quantity = item.attributes.getNamedItem("quantity").nodeValue
                val text = item.textContent
                if (englishWord.containsMatchIn(text)) "$pluralKey[$quantity]: $text" else null
            }
        }
    }
}
