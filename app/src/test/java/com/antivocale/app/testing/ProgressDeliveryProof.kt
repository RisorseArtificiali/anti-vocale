package com.antivocale.app.testing

import com.antivocale.app.data.download.DownloadState
import com.antivocale.app.service.ExtractionService
import com.antivocale.app.ui.viewmodel.ModelViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/**
 * TASK-1371: PROOF that this [viewModel]'s ExtractionService.progressState
 * collector is subscribed and delivering, issued before every terminal
 * emission a test asserts on. progressState is a replay=0 SharedFlow: an
 * emission fired before the collector subscribes is silently dropped
 * forever, and the ViewModel's own collector rides the Main test
 * scheduler, whose launch task only runs when a scheduler run executes
 * it (provably late under suite load: the 2026-12-29 full-suite reds and
 * the TASK-1371 retry-test timeout, both with the empty-evidence
 * signature). A warm-up await before the emission is NOT proof.
 *
 * The probe is a benign mid-download progress: BOTH lanes (the plain
 * download arm and the revision-update arm) write progressPercent / 100f
 * onto the variant's slot and touch no flag any test pins, so the awaited
 * slot write proves subscription and lane routing whichever lane the
 * following terminal emission will take ([isRevisionUpdate] routes the
 * probe through that same lane).
 *
 * The probe RETRIES with a fresh percent: the flow is replay=0, so a
 * probe fired before the collector subscribed is lost forever; strictly
 * increasing percents within one ViewModel mean a stale slot from an
 * earlier probe can never satisfy a retry. A single runCurrent() first
 * pumps any collector launch still queued right after a bare ViewModel
 * construction, so attempt 1 is not deterministically lost to the 5s
 * budget. The per-attempt budget stays the reference implementation's 5s
 * (three attempts), and the shared await carries the load-hardened
 * diagnostics. Reference shape proven under full-suite load by
 * ModelViewModelDeleteDuringTransferTest, whose private copy of this
 * helper this shared version replaces.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.awaitProgressDeliveryVerified(
    viewModel: ModelViewModel,
    entryId: String,
    variantName: String,
    isRevisionUpdate: Boolean = false,
) {
    runCurrent()
    var lastError: AssertionError? = null
    for (attempt in 1..3) {
        val percent = nextDeliveryProbePercent++
        ExtractionService.emitProgressForTest(ExtractionService.ExtractionProgress(
            modelKey = entryId, variant = variantName,
            downloadState = DownloadState.Downloading(
                bytesDownloaded = 370, totalBytes = 1000,
                progressPercent = percent),
            isRevisionUpdate = isRevisionUpdate))
        try {
            await("the progress collector to prove delivery (attempt $attempt)", budgetMs = 5_000) {
                (viewModel.catalogStates.value[entryId]
                    ?.variantDownloadStates?.get(variantName)?.downloadProgress ?: 0f) >=
                    percent / 100f
            }
            return
        } catch (e: AssertionError) {
            lastError = e
        }
    }
    throw lastError!!
}

/** TASK-1371: the fresh-percent source (see [awaitProgressDeliveryVerified]).
 *  The invariant that matters is PER-ViewModel: within one ViewModel's
 *  lifetime every later probe's percent is strictly higher, so that
 *  ViewModel's slot (which starts at 0f or holds only strictly-earlier
 *  probe values) can never satisfy a later proof or retry ahead of
 *  delivery. Robolectric may give each class its own sandbox classloader,
 *  so do NOT build on fork-wide monotonicity. The percents are unbounded
 *  by design: the slot write under proof stores progressPercent / 100f
 *  with no clamp today (withActiveTransfer), and a future UI clamp of
 *  downloadProgress to 0f..1f would make probes past 100f unsatisfiable
 *  here, a dependency this comment pins on purpose. */
private var nextDeliveryProbePercent = 37f
