package com.antivocale.app.testing

import com.antivocale.app.data.ExternalModelImportOperations
import com.antivocale.app.data.ExternalModelRecord
import com.antivocale.app.data.ModelFamily
import java.io.File

/**
 * TASK-1174 AC#4: the ONE importer stub for suites that construct
 * [TestSpiOps] but never drive the model-import lane, replacing the
 * private copies in TestSpiBackupOpsTest and TestSpiConformanceTest.
 * Fail-loud on purpose, never a relaxed mock: a test that accidentally
 * reaches the importer must fail with the throw naming the lane, not pass
 * as a silent no-op.
 */
object FailLoudExternalImporter : ExternalModelImportOperations {
    override suspend fun importFromDirectory(src: File, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, displayName: String?, linkedCatalog: com.antivocale.app.data.LinkedCatalogRef?, licence: String?): ExternalModelRecord = throw UnsupportedOperationException()

    override suspend fun importFromTreeUri(context: android.content.Context, treeUri: android.net.Uri, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean): ExternalModelRecord = throw UnsupportedOperationException()

    override suspend fun importFromUrl(url: String, modelType: String?, family: ModelFamily, options: Map<String, String>, languages: List<String>, streaming: Boolean, onProgress: com.antivocale.app.data.ExternalImportProgress): ExternalModelRecord = throw UnsupportedOperationException()
}
