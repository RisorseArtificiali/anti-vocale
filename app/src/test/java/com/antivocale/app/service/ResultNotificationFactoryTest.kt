package com.antivocale.app.service

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.AppNotificationPreferences
import com.antivocale.app.receiver.NotificationActionReceiver
import com.antivocale.app.MainActivity
import com.antivocale.app.ui.ReadingMode
import com.antivocale.app.ui.TranscriptSheetActivity
import com.antivocale.app.receiver.TaskerRequestReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Robolectric tests for the shared result-notification builder (TASK-327);
 * layout and actions only. The reserved-notification-id contract lives in
 * ReservedNotificationIdContractTest (split when the second band landed).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ResultNotificationFactoryTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val factory = ResultNotificationFactory(context)

    /** Share action on, quick share back to Telegram, matching the triggering user scenario. */
    private val prefs = AppNotificationPreferences(
        autoCopy = false, showShareAction = true,
        notificationSound = "default", quickShareBack = true
    )

    /** Whole pages of "parola" words: n words occupy 7n - 1 chars (see plan conventions). */
    private fun longText(pages: Int): String {
        val perPage = (TranscriptPager.PAGE_CHARS + 1) / 7
        return List(pages * perPage) { "parola" }.joinToString(" ")
    }

    private fun spec(
        text: String,
        signatureText: String = "",
        signaturePosition: String = "append",
        page: Int = 0,
        repost: Boolean = false,
        sourcePackage: String = "org.telegram.messenger"
    ) = ResultNotificationSpec(
        transcriptionText = text,
        signatureText = signatureText,
        signaturePosition = signaturePosition,
        taskId = "task-1",
        sourcePackage = sourcePackage,
        confidence = 0.9f,
        detectedLanguage = null,
        notificationId = 5_000,
        pageIndex = page,
        firstPostedAt = 1_000L,
        repost = repost
    )

    private fun langSpec(text: String, page: Int = 0) = ResultNotificationSpec(
        transcriptionText = text,
        taskId = "task-1",
        sourcePackage = "org.telegram.messenger",
        confidence = 0.3f,
        detectedLanguage = "it",
        notificationId = 5_000,
        pageIndex = page,
        firstPostedAt = 1_000L
    )

    private fun Notification.titles(): List<String> =
        actions?.map { it.title.toString() }.orEmpty()

    private fun Notification.contentViewText(): String? =
        extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    private fun Notification.subTextCompat(): String? =
        extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()

    @Test
    fun `short single page text keeps today's layout`() {
        val text = "ciao come stai"
        val n = factory.build(spec(text), prefs, ReadingMode.NOTIFICATION)
        assertEquals(listOf("Copy", "Send to Telegram"), n.titles())
        assertEquals(text, n.contentViewText())
        assertNull(n.subTextCompat())
    }

    /**
     * TASK-1200: the content-intent routing. SHEET points the tap at the
     * translucent TranscriptSheetActivity carrying the task id (its whole
     * content address); the builder's default (the OFF arm) and the
     * task-id-less sheet fallback keep the pre-1200 MainActivity launch
     * byte-identical.
     */
    @Test
    fun `sheet reading mode routes the tap to the transcript sheet with the task id`() {
        val n = factory.build(spec("ciao"), prefs, ReadingMode.SHEET)
        val intent = Shadows.shadowOf(n.contentIntent).savedIntent
        assertEquals(
            android.content.ComponentName(context, TranscriptSheetActivity::class.java),
            intent.component)
        assertEquals("task-1", intent.getStringExtra(TranscriptSheetActivity.EXTRA_TASK_ID))
    }

    @Test
    fun `default reading mode keeps the main app launch with the highlight id`() {
        val n = factory.build(spec("ciao"), prefs, ReadingMode.NOTIFICATION)
        val intent = Shadows.shadowOf(n.contentIntent).savedIntent
        assertEquals(
            android.content.ComponentName(context, MainActivity::class.java),
            intent.component)
        assertEquals("task-1", intent.getStringExtra(MainActivity.EXTRA_HIGHLIGHT_TASK_ID))
    }

    @Test
    fun `sheet reading mode without a task id keeps the main app launch`() {
        val n = factory.build(spec("ciao").copy(taskId = null), prefs, ReadingMode.SHEET)
        val intent = Shadows.shadowOf(n.contentIntent).savedIntent
        assertEquals(
            android.content.ComponentName(context, MainActivity::class.java),
            intent.component)
    }

    /**
     * TASK-433: the wiring (source package -> setPackage + action title) works
     * for fork sources. Two representatives suffice here: the full per-fork
     * census (names + targets + flavor suffixes + uncensused fallbacks) is
     * pinned at the table level in AppInfoUtilsKnownNamesTest.
     */
    @Test
    fun `telegram forks share back to the official telegram target`() {
        val forks = listOf(
            "com.radolyn.ayugram" to "AyuGram",
            "org.telegram.messenger.web" to "Telegram"
        )
        forks.forEach { (source, label) ->
            val n = factory.build(spec("ciao", sourcePackage = source), prefs, ReadingMode.NOTIFICATION)
            val action = n.actions!!.first { it.title.toString() == "Send to $label" }
            assertEquals(
                "share-back target for $source",
                "org.telegram.messenger",
                Shadows.shadowOf(action.actionIntent).savedIntent.`package`
            )
        }
    }

    /** TASK-433: the family table must reproduce the old when block exactly. */
    @Test
    fun `share back target keeps the pre-TASK-433 family mappings`() {
        // WhatsApp family flavors normalize to the canonical client.
        val w4b = factory.build(spec("ciao", sourcePackage = "com.whatsapp.w4b"), prefs, ReadingMode.NOTIFICATION)
        val w4bAction = w4b.actions!!.first { it.title.toString() == "Send to WhatsApp Business" }
        assertEquals("com.whatsapp", Shadows.shadowOf(w4bAction.actionIntent).savedIntent.`package`)

        // Apps outside every family share back to exactly themselves.
        listOf("org.thoughtcrime.securesms", "com.example.unknown").forEach { source ->
            val n = factory.build(spec("ciao", sourcePackage = source), prefs, ReadingMode.NOTIFICATION)
            val action = n.actions!!.first { it.title.toString().startsWith("Send to ") }
            assertEquals(source, Shadows.shadowOf(action.actionIntent).savedIntent.`package`)
        }
    }

    @Test
    fun `medium text fits one page without truncation or counter`() {
        val text = List(45) { "parola" }.joinToString(" ") // 314 chars (7n - 1)
        val n = factory.build(spec(text), prefs, ReadingMode.NOTIFICATION)
        assertEquals(text, n.contentViewText())
        assertNull(n.subTextCompat())
        assertEquals(listOf("Copy", "Send to Telegram"), n.titles())
    }

    @Test
    fun `first page shows Copy Share Next in that order`() {
        val n = factory.build(spec(longText(3)), prefs, ReadingMode.NOTIFICATION)
        assertEquals(listOf("Copy", "Send to Telegram", "Next"), n.titles())
    }

    @Test
    fun `middle page drops Share and shows Prev before Next`() {
        val n = factory.build(spec(longText(3), page = 1), prefs, ReadingMode.NOTIFICATION)
        assertEquals(listOf("Copy", "Previous", "Next"), n.titles())
    }

    @Test
    fun `last page has Prev and no Next`() {
        val n = factory.build(spec(longText(3), page = 2), prefs, ReadingMode.NOTIFICATION)
        assertEquals(listOf("Copy", "Send to Telegram", "Previous"), n.titles())
    }

    @Test
    fun `copiedToClipboard rides the subText line (TASK-385)`() {
        val n = factory.build(spec("ciao come stai").copy(copiedToClipboard = true), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Copied to clipboard", n.subTextCompat())
    }

    @Test
    fun `an auto-save failure rides the subText, after the repetition warning (TASK-722)`() {
        val n = factory.build(
            spec("ciao come stai").copy(saveFailureReason = "create_refused"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Auto-save failed (create_refused)", n.subTextCompat())
        // TASK-583 order contract: when both facts are present the repetition
        // warning leads, the save failure follows.
        val both = factory.build(
            spec(longText(3), page = 1).copy(
                repetitionSuspected = true, saveFailureReason = "not_writable"), prefs, ReadingMode.NOTIFICATION)
        val sub = requireNotNull(both.subTextCompat())
        assertTrue(sub.indexOf("Repetition") < sub.indexOf("Auto-save failed"))
    }

    /**
     * TASK-1339 AC#3c: the variant-switch provenance rides the result
     * notification's subText, the same localized line the History card
     * renders, so the two surfaces cannot name different outcomes.
     */
    @Test
    fun `switchedToSibling rides the subText with the History line (TASK-1339)`() {
        val siblingLine = context.getString(com.antivocale.app.R.string.history_variant_switched)
        val n = factory.build(spec("ciao come stai").copy(switchedToSibling = true), prefs, ReadingMode.NOTIFICATION)
        assertEquals(siblingLine, n.subTextCompat())
        // The flag off keeps the line out entirely (the default spec).
        val off = factory.build(spec("ciao come stai"), prefs, ReadingMode.NOTIFICATION)
        assertNull(off.subTextCompat())
    }

    @Test
    fun `a successful auto-save names the destination folder (GH #128)`() {
        val n = factory.build(
            spec("ciao come stai").copy(savedFolderName = "rec", savedFileName = "a.txt"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Saved a.txt to rec", n.subTextCompat())
        // TASK-798 review: a pre-update repost carries the folder but no
        // file name; the nameless variant must render (not "").
        val nameless = factory.build(
            spec("ciao come stai").copy(savedFolderName = "rec"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Saved to rec", nameless.subTextCompat())
        // the destination is a SUCCESS fact: a failure, when present, wins the
        // line instead (the two never ride together from one save).
        val failed = factory.build(
            spec("ciao come stai").copy(
                saveFailureReason = "create_refused", savedFolderName = "rec"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Auto-save failed (create_refused)", failed.subTextCompat())
    }

    @Test
    fun `the nav intent carries every status fact across a page repost (TASK-758)`() {
        val n = factory.build(
            spec(longText(3), page = 1).copy(
                repetitionSuspected = true,
                copiedToClipboard = true,
                streamedWithoutVad = true,
                refinedFrom = "whisper",
                notRefined = true,
                detectedLanguage = "it",
                switchedToSibling = true,
            ), prefs, ReadingMode.NOTIFICATION)
        val next = n.actions!!.first { it.title == "Next" }.actionIntent
        val saved = Shadows.shadowOf(next).savedIntent
        // TASK-764: assert through the ONE round-trip owner (read side),
        // which exercises both directions instead of raw keys.
        val roundTripped = ResultNotificationSpecNav.readFrom(saved)!!
        assertEquals(true, roundTripped.repetitionSuspected)
        assertEquals(true, roundTripped.copiedToClipboard)
        assertEquals(true, roundTripped.streamedWithoutVad)
        assertEquals(true, roundTripped.notRefined)
        assertEquals("whisper", roundTripped.refinedFrom)
        assertEquals("it", roundTripped.detectedLanguage)
        // TASK-1339 AC#3c: a page repost keeps the provenance line (a
        // dropped flag would let the user page past the very fact).
        assertEquals(true, roundTripped.switchedToSibling)
    }

    @Test
    fun `paged subtext shows page counter`() {
        val n = factory.build(spec(longText(3), page = 1), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Page 2 of 3", n.subTextCompat())
    }

    @Test
    fun `copy action carries the full text even mid paging`() {
        val text = longText(3)
        val n = factory.build(spec(text, page = 1), prefs, ReadingMode.NOTIFICATION)
        val intent = Shadows.shadowOf(n.actions!!.first { it.title == "Copy" }.actionIntent).savedIntent
        assertEquals(NotificationActionReceiver.ACTION_COPY_TRANSCRIPTION, intent.action)
        assertEquals(text, intent.getStringExtra(NotificationActionReceiver.EXTRA_TRANSCRIPTION_TEXT))
    }

    @Test
    fun `nav intent carries full text page and notification id`() {
        val text = longText(2)
        val n = factory.build(spec(text), prefs, ReadingMode.NOTIFICATION)
        val intent = Shadows.shadowOf(n.actions!!.first { it.title == "Next" }.actionIntent).savedIntent
        assertEquals(NotificationActionReceiver.ACTION_PAGE_NEXT, intent.action)
        // TASK-764: read through the one round-trip owner.
        val back = ResultNotificationSpecNav.readFrom(intent)!!
        assertEquals(text, back.transcriptionText)
        assertEquals(0, back.pageIndex)
        assertEquals(5_000, back.notificationId)
        assertEquals(1_000L, back.firstPostedAt)
    }

    @Test
    fun `prev intent carries full text and page index`() {
        val text = longText(3)
        val n = factory.build(spec(text, page = 1), prefs, ReadingMode.NOTIFICATION)
        val intent = Shadows.shadowOf(n.actions!!.first { it.title == "Previous" }.actionIntent).savedIntent
        assertEquals(NotificationActionReceiver.ACTION_PAGE_PREV, intent.action)
        val back = ResultNotificationSpecNav.readFrom(intent)!!
        assertEquals(text, back.transcriptionText)
        assertEquals(1, back.pageIndex)
        assertEquals(5_000, back.notificationId)
        assertEquals(1_000L, back.firstPostedAt)
    }

    @Test
    fun `oversized text falls back to truncated preview and char counter`() {
        val text = List(9_000) { "parola" }.joinToString(" ")
        val n = factory.build(spec(text), prefs, ReadingMode.NOTIFICATION)
        assertTrue(n.contentViewText()!!.endsWith("…"))
        assertTrue(n.subTextCompat()!!.startsWith("100 of"))
        assertEquals(listOf("Copy", "Send to Telegram"), n.titles())
    }

    @Test
    fun `repost never re-alerts and keeps firstPostedAt`() {
        val n = factory.build(spec(longText(2), page = 1, repost = true), prefs, ReadingMode.NOTIFICATION)
        assertTrue(n.flags.toInt() and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(1_000L, n.`when`)
    }

    @Test
    fun `paged subtext shows language and low confidence`() {
        // Native ICU display name for "it" (util/LanguageNames), independent of
        // the app locale. detected_language format: "Detected: %1$s"
        // confidence_low: "Low confidence"
        val n = factory.build(langSpec(longText(3), page = 1), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Page 2 of 3 · Detected: Italiano · Low confidence", n.subTextCompat())
    }
    /** TASK-647: the copy and share actions carry the signed text; the notification BODY stays raw. */
    @Test
    fun `signature signs the copy action while the body stays raw`() {
        val n = factory.build(
            spec("ciao", signatureText = "-- AI --", signaturePosition = "append"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("ciao", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val copyAction = n.actions.first { it.actionIntent != null }
        val saved = org.robolectric.Shadows.shadowOf(copyAction.actionIntent).savedIntent
        assertEquals(
            "ciao\n-- AI --",
            saved.getStringExtra(com.antivocale.app.receiver.NotificationActionReceiver.EXTRA_TRANSCRIPTION_TEXT))
    }

    @Test
    fun `blank signature leaves the copy action raw`() {
        val n = factory.build(spec("ciao"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("ciao", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val copyAction = n.actions.first { it.actionIntent != null }
        val saved = org.robolectric.Shadows.shadowOf(copyAction.actionIntent).savedIntent
        assertEquals(
            "ciao",
            saved.getStringExtra(com.antivocale.app.receiver.NotificationActionReceiver.EXTRA_TRANSCRIPTION_TEXT))
    }

    /**
     * TASK-684 (GH #109): the suspension outcome notification. Retry and the
     * battery deep link, inside the three-button shade cap; the re-run
     * broadcast carries the full re-enqueue payload.
     */
    @Test
    fun `suspension notification carries retry and battery actions with the rerun payload`() {
        val n = factory.suspensionNotification(
            text = "The system suspended the app for 5m 0s while it was transcribing, so it did not finish.",
            rerunTaskId = "task-9",
            filePath = "/shared_audio/long.wav",
            prompt = "",
            sourcePackage = "org.telegram.messenger")

        assertEquals(listOf("Retry", "Open setting"), n.titles())
        val rerun = Shadows.shadowOf(n.actions!!.first { it.title == "Retry" }.actionIntent).savedIntent
        assertEquals(NotificationActionReceiver.ACTION_RERUN_SUSPENDED, rerun.action)
        assertEquals("/shared_audio/long.wav", rerun.getStringExtra(TaskerRequestReceiver.EXTRA_FILE_PATH))
        assertEquals("task-9", rerun.getStringExtra(NotificationActionReceiver.EXTRA_TASK_ID))
        // The battery action is the same system dialog the Settings card opens.
        val battery = Shadows.shadowOf(n.actions!!.first { it.title == "Open setting" }.actionIntent).savedIntent
        assertEquals(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, battery.action)
    }

    /**
     * TASK-684: the generic interrupted-runs summary. Quiet by design: its
     * own IMPORTANCE_DEFAULT channel (the suspended class is HIGH on the
     * result channel), no actions, the count in BOTH arms' bodies.
     */
    @Test
    fun `interrupted runs summary is a quiet count notification without actions`() {
        val n = factory.interruptedRunsNotification(count = 2, oom = false)
        assertEquals("Interrupted transcriptions",
            n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("2"))
        assertNull("no actions: nothing is proven re-runnable", n.actions)
        // The compat builder copies setPriority into the (deprecated but
        // populated) platform field; on O+ the channel carries importance.
        assertEquals(NotificationCompat.PRIORITY_DEFAULT, n.priority)
        assertEquals(com.antivocale.app.util.AppNotificationChannel.INTERRUPTED_RUNS.id, n.channelId)

        // The OOM arm keeps the count and the History pointer, swapping in
        // the memory advice.
        val oom = factory.interruptedRunsNotification(count = 2, oom = true)
        val oomText = oom.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(oomText.contains("2"))
        assertTrue(oomText.contains("out of memory"))
    }

    /**
     * TASK-889: the cold-start burst's ONE digest. Quiet like the
     * interrupted-runs summary (same channel and priority), count in the
     * body, no actions, and the wording promises History, not per-note
     * notifications.
     */
    @Test
    fun `catch-up digest is a quiet count notification without actions`() {
        val n = factory.catchUpDigestNotification(count = 3)
        assertEquals("Voice notes from while you were away",
            n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertTrue(n.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("3"))
        assertNull("no actions: nothing is proven re-runnable", n.actions)
        assertEquals(NotificationCompat.PRIORITY_DEFAULT, n.priority)
        assertEquals(com.antivocale.app.util.AppNotificationChannel.INTERRUPTED_RUNS.id, n.channelId)
    }

    @Test
    fun `an automatic voice note names its app and sender in the subText`() {
        // The sender is the title (an OEM header truncates long subTexts),
        // the app the subText.
        val labeled = factory.build(
            spec("ciao", sourcePackage = "com.whatsapp.w4b").copy(fromVoiceNote = true, senderName = "Anna"), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Anna", labeled.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("WhatsApp Business", labeled.subTextCompat())
        // Unlabeled (no confident sender match): the generic title and the
        // app alone, never a guess.
        val unlabeled = factory.build(
            spec("ciao", sourcePackage = "com.whatsapp").copy(fromVoiceNote = true), prefs, ReadingMode.NOTIFICATION)
        assertEquals("Transcription complete", unlabeled.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertEquals("WhatsApp", unlabeled.subTextCompat())
        // A partial run keeps its warning title; the sender moves next to the app.
        val partial = factory.build(
            spec("ciao", sourcePackage = "com.whatsapp.w4b")
                .copy(fromVoiceNote = true, senderName = "Anna", isPartial = true, failedChunkCount = 1), prefs, ReadingMode.NOTIFICATION)
        assertNotEquals("Anna", partial.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        assertTrue(partial.subTextCompat()!!.startsWith("WhatsApp Business · Anna"))
        // Shares keep their layout: the app is on the Send-to action.
        assertNull(factory.build(spec("ciao", sourcePackage = "com.whatsapp.w4b"), prefs, ReadingMode.NOTIFICATION).subTextCompat())
    }

    // ---- TASK-1201: the bubble arm ----

    private fun Notification.messagesCompat():
        List<androidx.core.app.NotificationCompat.MessagingStyle.Message> =
        androidx.core.app.NotificationCompat.MessagingStyle
            .extractMessagingStyleFromNotification(this)?.messages ?: emptyList()

    @Test
    fun `bubble reading mode posts a conversation notification with metadata and the preview`() {
        val n = factory.build(spec("ciao come stai"), prefs, ReadingMode.BUBBLE)
        assertEquals(NotificationCompat.CATEGORY_MESSAGE, n.category)
        assertEquals(
            BubbleConversations.shortcutIdFor(null, "org.telegram.messenger", "task-1"),
            n.shortcutId)
        assertNotNull(n.bubbleMetadata)
        val messages = n.messagesCompat()
        assertEquals(1, messages.size)
        assertEquals("ciao come stai", messages.single().text?.toString())
        // The proven mechanism's ordering: the conversation shortcut exists
        // before the notification that references it (publish inside build).
        val ids = context.getSystemService(android.content.pm.ShortcutManager::class.java)
            .dynamicShortcuts.map { it.id }
        assertTrue(n.shortcutId in ids)
    }

    @Test
    fun `bubble arm carries the sender as the message person`() {
        val n = factory.build(
            spec("ciao", sourcePackage = "com.whatsapp").copy(senderName = "Marco"),
            prefs, ReadingMode.BUBBLE)
        assertEquals("Marco", n.messagesCompat().single().person?.name)
    }

    @Test
    fun `bubble arm routes the shade tap to the sheet like SHEET`() {
        val n = factory.build(spec("ciao"), prefs, ReadingMode.BUBBLE)
        val intent = Shadows.shadowOf(n.contentIntent).savedIntent
        assertEquals(
            android.content.ComponentName(context, TranscriptSheetActivity::class.java),
            intent.component)
        assertEquals("task-1", intent.getStringExtra(TranscriptSheetActivity.EXTRA_TASK_ID))
    }

    @Test
    fun `bubble reading mode without a task id keeps the plain layout`() {
        val n = factory.build(spec("ciao").copy(taskId = null), prefs, ReadingMode.BUBBLE)
        assertNull(n.bubbleMetadata)
        assertNull(n.shortcutId)
        assertEquals("ciao", n.contentViewText())
        val intent = Shadows.shadowOf(n.contentIntent).savedIntent
        assertEquals(
            android.content.ComponentName(context, MainActivity::class.java),
            intent.component)
    }

    @Test
    fun `paged bubble renders the current page as the message`() {
        val text = longText(3)
        val page2 = TranscriptPager.pagesFor(text)[1]
        val n = factory.build(spec(text, page = 1), prefs, ReadingMode.BUBBLE)
        assertEquals(page2, n.messagesCompat().single().text?.toString())
    }

    // ---- TASK-1203: the progressive interim ----

    private val interimCancel: android.app.PendingIntent =
        android.app.PendingIntent.getBroadcast(
            context, 0, android.content.Intent("test-cancel"),
            android.app.PendingIntent.FLAG_IMMUTABLE)

    private fun interim(
        mode: ReadingMode,
        partial: String,
    ): Notification = factory.progressiveReadingNotification(
        readingMode = mode,
        partialText = partial,
        taskId = "task-1",
        senderName = null,
        sourcePackage = "org.telegram.messenger",
        completedChunks = 2,
        totalChunks = 5,
        firstPostedAt = 1_000L,
        cancelIntent = interimCancel,
    )

    @Test
    fun `bubble interim carries the conversation skin with the partial as the growing message`() {
        val n = interim(ReadingMode.BUBBLE, "primo pezzo secondo pezzo")
        assertEquals(NotificationCompat.CATEGORY_MESSAGE, n.category)
        assertEquals(
            BubbleConversations.shortcutIdFor(null, "org.telegram.messenger", "task-1"),
            n.shortcutId)
        assertNotNull(n.bubbleMetadata)
        assertEquals(
            "primo pezzo secondo pezzo",
            n.messagesCompat().single().text?.toString())
        // The interim conversation shortcut is published like the result's.
        val ids = context.getSystemService(android.content.pm.ShortcutManager::class.java)
            .dynamicShortcuts.map { it.id }
        assertTrue(n.shortcutId in ids)
    }

    @Test
    fun `sheet interim carries the partial as big text without any bubble skin`() {
        val n = interim(ReadingMode.SHEET, "primo pezzo secondo pezzo")
        assertNull(n.bubbleMetadata)
        assertNull(n.shortcutId)
        assertEquals(
            "primo pezzo secondo pezzo",
            n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString())
        assertEquals(
            "primo pezzo secondo pezzo",
            n.contentViewText())
    }

    @Test
    fun `every interim post is silent and alert-once so progress never rings`() {
        listOf(ReadingMode.SHEET, ReadingMode.BUBBLE).forEach { mode ->
            assertTrue(
                "mode $mode must set only-alert-once (setSilent sets it too)",
                interim(mode, "test").flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        }
    }

    @Test
    fun `interim shade tap during transcription routes to the reading mode`() {
        // TASK-1203 maintainer feedback: the interim tap must open the SAME
        // surface the result tap opens (the sheet for both SHEET and BUBBLE,
        // since the bubble's shade tap also routes to the sheet).
        // Note: the sheet shows the row's current snapshot, not the
        // notification's tail preview, and does not live-refresh (a
        // follow-up could add a Flow-based loader for PROCESSING rows).
        listOf(ReadingMode.SHEET, ReadingMode.BUBBLE).forEach { mode ->
            val intent = Shadows.shadowOf(interim(mode, "test").contentIntent).savedIntent
            assertEquals(
                android.content.ComponentName(context, TranscriptSheetActivity::class.java),
                intent.component)
            assertEquals("task-1", intent.getStringExtra(TranscriptSheetActivity.EXTRA_TASK_ID))
        }
    }

    @Test
    fun `interim chunk progress rides the subtext`() {
        assertEquals(
            "Live · chunk 2 of 5",
            interim(ReadingMode.SHEET, "test").subTextCompat())
    }

    /**
     * The cap derivation is pure ([ResultNotificationFactory.tailPreview])
     * because Robolectric's notification shadow itself truncates stored big
     * text at 1024 chars (probed: a plain 7000-char BigTextStyle comes back
     * as 1024), which would pin the shadow's limit instead of ours.
     */
    @Test
    fun `interim preview window shows the tail capped, whole text when it fits`() {
        // Fits: the whole text, no ellipsis.
        assertEquals("breve testo", ResultNotificationFactory.tailPreview("breve testo"))
        // Outgrows the window: the NEWEST words stay, one leading ellipsis.
        val long = List(100) { "parola" }.joinToString(" ") // 699 chars
        val window = ResultNotificationFactory.tailPreview(long, limit = 100)
        assertEquals(101, window.length)
        assertTrue(window.startsWith("…"))
        assertEquals(long.takeLast(100), window.drop(1))
        // The production cap is the binder-safe constant, not the shadow's.
        assertEquals(4_000, ResultNotificationFactory.INTERIM_PREVIEW_CHAR_LIMIT)
    }

    @Test
    fun `interim carries the per-task Cancel action the service built`() {
        val n = interim(ReadingMode.SHEET, "test")
        assertEquals(listOf("Cancel"), n.titles())
        assertSame(interimCancel, n.actions!!.single().actionIntent)
    }
}


