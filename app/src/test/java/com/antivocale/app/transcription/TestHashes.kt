package com.antivocale.app.transcription

/**
 * TASK-1313 (/simplify, review F5): the ONE hex SHA-256 helper for this
 * package's tests (the pin-gate fixtures hash the bytes they write); the
 * private per-suite pastes it replaced were copy 8 of the same three lines.
 * Own file, deliberately: CatalogTestSupport's top-level catalog parse is
 * eager on first access of anything in that file, and hash-only importers
 * must not drag the catalog fixture in with them.
 */
fun sha256ForTest(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
