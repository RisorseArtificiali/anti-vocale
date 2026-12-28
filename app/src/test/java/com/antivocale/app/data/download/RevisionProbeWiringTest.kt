package com.antivocale.app.data.download

import com.antivocale.app.testing.RepoFiles
import java.io.File
import kotlin.io.invariantSeparatorsPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TASK-1226 slice 3 wiring pin (replacing the slice-2 tripwire, exactly as
 * its KDoc demanded): the probe now has exactly ONE production caller, the
 * explicit user gesture on the Models tab, and it derives the
 * acceptable-sha list through the SAME composition the load gates consume.
 *
 * The privacy contract this test keeps enforceable by source scan: nothing
 * may fire the probe at startup, in the background, from a collector, or
 * from init. The gesture ([ModelViewModel.checkCatalogRevisions]) is the
 * only function that calls [RevisionProbeClient.fetchMetadata], the only
 * production construction sites of the client are the ViewModel's
 * constructor seam and the AppModule provider feeding it, and the only UI
 * caller of the gesture is the Models tab's refresh action row. The sha
 * list flows through
 * [com.antivocale.app.transcription.ModelDirIntegrity.healedAcceptablePinSets],
 * never a hand-built ad-hoc list.
 */
class RevisionProbeWiringTest {

    private fun productionRoots(): List<File> =
        listOf("src/main/java", "src/playStore/java", "src/fdroid/java")
            .mapNotNull { root -> runCatching { RepoFiles.resolve(root) }.getOrNull() }
            .also { roots ->
                // A cwd where no root resolves would otherwise scan nothing
                // and pass vacuously (the slice-2 tripwire's rule).
                assertTrue(
                    "no production source roots resolved; the wiring pin cannot scan (cwd " +
                        File(".").absolutePath + ")",
                    roots.isNotEmpty())
            }

    private fun productionSources() = productionRoots().asSequence()
        .flatMap { it.walkTopDown() }
        .filter { it.isFile && it.extension == "kt" }
        .toList()

    @Test
    fun `the only production caller of fetchMetadata is the Models tab gesture`() {
        val offenders = productionSources()
            .filterNot { it.invariantSeparatorsPath.endsWith("data/download/RevisionProbe.kt") }
            .filter { it.readText().contains("fetchMetadata") }
            .map { it.invariantSeparatorsPath }

        assertEquals(
            "fetchMetadata must be called only by ModelViewModel.checkCatalogRevisions " +
                "(the explicit user gesture); found: $offenders",
            listOf("src/main/java/com/antivocale/app/ui/viewmodel/ModelViewModel.kt"),
            offenders)
    }

    @Test
    fun `the client is constructed only at the ViewModel seam and the AppModule provider`() {
        val sites = productionSources()
            .filterNot { it.invariantSeparatorsPath.endsWith("data/download/RevisionProbe.kt") }
            .filter { it.readText().contains("RevisionProbeClient(") }
            .map { it.invariantSeparatorsPath }
            .sorted()

        assertEquals(
            "RevisionProbeClient construction sites outside its own file: $sites",
            listOf(
                "src/main/java/com/antivocale/app/di/AppModule.kt",
                "src/main/java/com/antivocale/app/ui/viewmodel/ModelViewModel.kt"),
            sites)
    }

    @Test
    fun `the gesture derives acceptable shas through the load gates' composition`() {
        val viewModel = productionSources()
            .first { it.invariantSeparatorsPath.endsWith("ui/viewmodel/ModelViewModel.kt") }
            .readText()
        assertTrue(
            "checkCatalogRevisions must derive its acceptable-sha list through " +
                "ModelDirIntegrity.healedAcceptablePinSets (the probe can never offer what a " +
                "gate would reject or hide what a gate accepts)",
            viewModel.contains("healedAcceptablePinSets"))
    }

    @Test
    fun `the service's update arm announces success through Complete`() {
        // The runner reports its own Downloading/Error/Cancelled states;
        // success is the service arm's to announce (the ViewModel's update
        // completion arm clears the notice on it). Without this emission
        // the notice would stay InProgress forever on a green update.
        val service = productionSources()
            .first { it.invariantSeparatorsPath.endsWith("service/ExtractionService.kt") }
            .readText()
        assertTrue(
            "executeRevisionUpdate must emit DownloadState.Complete on the runner's success",
            service.contains("result.onSuccess { dir -> emit(DownloadState.Complete(dir)) }")
        )
    }

    @Test
    fun `the service's update arm removes the acceptance rows on failure or cancel`() {
        // P3 must not depend on a ViewModel collector being alive (the user
        // can leave the Models tab mid-update): the failure site itself -
        // which outlives every ViewModel - owns the removal, idempotent
        // with the ViewModel-side arm.
        val service = productionSources()
            .first { it.invariantSeparatorsPath.endsWith("service/ExtractionService.kt") }
            .readText()
        assertTrue(
            "executeRevisionUpdate must removeAcceptanceRows on the runner's failure",
            service.contains("result.onFailure {") &&
                service.contains("removeAcceptanceRows(catalogVariant.dirName, update.drifted)"))
    }

    @Test
    fun `the only UI caller of the gesture is the Models tab action row`() {
        val offenders = productionSources()
            .filter { it.readText().contains("checkCatalogRevisions") }
            .filterNot { it.invariantSeparatorsPath.endsWith("ui/viewmodel/ModelViewModel.kt") }
            .map { it.invariantSeparatorsPath }

        assertEquals(
            "checkCatalogRevisions must be reachable only from the Models tab's explicit " +
                "refresh action; found other callers: $offenders",
            listOf("src/main/java/com/antivocale/app/ui/tabs/ModelTab.kt"),
            offenders)
    }
}
