package dev.russell.fatebook.data.sync

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SyncRequestGateTest {

    private val gate = SyncRequestGate()

    @Test
    fun `the first request enqueues a run`() {
        assertThat(gate.shouldEnqueue()).isTrue()
    }

    @Test
    fun `requests made while a run is still waiting to start are covered by it`() {
        gate.shouldEnqueue()

        assertThat(gate.shouldEnqueue()).isFalse()
        assertThat(gate.shouldEnqueue()).isFalse()
    }

    @Test
    fun `a request made after a run has started enqueues another`() {
        gate.shouldEnqueue()
        gate.onRunStarted()

        // The running worker may already have read the queue for the last time.
        assertThat(gate.shouldEnqueue()).isTrue()
        // ...and that one waiting run covers anything queued after it.
        assertThat(gate.shouldEnqueue()).isFalse()
    }
}
