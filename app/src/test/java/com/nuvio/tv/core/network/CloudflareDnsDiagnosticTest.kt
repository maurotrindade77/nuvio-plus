package com.nuvio.tv.core.network

// Adapted from Nuvio Native Legacy by Mauro Trindade (GPL-3.0), revision 8425838a2.

import org.junit.Assert.assertEquals
import org.junit.Test

class CloudflareDnsDiagnosticTest {
    private val workers = ArrayDeque<() -> Unit>()
    private var probe = CloudflareDns.Probe(1, 2, 28)
    private val diagnostic = DnsDiagnostic({ probe }, { workers.addLast(it) })

    private fun assertSnapshot(attempt: Int, phase: DnsDiagnostic.Phase, a: Int = 0, aaaa: Int = 0, ms: Int = 0) {
        assertEquals(DnsDiagnostic.Snapshot(attempt, phase, CloudflareDns.Probe(a, aaaa, ms)), diagnostic.snapshots.value)
    }

    @Test fun outcomesDistinguishMissingAnswersAndValidEmptyReplies() {
        val cases = mapOf(
            CloudflareDns.Probe(1, 2) to DnsDiagnostic.Outcome.WORKING,
            CloudflareDns.Probe(0, 4) to DnsDiagnostic.Outcome.PARTIAL,
            CloudflareDns.Probe(1, -3) to DnsDiagnostic.Outcome.PARTIAL,
            CloudflareDns.Probe(-2, -2) to DnsDiagnostic.Outcome.NO_ADDRESSES,
            CloudflareDns.Probe(0, -2) to DnsDiagnostic.Outcome.NO_ADDRESSES,
            CloudflareDns.Probe() to DnsDiagnostic.Outcome.NO_RESPONSE
        )
        cases.forEach { (probe, expected) -> assertEquals(expected, DnsDiagnostic.outcome(probe)) }
    }

    @Test fun repeatedTestsClearThePreviousResultAndAdvanceTheAttempt() {
        assertSnapshot(0, DnsDiagnostic.Phase.IDLE)
        diagnostic.start()
        diagnostic.start()
        assertSnapshot(1, DnsDiagnostic.Phase.RUNNING)
        assertEquals(1, workers.size)
        workers.removeFirst().invoke()
        assertSnapshot(1, DnsDiagnostic.Phase.DONE, 1, 2, 28)

        diagnostic.start()
        assertSnapshot(2, DnsDiagnostic.Phase.RUNNING)
        probe = CloudflareDns.Probe(0, -3, 1040)
        workers.removeFirst().invoke()
        assertSnapshot(2, DnsDiagnostic.Phase.DONE, 0, -3, 1040)
    }

    @Test fun aNetworkChangeInvalidatesResultsAndLateCompletions() {
        diagnostic.networkChanged()
        assertSnapshot(0, DnsDiagnostic.Phase.IDLE)
        diagnostic.start()
        diagnostic.networkChanged()
        assertSnapshot(1, DnsDiagnostic.Phase.NETWORK_CHANGED)

        diagnostic.start()
        workers.removeFirst().invoke()
        assertSnapshot(2, DnsDiagnostic.Phase.RUNNING)
        workers.removeFirst().invoke()
        assertSnapshot(2, DnsDiagnostic.Phase.DONE, 1, 2, 28)

        diagnostic.networkChanged()
        assertSnapshot(2, DnsDiagnostic.Phase.NETWORK_CHANGED)
    }
}
