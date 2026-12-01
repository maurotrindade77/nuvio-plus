package space.nuvio.nativelegacy

import kotlin.concurrent.thread

internal class DnsDiagnostic(
    private val probe: () -> CloudflareDns.Probe,
    private val launch: (() -> Unit) -> Unit = { task ->
        thread(name = "nuvio-doh-test", isDaemon = true) { task() }
    },
) {
    // The JNI bridge in android.h reads [attempt, phase, A route, AAAA route].
    enum class Phase(val code: Int) { IDLE(0), RUNNING(1), DONE(2), NETWORK_CHANGED(3) }

    class Snapshot(val attempt: Int, val phase: Phase, result: CloudflareDns.Probe = CloudflareDns.Probe()) {
        val values = intArrayOf(attempt, phase.code, result.a, result.aaaa)
    }

    @Volatile var snapshot = Snapshot(0, Phase.IDLE)
        private set

    fun start() {
        val pending = synchronized(this) {
            if (snapshot.phase == Phase.RUNNING) return
            val attempt = if (snapshot.attempt == Int.MAX_VALUE) 1 else snapshot.attempt + 1
            Snapshot(attempt, Phase.RUNNING).also { snapshot = it }
        }
        try {
            launch {
                val result = try { probe() }
                catch (_: Exception) { CloudflareDns.Probe() }
                finish(pending, result)
            }
        } catch (_: Exception) {
            finish(pending, CloudflareDns.Probe())
        }
    }

    @Synchronized
    private fun finish(pending: Snapshot, result: CloudflareDns.Probe) {
        if (snapshot === pending) snapshot = Snapshot(pending.attempt, Phase.DONE, result)
    }

    @Synchronized
    fun networkChanged() {
        if (snapshot.attempt != 0) snapshot = Snapshot(snapshot.attempt, Phase.NETWORK_CHANGED)
    }
}
