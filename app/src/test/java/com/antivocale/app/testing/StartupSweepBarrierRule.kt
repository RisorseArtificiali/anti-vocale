package com.antivocale.app.testing

import com.antivocale.app.service.StartupSweepGate
import kotlinx.coroutines.runBlocking
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * TASK-1419: the startup-sweep ordering contract for tests, as one rule.
 *
 * Every plain Robolectric test instantiates the real BridgeApplication,
 * whose onCreate launches [com.antivocale.app.service.SuspendedRunRecovery
 * .closeInterruptedRuns] asynchronously on the application scope; that
 * sweep's last acts consume the evidence stores (the decode-identity
 * marker's clear, the simulated-crash marker, the below-API-30 streak).
 * Production orders this with [StartupSweepGate] (every transcription
 * entry awaits it before touching a backend); a test body that DIRECTLY
 * arms or reads a sweep-consumed store must take the same ordering, or
 * the app-under-test's own sweep races it exactly like the full-battery
 * reds this rule was extracted from (the decode-marker tests of
 * RunHeartbeatTest and SuspendedRunRecoveryTest, observed twice each).
 *
 * Tests that write the marker only through the backend's own native
 * brackets (TinyAsrBackendTest's shape) do not need the rule: the
 * brackets serialize on the decode mutex and their clear is
 * evidence-matched, and Robolectric prefs are per-test-method anyway.
 *
 * The rule runs before every @Before of the class (rules wrap the
 * statement the befores ride inside).
 */
class StartupSweepBarrierRule : TestRule {
    override fun apply(base: Statement, description: Description): Statement =
        object : Statement() {
            override fun evaluate() {
                runBlocking { StartupSweepGate.await() }
                base.evaluate()
            }
        }
}
