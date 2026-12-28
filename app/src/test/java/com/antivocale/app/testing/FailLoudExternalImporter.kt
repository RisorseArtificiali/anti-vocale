package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ModelFamily
import java.io.File

/**
 * TASK-1174 AC#4: the ONE fail-loud importer stub for suites that construct
 * [TestSpiOps] but never drive the model-import lane. It replaced the
 * per-suite private copies (TASK-1174, and the remaining ones in TASK-1312,
 * including the relaxed mockk no-ops of TestSpiControlOpsTest and
 * TestSpiTextLinksTest, swapped with the battery proving no test reaches the
 * lane). Sweep for stragglers with grep 'ExternalModelImportOperations {'
 * under app/src/test: suites whose importer records or answers in the lane
 * are behavioral fakes and stay private.
 * Fail-loud on purpose, never a relaxed mock: a test that accidentally
 * reaches the importer must fail with the throw naming the lane, not pass
 * as a silent no-op. Caveat: TestSpiOps.handle wraps any throw in its
 * {op, error} JSON envelope, so a test only fails if it asserts on the
 * envelope (typically the absence of the error key).
 */
object FailLoudExternalImporter : ExternalModelImportOperations {
    override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException("fail-loud import stub reached by a test that must not drive the lane: importFromDirectory")

    override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException("fail-loud import stub reached by a test that must not drive the lane: importFromTreeUri")

    override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException("fail-loud import stub reached by a test that must not drive the lane: importFromUrl")
}
