package com.antivocale.app.transcription

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * TASK-1408: the TinyASR bridge's JNI symbol set is pinned on the
 * WhistleJniSymbolSetTest model. One bridge source only (tinyasr_jni.cpp
 * builds from source on every ABI, no stub form), so the pin has two
 * jobs: the exported Java_com_antivocale_app_transcription_TinyAsrNative_*
 * set equals exactly the Kotlin `external fun` declarations (a symbol
 * exported without a declaration is dead weight; a declared without an
 * exported is a runtime UnsatisfiedLinkError that no build check sees),
 * and the R8 keep rule that makes JNI reflection survive release builds
 * actually covers this class. Both sides are DERIVED here, never listed:
 * the declared set is extracted from TinyAsrNative.kt itself, so the
 * symbol set cannot exist in three places.
 */
class TinyAsrJniSymbolSetTest {

    @Test
    fun `the exported set is exactly the Kotlin declared set`() {
        val exported = File("src/main/cpp/tinyasr_jni.cpp").readText()
            .split("\n")
            .mapNotNull { line -> JNI_SYMBOL.matchEntire(line.trim())?.groupValues?.get(1) }
            .toSet()
        val declared = File("src/main/java/com/antivocale/app/transcription/TinyAsrNative.kt")
            .readText()
            .split("\n")
            .mapNotNull { line ->
                KOTLIN_EXTERNAL.find(line.trim())?.groupValues?.get(1)
            }.toSet()
        assertEquals(
            "declared-but-not-exported fails at first call; exported-but-not-" +
                "declared is dead weight; both sides must move together",
            declared, exported)
    }

    @Test
    fun `the transcription keep rule covers the bridge class`() {
        val rules = File("proguard-rules.pro").readText()
        assertTrue(
            "the JNI bridge lives in com.antivocale.app.transcription, so the " +
                "package keep rule must exist for release builds to survive " +
                "JNI lookup (the distil-large-v3 Play-crash class)",
            rules.contains("-keep class com.antivocale.app.transcription.** { *; }"))
    }

    private companion object {
        val JNI_SYMBOL = Regex(
            "Java_com_antivocale_app_transcription_TinyAsrNative_(\\w+)\\(")
        val KOTLIN_EXTERNAL = Regex("\\bexternal fun (\\w+)\\(")
    }
}
