package com.antivocale.app.work

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TASK-803: the Scan-now one-shot must stay a plain request. Expedited
 * routing is the API 26-30 failure: WorkManager's foreground fallback calls
 * getForegroundInfo() there, the CoroutineWorker default throws, and the
 * tapped scan resolves FAILED without a trace. Dispatch-path decisions land
 * pinned (PR #28 precedent).
 */
@RunWith(RobolectricTestRunner::class)
class ScheduledFolderWorkerScanNowTest {

    @Test
    fun `the scan-now request is not expedited`() {
        val request = ScheduledFolderScheduler.scanNowRequest("content://tree/primary%3ADownload")
        assertFalse(request.workSpec.expedited)
    }

    @Test
    fun `the scan-now request carries the folder and the manual flag`() {
        val uri = "content://tree/primary%3ADownload"
        val request = ScheduledFolderScheduler.scanNowRequest(uri)
        assertEquals(uri, request.workSpec.input.getString(ScheduledFolderWorker.KEY_TREE_URI))
        assertEquals(true, request.workSpec.input.getBoolean(ScheduledFolderWorker.KEY_SCAN_NOW, false))
        assertTrue(request.workSpec.isPeriodic.not())
    }

    /**
     * The visible trace for terminally refused background files (the
     * TASK-1130 split's sibling fix): where a copied-and-enqueued file
     * got a visible ERROR row, a pre-copy refusal left none. One quiet
     * self-replacing summary per refusing scan on the batch-summary
     * channel; the builder is separated from the permission-gated post
     * so this pin needs no notification-permission setup.
     */
    @Test
    fun `the refused-files summary names the folder watch, the count and the fix`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val notification = ScheduledFolderWorker.refusedSummaryNotification(context, 3)

        assertEquals(
            context.getString(com.antivocale.app.R.string.folder_watch_title),
            notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
        assertEquals(
            context.resources.getQuantityString(
                com.antivocale.app.R.plurals.folder_watch_refused_files, 3, 3),
            notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
        assertEquals(
            com.antivocale.app.util.AppNotificationChannel.INTERRUPTED_RUNS.id,
            notification.channelId)
    }

    @Test
    fun `the refused-files summary id sits in the reserved fixed range`() {
        // 2506: documented free headroom under the allocator base (see
        // ResultNotificationFactory's table), one self-replacing slot.
        assertTrue(
            ScheduledFolderWorker.REFUSED_SUMMARY_NOTIFICATION_ID <
                com.antivocale.app.service.ResultNotificationFactory.RESULT_NOTIFICATION_ID_BASE)
    }
}
