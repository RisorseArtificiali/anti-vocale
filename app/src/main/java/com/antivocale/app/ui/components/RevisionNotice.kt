package com.antivocale.app.ui.components

/**
 * TASK-1226 slice 3 (AC#4, ACCETTARE): the update notice a variant card
 * renders (FORM A, the maintainer's 27/12 mockup choice: the indicator
 * lives on the variant card, the gesture on the Models tab). Pure state,
 * produced by ModelViewModel and consumed by [ModelVariantCard]; the
 * strings it names live in values/strings.xml through the placeholder
 * discipline (no baked sizes - the size is a runtime probe figure).
 */
sealed interface RevisionNoticeUi {

    /** One drifted file: the probe-asserted sha and the remote size when reported. */
    data class Drift(val sha256: String, val remoteSize: Long?)

    /**
     * The update offer: the card shows the update-available state with the
     * update's download size when known (null = render the no-size
     * string). [sizeBytes] is the honest figure for the user's decision:
     * the sum of the DRIFTED files' remote (or pinned) sizes - exactly
     * what the update will download and write; the untouched files move
     * by rename and cost nothing (TASK-1351). A drifted file whose size
     * neither the probe nor the pin reports makes the whole figure null.
     */
    data class Available(
        val drifted: Map<String, Drift>,
        val sizeBytes: Long?,
    ) : RevisionNoticeUi

    /** The update is downloading; the old revision stays usable throughout. */
    data class InProgress(
        val drifted: Map<String, Drift>,
        val sizeBytes: Long?,
    ) : RevisionNoticeUi

    /**
     * Verification or download failed: the installed revision is untouched
     * and active. [message] carries the failure's own cause when the
     * service reported one (the honest-text rule: an insufficient-storage
     * abort must not read as a verification failure); null renders the
     * generic line alone.
     */
    data class Failed(
        val drifted: Map<String, Drift>,
        val sizeBytes: Long?,
        val message: String? = null,
    ) : RevisionNoticeUi

    companion object {
        /**
         * The ONE derivation of the notice-map key ("$entryId/$variantName"),
         * shared by the ViewModel writes and the ModelTab reads so the two
         * sides cannot drift on the composite-key shape.
         */
        fun key(entryId: String, variantName: String): String = "$entryId/$variantName"

        /**
         * The whole-variant byte figure the offer string's megabyte slot
         * consumes: rounded to the nearest MB, never zero for a nonzero
         * size (a 300KB revision still reads "~1 MB", the honest floor).
         */
        fun megabytes(sizeBytes: Long): Int =
            ((sizeBytes + 512L * 1024L) / (1024L * 1024L)).toInt().coerceAtLeast(1)
    }
}
