package com.antivocale.app.transcription

/**
 * TASK-1220: the ONE owner of the effective auto-copy decision. Both delivery
 * lanes (InferenceService and TranscriptionNotificationListener) call this
 * object; the previous hand-synced private twins with their keep-in-sync
 * comments are gone (the TranscriptionMemoryPolicy pattern: a pure, JVM-tested
 * object owns the decision, the lanes only own the copy mechanics around it).
 *
 * Semantic (maintainer decision 2026-12-23, GLOBAL-WINS as a three-state truth
 * table, pinned by AutoCopyPolicyTest):
 *  - global [globalExplicit] == null  -> the key was never written: the user
 *    never touched the global toggle, so today's pre-TASK-1220 behavior is
 *    kept and the per-app toggle alone decides;
 *  - global == true  -> copy;
 *  - global == false -> the user explicitly turned the global toggle OFF, and
 *    an explicit global OFF blocks EVERY copy, whatever the per-app toggle
 *    says. This is the residue the OR gate left behind: previously a per-app
 *    ON for any package defeated an explicit global OFF.
 *
 * The never-touched state is distinguishable from an explicit OFF without a
 * migration: the DataStore read of [com.antivocale.app.data.PreferencesManager.autoCopyEnabledExplicit]
 * returns null exactly when the key was never written (it carries no stored
 * default), and the toggle's written default is false, so an untouched
 * install reads null, not false.
 */
object AutoCopyPolicy {

    /**
     * @param globalExplicit the global auto-copy preference's expressed state:
     *   null = never touched (key absent), true = explicitly ON, false =
     *   explicitly OFF.
     * @param perApp the source app's own auto-copy preference (false when the
     *   transcription has no source app).
     */
    fun shouldCopy(globalExplicit: Boolean?, perApp: Boolean): Boolean = when (globalExplicit) {
        null -> perApp
        true -> true
        false -> false
    }
}
