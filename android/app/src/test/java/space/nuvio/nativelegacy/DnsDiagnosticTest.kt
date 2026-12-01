package space.nuvio.nativelegacy

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class DnsDiagnosticTest {
    private val workers = ArrayDeque<() -> Unit>()
    private var probe = CloudflareDns.Probe(1, 2, 28)
    private val diagnostic = DnsDiagnostic({ probe }, { workers.addLast(it) })

    private fun assertSnapshot(attempt: Int, phase: DnsDiagnostic.Phase, a: Int = 0, aaaa: Int = 0, ms: Int = 0) {
        assertArrayEquals(intArrayOf(attempt, phase.code, a, aaaa, ms), diagnostic.snapshot.values)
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
