package com.antivocale.app.ui.viewmodel

import com.antivocale.app.entities.EntityType
import com.antivocale.app.transcription.staticRegistry
import com.antivocale.app.testing.await
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone

/**
 * TASK-1125 tranche 6: the ViewModel extraction lane ([LogsViewModel
 * .entityChipsOf]). The arms below pin the criterion contract end to end:
 * the extraction runs and finds real entities; the REFERENCE INSTANT is the
 * message's own moment (AC2: "domani alle cinque" on a row stamped yesterday
 * resolves to the row's tomorrow, never the reading time); and the cache
 * keys on the row's IDENTITY, so an equal row re-runs no grammar and a
 * changed text re-extracts (the TASK-1264 rule: no per-emission churn).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModelEntityChipsTest : ViewModelTeardownTest() {

    private lateinit var viewModel: LogsViewModel
    private val testDispatcher = StandardTestDispatcher()
    private val appScope = register(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    private val partsStore = viewModelPartsStore()

    private val rome = ZoneId.of("Europe/Rome")

    /** The runner's zone, captured at instance construction (JUnit4 builds
     *  a fresh suite per test) and restored after every test. The
     *  extraction lane resolves calendar words in the DEVICE zone by
     *  design (a zone change re-resolves every day, so it rides the cache
     *  key), and a CI runner sits in UTC: the suite must state which
     *  device it emulates instead of presuming the host's zone (TASK-1427,
     *  the 2027-01-02 CI red). */
    private val savedTimeZone: TimeZone = TimeZone.getDefault()

    /** 2026-12-30 10:00 +01:00, the corpus's reference moment. */
    private fun referenceMs(): Long =
        ZonedDateTime.of(2026, 12, 30, 10, 0, 0, 0, rome).toInstant().toEpochMilli()

    @Before
    fun setup() {
        TimeZone.setDefault(TimeZone.getTimeZone(rome.id))
        Dispatchers.setMain(testDispatcher)
        val logDao = mockk<com.antivocale.app.data.local.LogDao>(relaxed = true)
        every { logDao.getAll() } returns MutableStateFlow(emptyList())
        every { partsStore.fullFirstPassFlow(any()) } returns MutableStateFlow(null)
        every { partsStore.fullCuesFlow(any()) } returns MutableStateFlow(null)
        every { partsStore.fullTextFlow(any()) } returns MutableStateFlow("")
        viewModel = register(
            LogsViewModel(
                mockk(relaxed = true), logDao, stubPreferencesManager(), staticRegistry(),
                mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), orchestrator = mockk(relaxed = true),
                duplicateGuard = mockk(relaxed = true), appScope = appScope,
                transcriptTextStore = partsStore,
            )
        )
    }

    override fun afterTeardown() {
        TimeZone.setDefault(savedTimeZone)
    }

    private fun entry(text: String, taskId: String = "t1") = LogEntry(
        taskId = taskId,
        type = LogEntry.Type.AUDIO,
        status = LogEntry.Status.SUCCESS,
        timestamp = referenceMs(),
        result = text,
        // The language rule: a row the backend reported as Italian. Without
        // it the seam answers its NORMAL empty (the no-grammar case).
        detectedLanguage = "it",
    )

    @Test
    fun `the row extracts its entities`() = runTest {
        val chips = viewModel.entityChipsOf(
            entry("Ci vediamo domani alle cinque, chiamami al 335 1234567"), null)
        assertEquals(
            listOf(EntityType.DATE_TIME, EntityType.PHONE),
            chips.map { it.type },
        )
    }

    @Test
    fun `the reference instant is the message moment not the reading time`() = runTest {
        // domani relative to the row's stamp is 2026-12-31 17:00, even though
        // the test process runs in 2026-12-31 or later.
        val chips = viewModel.entityChipsOf(entry("ci vediamo domani alle cinque"), null)
        val resolved = chips.single().dateTime!!
        val expected = ZonedDateTime.of(2026, 12, 31, 17, 0, 0, 0, rome).toInstant()
        assertEquals(expected, Instant.ofEpochMilli(resolved.startMs))
    }

    @Test
    fun `an equal row identity is served from the cache`() = runTest {
        val row = entry("domani alle cinque")
        val first = viewModel.entityChipsOf(row, null)
        await("the first extraction to land") { first.isNotEmpty() }
        val second = viewModel.entityChipsOf(row, null)
        assertSame(first, second)
    }

    @Test
    fun `a changed text is a new identity and re-extracts`() = runTest {
        val row = entry("domani alle cinque")
        val first = viewModel.entityChipsOf(row, null)
        await("the first extraction to land") { first.isNotEmpty() }
        val rewritten = row.copy(result = "chiamami al 335 1234567")
        val second = viewModel.entityChipsOf(rewritten, null)
        assertEquals(listOf(EntityType.PHONE), second.map { it.type })
    }
}
