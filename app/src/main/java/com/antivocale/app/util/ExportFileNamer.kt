package com.antivocale.app.util

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * GH #185: derives a text-export file name from the source audio's own
 * name, so a transcript saved from the share chooser sits next to its
 * audio ("Hello.ogg" -> "Hello.ogg.txt"). The audio keeps its extension
 * in the name on purpose: the pair sorts together and the origin stays
 * readable in any file listing.
 *
 * GH #223 / TASK-1195 adds [Scheme.AUDIO_STEM] (the audio's stem, no
 * audio extension: subtitle players pair by stem) and makes the naming a
 * property of the RESOLVED export format: the disambiguating suffix
 * (TXT_TIMED -> "_timed", SRT_WORD -> "_word") follows the format AFTER
 * resolveExport's degradation, and [realSourceName] decides whether a
 * stored filePath carries a real display name at all (the auto-save lane
 * falls back to its legacy scheme when it does not).
 */
object ExportFileNamer {

    /**
     * ISO_LOCAL_DATE, not a locale pattern: locale dates can carry "/" or
     * "," and a file provider rejects the resulting name.
     */
    private val DATE = DateTimeFormatter.ISO_LOCAL_DATE

    /**
     * The three schemes; the share dialog offers the first two, the
     * auto-save stem arm uses the third. Appended, never reordered:
     * nothing persists the scheme by ordinal today (the menu names the
     * enum constants directly), and that must stay true.
     */
    enum class Scheme { AUDIO_NAME, AUDIO_NAME_DATE, AUDIO_STEM }

    /**
     * The path's own base name, sanitized: separators stripped, trimmed,
     * "." and ".." rejected. Null when nothing usable remains (no path, a
     * blank name, or one that normalizes away).
     */
    fun sanitizeBaseName(raw: String?): String? {
        val name = raw
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        return if (name.isEmpty() || name == "." || name == "..") null else name
    }

    /**
     * The export file name for [scheme] in [format]'s extension, or null
     * when no audio file is known (text entries, rows without a path): the
     * caller keeps its current naming rather than inventing a stem.
     * [today] is injectable so tests pin the date.
     *
     * The disambiguating suffix belongs to the RESOLVED format (GH #223):
     * a TXT_TIMED degraded to plain text must not be named _timed, so the
     * suffix is looked up from the format the caller actually writes.
     */
    fun fileName(
        audioFilePath: String?,
        scheme: Scheme,
        format: SubtitleFormatter.Format,
        today: LocalDate = LocalDate.now(),
    ): String? {
        val name = sanitizeBaseName(audioFilePath) ?: return null
        val suffix = format.suffix
        // The audio's own extension survives byte-limit truncation on the
        // double-extension arms (the pairing philosophy depends on it), so
        // each arm hands over (base, audioExt) and only the base is cut.
        val (base, audioExt) = when (scheme) {
            Scheme.AUDIO_NAME -> splitExtension(name)
            Scheme.AUDIO_NAME_DATE -> splitExtension(datedName(name, today))
            Scheme.AUDIO_STEM -> (stem(name) ?: return null) to ""
        }
        // The provider display-name floor (255 bytes) bounds the WHOLE
        // name: the base leaves room for the suffix, the extension and
        // uniqueName's dedup counter, cut on UTF-8 bytes.
        val budget = MAX_NAME_BYTES -
            suffix.toByteArray(Charsets.UTF_8).size -
            ".${format.extension}".toByteArray(Charsets.UTF_8).size -
            DEDUP_RESERVE_BYTES
        if (budget <= 0) return null
        val extBytes = audioExt.toByteArray(Charsets.UTF_8).size
        if (budget - extBytes <= 0) return null
        val fitted = fitUtf8Bytes(base, budget - extBytes)
        return "$fitted$audioExt$suffix.${format.extension}"
    }

    /**
     * GH #223 (TASK-1195): the share lane's audio-stem file name for the
     * RESOLVED format, or null when the row's audio path carries no real
     * display name (sandbox-staged rows keep their current naming).
     */
    fun shareStemFileName(audioFilePath: String?, format: SubtitleFormatter.Format): String? =
        realSourceName(audioFilePath)?.let { fileName(it, Scheme.AUDIO_STEM, format) }

    /**
     * The .txt export name for [scheme], or null when no audio file is
     * known (text entries, rows without a path): the caller keeps its
     * current naming rather than inventing a stem. Thin delegate of
     * [fileName]; every historical caller and test runs through it
     * unchanged.
     */
    fun txtFileName(
        audioFilePath: String?,
        scheme: Scheme,
        today: LocalDate = LocalDate.now(),
    ): String? = fileName(audioFilePath, scheme, SubtitleFormatter.Format.TXT, today)

