package com.antivocale.app.testing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue

/** Polls [predicate] on real time (the import and the catalog refreshes
 *  run on real IO dispatchers); FAILS the test on timeout so a broken
 *  derivation cannot pass by silently waiting out the clock.
 *
 *  TASK-960: the budget is 30s because the CI fdroid runner reds a 5s
 *  budget under load while the logic is correct (the family green in
 *  every local isolation on the same HEAD); 30s still fails fast on a
 *  real derivation break. Same treatment as the BatchIntake walls.
 *
 *  TASK-1166: the one SHARED copy, moved here from BundleImportTestSupport
 *  so suites outside ui.viewmodel can consume it too. The private re-pastes
 *  it replaced (OrphanSweep/SavedPathPresence's 5s polls, RefinementGate's
 *  awaitGate, UseModelPersistence's inline loops) rode tighter budgets;
 *  they now sit on this 30s ceiling for the same CI-load reason above.
 *  Poll loops that deliberately remain private are tracked in the
 *  TASK-1166 notes (sibling suites' inline 5s loops; the Byteman thread
 *  spins have no TestScope at all). The predicate is suspend so polls may
 *  read suspend state (a DataStore first()) the way the inline loops they
 *  replaced did. Predicates must be pure reads: the final assertion
 *  evaluates the predicate one more time after the loop's last check. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.await(
    what: String,
    predicate: suspend () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + 30_000
    while (!predicate() && System.currentTimeMillis() < deadline) {
        Thread.sleep(20)
        runCurrent()
    }
    assertTrue("timed out waiting for: $what", predicate())
}
