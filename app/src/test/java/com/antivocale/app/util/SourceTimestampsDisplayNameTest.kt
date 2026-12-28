package com.antivocale.app.util

import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * TASK-1316 slice 2: the display-name read the fallback origin needs when
 * the provider offers no moment (the WhatsApp shape: only _display_name
 * and _size). Same contract as the moment read beside it: a provider that
 * refuses, returns nothing, or answers null leaves the origin empty; the
 * value is used for the day parse and the same-name lookup, never stored.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SourceTimestampsDisplayNameTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri: Uri = Uri.parse("content://com.whatsapp.provider.media/14/PTT-20261209-WA0001.opus")

    @Suppress("DEPRECATION")
    private open class NameCursor(value: Any?) : org.robolectric.fakes.BaseCursor() {
        private val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME))
            .apply { if (value != null) addRow(listOf(value)) }
        override fun getCount(): Int = cursor.count
        override fun moveToFirst(): Boolean = cursor.moveToFirst()
        override fun isNull(column: Int): Boolean = cursor.isNull(column)
        override fun getString(column: Int): String? = cursor.getString(column)
        override fun close() = cursor.close()
    }

    @Test
    fun `a provider answering a display name returns it`() {
        Shadows.shadowOf(context.contentResolver).setCursor(uri, NameCursor("PTT-20261209-WA0001.opus"))
        assertEquals("PTT-20261209-WA0001.opus", SourceTimestamps.displayNameOrNull(context, uri))
    }

    @Test
    fun `a null name answers null`() {
        Shadows.shadowOf(context.contentResolver).setCursor(uri, NameCursor(null))
        assertNull(SourceTimestamps.displayNameOrNull(context, uri))
    }

    @Test
    fun `a refusing provider answers null, never an exception`() {
        @Suppress("DEPRECATION")
        val throwing = object : NameCursor(null) {
            override fun moveToFirst(): Boolean = throw UnsupportedOperationException("refused")
        }
        Shadows.shadowOf(context.contentResolver).setCursor(uri, throwing)
        assertNull(SourceTimestamps.displayNameOrNull(context, uri))
    }

    @Test
    fun `an unknown authority answers null`() {
        assertNull(
            SourceTimestamps.displayNameOrNull(
                context, Uri.parse("content://com.example.nothing/1")))
    }
}
