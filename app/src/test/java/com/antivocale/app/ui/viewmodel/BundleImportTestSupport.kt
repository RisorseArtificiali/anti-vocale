package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.ExternalModelListJson
import com.antivocale.app.data.ExternalModelRecord
import java.io.File

/** TASK-924 simplify pass: the bundle-import fixtures the restore and link
 *  suites had duplicated verbatim. One home: a fixture change lands once.
 *  (The TestScope.await this file also carried moved to
 *  com.antivocale.app.testing in TASK-1166.) */
internal object BundleImportTestSupport {
    fun hashFile(f: File): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes())
            .joinToString("") { "%02x".format(it) }

    fun storedRecords(json: String?): List<ExternalModelRecord> =
        ExternalModelListJson.decode(json)
}
