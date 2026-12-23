package com.antivocale.app.data

import android.util.Log
import com.antivocale.app.di.ApplicationScope
import com.antivocale.app.util.onFailureRethrowingCancel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Valid external-model records as a [StateFlow] snapshot, for
 * [com.antivocale.app.transcription.BackendRegistry]'s dynamic descriptors.
 *
 * The seam exists for determinism: the registry must not collect a Flow on a
 * hidden scope (tests read `backends` immediately after a store mutation and
 * would race the collector), so it reads the snapshot while the default
 * implementation keeps it fresh on a background scope. Validity is evaluated
 * only when the JSON preference emits: a deleted model dir keeps deriving a
 * descriptor until the next preference write.
 */
interface ExternalModelRecordsProvider {
    val records: StateFlow<List<ExternalModelRecord>>

    /**
     * Records for backend RESOLUTION (knownness, gate inputs, picker
     * handles): store truth before the provider's first emission, the
     * emitted snapshot after (TASK-1236). The default returns the pure
     * snapshot so hand-built test providers stay deterministic.
     */
    suspend fun resolvedRecords(): List<ExternalModelRecord> = records.value
}

@Singleton
class DefaultExternalModelRecordsProvider @Inject constructor(
    private val store: ExternalModelStore,
    // Shared process-lifetime scope (TASK-438): also gains the CrashReporter
    // handler this collector was missing when it built a private scope.
    @ApplicationScope private val scope: CoroutineScope,
) : ExternalModelRecordsProvider {
    private companion object {
        const val TAG = "ExternalModelRecords"
    }

    private val _records = MutableStateFlow<List<ExternalModelRecord>>(emptyList())
    override val records: StateFlow<List<ExternalModelRecord>> = _records

    // Set only AFTER the snapshot assignment: a racing resolver either sees
    // the fresh snapshot or falls back to the store, never a stale empty one.
    @Volatile
    private var snapshotLive = false

    init {
        // Explicit Default: preserves the pre-TASK-438 private scope's built-in
        // dispatcher; the shared scope carries none.
        scope.launch(Dispatchers.Default) {
            // Keep the last snapshot on failure: an upstream error must not kill
            // the process-wide collector permanently (catch completes the flow);
            // recovery comes only with a process restart.
            store.validRecordsFlow
                .catch { Log.w(TAG, "external records collector failed", it) }
                .collect {
                    _records.value = it
                    snapshotLive = true
                }
        }
    }

    override suspend fun resolvedRecords(): List<ExternalModelRecord> {
        if (snapshotLive) return records.value
        // Cold-start bridge (TASK-1236): DataStore has no synchronous read, so
        // resolution before the first emission pays one store read. Fail open
        // to the snapshot on a store read failure, LOGGED like the collector's
        // own catch (a silent degrade would surface downstream only as a bare
        // "Unknown backend"); the house guard rethrows cancellation first, so
        // a cancelled job is never recovered as an ordinary failure.
        return runCatching { store.validRecords() }
            .onFailureRethrowingCancel {
                Log.w(TAG, "external records resolution failed; serving the snapshot", it)
            }
            .getOrDefault(records.value)
    }
}
