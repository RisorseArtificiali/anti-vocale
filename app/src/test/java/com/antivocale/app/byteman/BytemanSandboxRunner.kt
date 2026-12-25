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
 * Only byteman-gated tests use this runner. Without -Pbyteman it is inert:
 * the byteman classes are then simply absent and the exclusion resolves
 * nothing. Every other Robolectric class keeps the stock runner.
 */
class BytemanSandboxRunner(testClass: Class<*>) : RobolectricTestRunner(testClass) {

    override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
        InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
            .doNotAcquireClass("org.jboss.byteman.rule.Rule")
            .doNotAcquirePackage("org.jboss.byteman")
            .build()
}