    /**
     * GH #223: whether a stored filePath carries a REAL source display
     * name, and which one. Null means "no honest name": the auto-save
     * lane keeps its legacy scheme. Each intake's staging shape is
     * verified in its producer (see ExportFileNamerSourceNameTest for the
     * origin table):
     *
     * - share intake, History browse and the folder watch stage through
     *   SharedAudioHandler's random arm ("shared_<millis>_<8hex>"), an
     *   app-generated name, not a display name;
     * - voice notes stage as "voicenote_<namespace><source name>" (the
     *   source name preserved, the prefix is namespace bookkeeping, so it
     *   is stripped and the real PTT/watched name returned);
     * - "recording" is SharedAudioHandler's share-OUT fallback constant
     *   and stands in for any in-app recording fallback;
     * - benchmark and retranscribe rows carry the original real path.
     */
    fun realSourceName(filePath: String?): String? {
        // The same tail extraction sanitizeBaseName owns (segment split,
        // trim, "."/".." rejection); the rejected shapes have no display
        // name to recover.
        val last = sanitizeBaseName(filePath) ?: return null
        if (SharedAudioHandler.isStagedCopyName(last)) return null
        if (last == SharedAudioHandler.AUDIO_SHARE_FALLBACK_NAME ||
            last.substringBeforeLast('.', "") == SharedAudioHandler.AUDIO_SHARE_FALLBACK_NAME
        ) {
            return null
        }
        if (last.startsWith(VOICENOTE_PREFIX)) {
            val rest = last.removePrefix(VOICENOTE_PREFIX)
                .let { stripped ->
                    NAMESPACE_PREFIXES.firstOrNull { stripped.startsWith(it) }
                        ?.let { stripped.removePrefix(it) } ?: stripped
                }
            return if (rest.isEmpty() || rest == "." || rest == "..") null else rest
        }
        return last
    }

    /**
     * The audio's own stem: everything before the LAST extension, with
     * trailing dot-and-space junk ("clip .", "clip..") cleaned off. A
     * leading-dot name (".ogg") has no real extension, so it is kept
     * whole; a name that cleans away to nothing has no usable stem.
     */
    private fun stem(name: String): String? {
        val (base, _) = splitExtension(name)
        val s = base.trim().trimEnd('.', ' ')
        return s.ifEmpty { null }
    }

    /** The name split at its LAST extension: ("Hello", ".ogg"); a
     *  leading-dot name has no real extension and stays whole. */
    private fun splitExtension(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) to name.substring(dot) else name to ""
    }

    /**
     * The AUDIO_NAME_DATE form: the date lands inside the audio's own
     * extension so both schemes keep the same shape
     * ("Hello_2026-11-06.ogg").
     */
    private fun datedName(name: String, today: LocalDate): String {
        val (base, ext) = splitExtension(name)
        if (ext.isNotEmpty()) return "${base}_${today.format(DATE)}$ext"
        return "${name}_${today.format(DATE)}"
    }

    /**
     * The disambiguating suffix, a property of the RESOLVED format
     * (GH #223): TXT and TXT_TIMED share the "txt" extension and SRT and
     * SRT_WORD share "srt", so a same-stem pair would be
     * indistinguishable without it.
     */
    private val SubtitleFormatter.Format.suffix: String
        get() = when (this) {
            SubtitleFormatter.Format.TXT_TIMED -> "_timed"
            SubtitleFormatter.Format.SRT_WORD -> "_word"
            else -> ""
        }

    /** 255 bytes: the display-name floor every SAF provider honors. */
    private const val MAX_NAME_BYTES = 255

    /**
     * Room for uniqueName's dedup counter ("_2" up to "_9999"; the counter
     * itself is unbounded, so this reserve is the practical ceiling a
     * same-stem burst can rely on).
     */
    private const val DEDUP_RESERVE_BYTES = 5

    private const val VOICENOTE_PREFIX = "voicenote_"

    /**
     * The per-source namespace prefixes VoiceNoteSource declares (WhatsApp
     * is the empty one): derived, so a future source cannot leave this
     * detector silently stale.
     */
    private val NAMESPACE_PREFIXES =
        com.antivocale.app.data.VoiceNoteSource.entries
            .map { it.idNamespace }
            .filter { it.isNotEmpty() }

    /**
     * [text] cut to at most [maxBytes] UTF-8 bytes on whole code points
     * (never a lone surrogate), trailing whitespace trimmed off the cut.
     * Short strings pass through untouched.
     */
    private fun fitUtf8Bytes(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        var bytes = 0
        var cut = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val width = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate() -> 4
                else -> 3
            }
            if (bytes + width > maxBytes) break
            val advance = if (width == 4) 2 else 1
            bytes += width
            cut = i + advance
            i += advance
        }
        return text.substring(0, cut).trimEnd()
    }
}
