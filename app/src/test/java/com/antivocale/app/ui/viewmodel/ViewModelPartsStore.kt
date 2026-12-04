package com.antivocale.app.ui.viewmodel

import com.antivocale.app.data.local.TranscriptTextStore
import io.mockk.mockk

/**
 * TASK-1122 (GH #190): the parts seam's relaxed stand-in for the
 * LogsViewModel suites that never land or reassemble anything. The one
 * suite that observes the flow (RowCacheTest) stubs [TranscriptTextStore.fullTextFlow]
 * on the returned mock; a relaxed Flow answer is fine for every other
 * suite because nothing collects it.
 */
internal fun viewModelPartsStore(): TranscriptTextStore = mockk(relaxed = true)
