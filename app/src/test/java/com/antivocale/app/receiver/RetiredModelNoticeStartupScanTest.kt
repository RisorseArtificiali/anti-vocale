package com.antivocale.app.receiver

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.antivocale.app.data.FakePreferencesManager
import com.antivocale.app.data.catalog.RetiredModelDirs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * TASK-1276: the startup lane's notice evaluation
 * ([RetiredModelNotice.evaluateStartupScan], extracted from the
 * BridgeApplication lane so the family's lifecycle has a JVM pin). A
 * standing id-2508 offer must retire when the startup scan finds no
 * retired artifact: the disk can lose the artifacts outside any choice
 * arm (a storage cleaner, a file manager), and the fixed
 * non-auto-cancel id would otherwise keep offering a Free whose
 * confirm finds nothing and finishes silently. Robolectric because the
 * pinned observable is the real NotificationManager state.
 */
@RunWith(RobolectricTestRunner::class)
class RetiredModelNoticeStartupScanTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val preferences = FakePreferencesManager()

    /** The scan's dir, existing and empty unless a test plants in it. */
    private fun modelsDir(): File =
        File(context.filesDir, RetiredModelDirs.MODELS_SUBDIR).apply { mkdirs() }

    /** Plants one retired artifact dir with a small payload; the
     *  fixture write carries its dispatcher per the repo's io-discipline
     *  even under the test runner. */
    private suspend fun plantArtifact(models: File): Unit =
        withContext(Dispatchers.IO) {
            File(models, "gemma-3n-e2b").apply { mkdirs() }
                .resolve("gemma-3n-E2B-it-int4.litertlm").writeBytes(ByteArray(64))
        }

    private fun noticeStanding(): Boolean =
        context.getSystemService(NotificationManager::class.java)
            .activeNotifications
            .any { it.id == RetiredModelNotice.NOTIFICATION_ID }

    @Test
    fun `an empty startup scan retires the standing notice`() = runTest {
        // The standing offer, planted the only way production ever
        // plants it: the post itself, over an artifact whose files are
        // already gone (the subject left the disk without any choice
        // arm running; the decision key never moved).
        RetiredModelNotice.postNotice(context, listOf(
            RetiredModelDirs.RetiredArtifact(
                "gemma-3n-e2b", "Gemma 3n E2B", isDirectory = true, sizeBytes = 1L)))
        assertTrue(noticeStanding())
        modelsDir()

        RetiredModelNotice.evaluateStartupScan(context, preferences)

        assertFalse(noticeStanding())
    }

    @Test
    fun `a present artifact with no decision posts the notice`() = runTest {
        plantArtifact(modelsDir())

        RetiredModelNotice.evaluateStartupScan(context, preferences)

        assertTrue(noticeStanding())
    }

    @Test
    fun `a recorded decision retires a standing notice on a present artifact`() = runTest {
        plantArtifact(modelsDir())
        // The stranded-cancel state the choice arms can leave behind:
        // keep/free record the decision and then cancel best-effort, so
        // a notice whose one-time anchor is already consumed can still
        // be standing (here planted the only way production plants it).
        // The artifacts are still on disk; the offer is dead anyway.
        RetiredModelNotice.postNotice(context, listOf(
            RetiredModelDirs.RetiredArtifact(
                "gemma-3n-e2b", "Gemma 3n E2B", isDirectory = true, sizeBytes = 64L)))
        preferences._retiredModelChoice.value = RetiredModelCleanup.CHOICE_KEEP

        RetiredModelNotice.evaluateStartupScan(context, preferences)

        assertFalse(noticeStanding())
    }
}
