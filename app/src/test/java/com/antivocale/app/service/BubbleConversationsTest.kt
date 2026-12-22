package com.antivocale.app.service

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-1201: the bubble conversation derivation and the shortcut
 * lifecycle (publish refresh, prune to the live row set, foreign
 * shortcuts untouched).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class BubbleConversationsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun dynamicIds(): List<String> =
        context.getSystemService(ShortcutManager::class.java).dynamicShortcuts.map { it.id }

    private fun publishForeignShortcut() {
        // Not our prefix: the prune must never touch foreign shortcuts.
        ShortcutManagerCompat.addDynamicShortcuts(context, listOf(
            ShortcutInfoCompat.Builder(context, "launcher-share")
                .setShortLabel("share")
                .setIntent(Intent(Intent.ACTION_VIEW))
                .build()))
    }

    @Test
    fun `sender names the conversation and scopes the id to the app`() {
        val conversation = BubbleConversations.forResult(
            context, senderName = "Marco", sourcePackage = "com.whatsapp")
        assertEquals("Marco", conversation.person.name)
        assertEquals(
            BubbleConversations.shortcutIdFor("Marco", "com.whatsapp"),
            conversation.shortcutId)
        // The same name from another client is another conversation.
        assertNotEquals(
            BubbleConversations.shortcutIdFor("Marco", "com.whatsapp"),
            BubbleConversations.shortcutIdFor("Marco", "org.telegram.messenger"))
    }

    @Test
    fun `no sender falls back to the source app's known name`() {
        val conversation = BubbleConversations.forResult(
            context, senderName = null, sourcePackage = "org.telegram.messenger")
        assertEquals("Telegram", conversation.person.name)
    }

    @Test
    fun `no sender and no package falls back to the app itself`() {
        val conversation = BubbleConversations.forResult(
            context, senderName = "  ", sourcePackage = null)
        assertEquals(context.getString(R.string.app_name), conversation.person.name)
        assertEquals(BubbleConversations.shortcutIdFor(null, null), conversation.shortcutId)
    }

    @Test
    fun `shortcut ids are stable per key and distinct across keys`() {
        assertEquals(
            BubbleConversations.shortcutIdFor("Marco", "com.whatsapp"),
            BubbleConversations.shortcutIdFor("Marco", "com.whatsapp"))
        assertNotEquals(
            BubbleConversations.shortcutIdFor(null, "com.whatsapp"),
            BubbleConversations.shortcutIdFor("com.whatsapp", null))
        assertTrue(
            BubbleConversations.shortcutIdFor(null, null)
                .startsWith(BubbleConversations.SHORTCUT_PREFIX))
    }

    @Test
    fun `publish registers the conversation shortcut`() {
        val conversation = BubbleConversations.forResult(
            context, senderName = "Marco", sourcePackage = "com.whatsapp")
        BubbleConversations.publish(context, conversation)

        val published = context.getSystemService(ShortcutManager::class.java)
            .dynamicShortcuts.firstOrNull { it.id == conversation.shortcutId }
        assertNotNull(published)
        assertEquals("Marco", published!!.shortLabel?.toString())
    }

    @Test
    fun `removeForTask removes exactly the deleted row's shortcut`() {
        val marcoTaskId = "spi-row-1"
        val marco = BubbleConversations.forResult(
            context, senderName = "Marco", sourcePackage = "com.whatsapp", taskId = marcoTaskId)
        val anna = BubbleConversations.forResult(
            context, senderName = "Anna", sourcePackage = "org.telegram.messenger")
        BubbleConversations.publish(context, marco)
        BubbleConversations.publish(context, anna)
        publishForeignShortcut()

        // The single-row delete's arm: the task id is the identity, so the
        // removal targets exactly the deleted row's shortcut.
        BubbleConversations.removeForTask(context, marcoTaskId)

        val ids = dynamicIds()
        assertFalse(marco.shortcutId in ids)
        assertTrue(anna.shortcutId in ids)
        assertTrue("launcher-share" in ids)
    }

    @Test
    fun `removeAllOurs removes every reading-bubble shortcut, foreign untouched`() {
        BubbleConversations.publish(context, BubbleConversations.forResult(
            context, senderName = "Marco", sourcePackage = "com.whatsapp"))
        publishForeignShortcut()
        BubbleConversations.removeAllOurs(context)
        val ids = dynamicIds()
        assertFalse(ids.any { it.startsWith(BubbleConversations.SHORTCUT_PREFIX) })
        assertTrue("launcher-share" in ids)
    }
}
