package com.antivocale.app.service

import android.content.Context
import android.content.Intent
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import com.antivocale.app.MainActivity
import com.antivocale.app.R
import com.antivocale.app.data.ShareShortcutIcons
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.util.AppInfoUtils

/**
 * The conversation one result bubble belongs to (TASK-1201): the
 * [Person] the conversation notification renders as and the shortcut id
 * the bubble's metadata references. A pure value the factory derives from
 * the run's facts and reuses for the shortcut, the style, and the
 * notification's shortcutId.
 */
data class BubbleConversation(
    val shortcutId: String,
    val person: Person,
)

/**
 * TASK-1201: the conversation-shortcut lifecycle the Android Bubble API
 * requires. The mechanism was proven on device 2026-12-10 (the
 * OP_BUBBLE_SPIKE spike): a MessagingStyle notification bubbles only when
 * it references a published long-lived CONVERSATION shortcut, and the
 * shortcut must exist BEFORE the notification posts or the metadata
 * silently does not apply. [publish] runs inside the notification
 * builder's bubble arm so every post and repost path satisfies that
 * ordering by construction.
 *
 * [pruneStale] closes the lifecycle: when the last row of a conversation
 * leaves the history, its dynamic shortcut goes too (a stale long-lived
 * shortcut would linger in the system's conversation surfaces with
 * nothing behind it).
 */
object BubbleConversations {

    /** Our dynamic shortcuts' id prefix; nothing else may use it. */
    internal const val SHORTCUT_PREFIX = "reading-bubble-"

    /** TASK-1204: bound our shortcuts well below the ~15 app-wide cap (share/model need the rest). */
    internal const val MAX_READING_BUBBLE_SHORTCUTS = 5

    /**
     * The conversation for a completed run: the sender when the identity
     * match labeled the note (scoped to the source app: a name is a person
     * in an app, not a global identity), else the source app, else the
     * app itself (Tasker and similar sources with no conversation of
     * their own).
     */
    fun forResult(
        context: Context,
        senderName: String?,
        sourcePackage: String?,
        taskId: String? = null,
    ): BubbleConversation {
        val displayName = senderName?.takeIf { it.isNotBlank() }
            ?: AppInfoUtils.getAppName(context, sourcePackage)
                .takeIf { it.isNotBlank() }
            ?: context.getString(R.string.app_name)
        return BubbleConversation(
            shortcutId = shortcutIdFor(senderName, sourcePackage, taskId),
            person = Person.Builder()
                .setName(displayName)
                .setImportant(true)
                .build(),
        )
    }

    /**
     * The stable shortcut id for a conversation key. TASK-1201 device fix:
     * the taskId is part of the identity so each transcription result gets
     * its OWN bubble; a shared shortcut made Android deduplicate subsequent
     * results into the first bubble's conversation (invisible on ColorOS,
     * where no collapsed head is drawn, the second result vanished).
     */
    fun shortcutIdFor(senderName: String?, sourcePackage: String?, taskId: String? = null): String {
        val identity = when {
            !taskId.isNullOrBlank() -> "t:$taskId"
            !senderName.isNullOrBlank() -> "s:$senderName@${sourcePackage.orEmpty()}"
            !sourcePackage.isNullOrBlank() -> "a:$sourcePackage"
            else -> "self"
        }
        return SHORTCUT_PREFIX + Integer.toHexString(identity.hashCode())
    }

