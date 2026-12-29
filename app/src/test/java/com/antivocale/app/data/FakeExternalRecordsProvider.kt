package com.antivocale.app.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** TASK-462: test double for the records seam; empty by default. */
class FakeExternalRecordsProvider(
    initial: List<ExternalModelRecord> = emptyList(),
) : ExternalModelRecordsProvider {
    private val flow = MutableStateFlow(initial)
    override val records: StateFlow<List<ExternalModelRecord>> = flow

    /** TASK-1356: replaces the whole snapshot (a mid-test link seed). */
    fun setRecords(records: List<ExternalModelRecord>) {
        flow.value = records
    }
}
