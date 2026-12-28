package com.antivocale.app.byteman

import org.junit.runners.model.FrameworkMethod
import org.robolectric.RobolectricTestRunner
import org.robolectric.internal.bytecode.InstrumentationConfiguration

/**
 * TASK-1287: Robolectric runner that keeps the whole org.jboss.byteman
 * package tree in the parent loader, where the -Pbyteman agent installed
 * its rules.
 *
 * Why this runner exists: Robolectric's sandbox acquires every class its
 * configuration does not explicitly exclude (InstrumentationConfiguration
 * shouldAcquire defaults to acquire) and org.jboss.byteman is not among the
 * built-in never-acquire prefixes. The sandbox's byte source still reaches
 * the -javaagent jar through the parent-first resource lookup, so a
 * sandboxed copy of org.jboss.byteman.rule.Rule gets defined with its own
 * static ruleKeyMap, which stays empty because the agent filled the parent
 * copy at JVM startup. Every trigger the agent injects into sandboxed
 * classes then looks its key up in that empty copy and returns without
 * firing (the agent logs "Rule.execute for decommissioned key"). Excluding
 * the package delegates those lookups back to the agent's copy, so rules
 * fire inside the sandbox.
 *
 * The doNotAcquireClass line is not redundant with the package exclusion:
 * InstrumentationConfiguration.equals ignores packagesToNotAcquire, so a
 * config that differs only by the package exclusion is EQUAL to the stock
 * one and reuses whichever sandbox another test class already built, whose
 * acquisition set wins for the whole JVM. The class entry is visible to
 * equals, which forces this runner's own sandbox instead of the shared one,
 * making the exclusion effective regardless of which Robolectric class runs
 * first.
 *
 * Only byteman-gated tests use this runner. Without -Pbyteman,
 * createClassLoaderConfig short-circuits to the stock configuration:
 * merely BUILDING the divergent sandbox when the agent is absent poisons
 * the fork's later stock-sandbox Robolectric classes (the TASK-1226
 * follow-up finding; the full chain lives in the comment inside
 * createClassLoaderConfig). Every other Robolectric class keeps the stock
 * runner.
 */
class BytemanSandboxRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {

    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration {
        // TASK-1226 slice-3 follow-up (constant-geometry substitution,
        // twice-proven on the full suite): the divergent sandbox below is
        // NOT inert without the agent, contradicting the KDoc's old claim.
        // Merely BUILDING this runner's sandbox - even for a class whose
        // every test is assume-skipped, with empty bodies and no app-class
        // imports - leaves the fork's later stock-sandbox Robolectric
        // classes (InferenceServicePromotionGate/TeardownRace/
        // ProgressiveReadingInterim) with dispatches that never complete:
        // 12 deterministic failures, green the moment the slot carries the
        // plain RobolectricTestRunner instead. Without the agent there are
        // no byteman classes to exclude, so the exclusion resolves nothing
        // the stock config does not already give: short-circuit to the
        // stock config and never build the second sandbox in a normal run.
        // With -Pbyteman the exclusion applies exactly as designed.
        if (System.getProperty("byteman.agent") != "true") {
            return super.createClassLoaderConfig(method)
        }
        return InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
            .doNotAcquireClass("org.jboss.byteman.rule.Rule")
            .doNotAcquirePackage("org.jboss.byteman")
            .build()
    }
}