    /**
     * Publishes (or refreshes) the conversation shortcut. Re-pushing on a
     * repost is the intended use: it refreshes the ranking so the
     * shortcut outlives the notification that references it.
     * TASK-1204: per-task shortcuts are bounded to [MAX_READING_BUBBLE_SHORTCUTS]:
     * Android caps dynamic shortcuts (~15 per app shared with share/model
     * shortcuts), and unbounded growth silently evicts launcher shortcuts.
     * pushDynamicShortcut already evicts the lowest-ranked on overflow, but
     * we bound explicitly so the eviction never lands on a share/model
     * shortcut: our own oldest reading-bubble shortcuts go first.
     */
    fun publish(context: Context, conversation: BubbleConversation) {
        // A shortcut failure must never eat the notification post: the
        // system degrades to a plain conversation notification.
        runCatching {
            val shortcut = ShortcutInfoCompat.Builder(context, conversation.shortcutId)
                .setShortLabel(conversation.person.name ?: context.getString(R.string.app_name))
                .setLongLived(true)
                .setPerson(conversation.person)
                .setIsConversation()
                .setIntent(
                    Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW))
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
            // TASK-1204 bound, fable-withdrawal fix: lastChangedTimestamp is
            // REWRITTEN for every dynamic shortcut when ranks shift (all
            // carry the same value), so sortedByDescending on it is a stable
            // tie that preserves insertion order: drop(MAX) removed the
            // NEWEST shortcuts, breaking every result after the fifth.
            // Fix: never prune the shortcut just pushed (the notification
            // references it), and order the rest by rank descending (higher
            // rank = pushed earlier = older): the oldest go first.
            val others = ShortcutManagerCompat.getDynamicShortcuts(context)
                .filter { it.id.startsWith(SHORTCUT_PREFIX) && it.id != conversation.shortcutId }
            val total = others.size + 1 // + the one just pushed
            if (total > MAX_READING_BUBBLE_SHORTCUTS) {
                val excess = total - MAX_READING_BUBBLE_SHORTCUTS
                ShortcutManagerCompat.removeDynamicShortcuts(
                    context,
                    others.sortedByDescending { it.rank }.take(excess).map { it.id })
            }
        }
    }

    /**
     * Removes our dynamic shortcuts whose ids are not in [liveShortcutIds]
     * (the history's live conversation set, from the DAO's distinct-key
     * projection). Foreign shortcuts are never touched. Below the bubble
     * gate no reading-bubble shortcut can exist ([publish] is unreachable),
     * so the prune is provably a no-op there.
     */
    fun pruneStale(context: Context, liveShortcutIds: Set<String>) {
        if (!ReadingMode.bubbleAvailableAt(android.os.Build.VERSION.SDK_INT)) return
        runCatching {
            val stale = ShortcutManagerCompat.getDynamicShortcuts(context)
                .map { it.id }
                .filter { it.startsWith(SHORTCUT_PREFIX) && it !in liveShortcutIds }
            if (stale.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, stale)
            }
        }
    }

    /**
     * TASK-1204 cleanup: the single-row delete's own shortcut removal. The
     * task-scoped shortcut of exactly the deleted row goes; no live-set
     * rebuild (the full-table taskId scan the wave prune paid per row).
     * Below the bubble gate this is provably a no-op, like [pruneStale].
     */
    fun removeForTask(context: Context, taskId: String) {
        if (!ReadingMode.bubbleAvailableAt(android.os.Build.VERSION.SDK_INT)) return
        runCatching {
            ShortcutManagerCompat.removeDynamicShortcuts(
                context, listOf(shortcutIdFor(null, null, taskId)))
        }
    }

    /**
     * The bubble head's collapsed avatar: the conversation's initial on
     * the app's brand color, the same adaptive-canvas law the share
     * shortcuts' icons follow (ShareShortcutIcons owns the raster
     * contract). The seed is the app name for the self conversation.
     */
    fun bubbleIcon(context: Context, conversation: BubbleConversation) =
        androidx.core.graphics.drawable.IconCompat.createWithAdaptiveBitmap(
            ShareShortcutIcons.createAdaptiveIcon(
                conversation.person.name?.toString() ?: context.getString(R.string.app_name),
                androidx.core.content.ContextCompat.getColor(context, R.color.primary),
            )
        )

    /**
     * The expanded bubble's desired height: 62% of the screen height in
     * dp, the maintainer's spike pick (OP_BUBBLE_SPIKE, 2026-12-10), the
     * one owner of the formula for the factory and the debug spike.
     */
    fun bubbleDesiredHeightDp(context: Context): Int {
        val metrics = context.resources.displayMetrics
        return ((metrics.heightPixels / metrics.density) * 0.62f).toInt()
    }
}
