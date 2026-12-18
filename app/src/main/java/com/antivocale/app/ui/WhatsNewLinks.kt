package com.antivocale.app.ui

import androidx.annotation.StringRes
import com.antivocale.app.R

/**
 * TASK-1212 (maintainer request 2026-12-18): the What's-New popup's deep
 * links, one per new feature that a Settings surface controls, so an
 * updating user can jump straight to where the feature lives instead of
 * hunting for it. The labels REUSE the localized titles of the target
 * surfaces (no strings of their own: nothing to translate, and the label
 * can never drift from the page it opens). Keyed by the RELEASED version
 * name (a -SNAPSHOT dev build matches its base version, so the trial
 * build shows the links the release will); a version with no entry shows
 * the plain dialog exactly as before.
 *
 * The mapping is version-keyed, not bullet-keyed: the store bullets are
 * localized prose shared with the listing and cannot carry machine
 * syntax, and their order is a release-time editorial decision. Each
 * release's links are authored in the same sitting as its notes, and
 * [WhatsNewLinksTest] pins the set so an accidental edit is loud.
 *
 * Label rule: reuse a target surface's title only when its text also
 * works as a standalone jump label; a title that reads as prose or an
 * action gets its own dedicated string instead (one string, all
 * locales, tracked in docs/i18n).
 */
data class WhatsNewLink(
    @StringRes val labelRes: Int,
    val destination: AppNavigation.Destination,
)

object WhatsNewLinks {

    /** The current version's links; empty when the version has none. */
    fun forVersion(versionName: String): List<WhatsNewLink> =
        when (versionName.substringBefore("-SNAPSHOT")) {
            "1.19.1" -> listOf(
                // The reading modes (sheet, bubble, notification) and their
                // default: the reading-mode card sits in the transcription
                // section of the main tree.
                WhatsNewLink(
                    R.string.reading_mode_title,
                    AppNavigation.Destination.SettingsSection("transcription"),
                ),
                // The WhatsApp voice-note pipeline (detection, sender names,
                // received-only): its dedicated sub-page.
                WhatsNewLink(
                    R.string.voice_note_settings_title,
                    AppNavigation.Destination.SettingsSubPage(
                        AppNavigation.SUBPAGE_KEY_VOICE_NOTES),
                ),
                // The first-run tour with the reading-mode picker can be
                // replayed from the feedback section.
                WhatsNewLink(
                    R.string.settings_replay_tour,
                    AppNavigation.Destination.SettingsSection("feedback"),
                ),
            )
            else -> emptyList()
        }
}
