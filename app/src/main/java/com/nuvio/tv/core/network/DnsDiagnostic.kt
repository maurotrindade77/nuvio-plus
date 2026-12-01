package com.nuvio.tv.core.network

// Adapted from Nuvio Native Legacy by Mauro Trindade (GPL-3.0), revision 8425838a2.

import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class DnsDiagnostic(
    private val probe: () -> CloudflareDns.Probe,
    private val launch: (() -> Unit) -> Unit = { task ->
        thread(name = "nuvio-doh-test", isDaemon = true) { task() }
    }
) {
    enum class Phase { IDLE, RUNNING, DONE, NETWORK_CHANGED }
    enum class Outcome { WORKING, PARTIAL, NO_ADDRESSES, NO_RESPONSE }

    data class Snapshot(
        val attempt: Int = 0,
        val phase: Phase = Phase.IDLE,
        val result: CloudflareDns.Probe = CloudflareDns.Probe()
    )

    private val state = MutableStateFlow(Snapshot())
    val snapshots = state.asStateFlow()

    fun start() {
        val pending = synchronized(this) {
            val previous = state.value
            if (previous.phase == Phase.RUNNING) return
            val attempt = if (previous.attempt == Int.MAX_VALUE) 1 else previous.attempt + 1
            Snapshot(attempt, Phase.RUNNING).also { state.value = it }
        }
        try {
            launch {
                val result = try {
                    probe()
                } catch (_: Exception) {
                    CloudflareDns.Probe()
                }
                finish(pending, result)
            }
        } catch (_: Exception) {
            finish(pending, CloudflareDns.Probe())
        }
    }

    @Synchronized
    private fun finish(pending: Snapshot, result: CloudflareDns.Probe) {
        if (state.value === pending) state.value = pending.copy(phase = Phase.DONE, result = result)
    }

    @Synchronized
    fun networkChanged() {
        val attempt = state.value.attempt
        if (attempt != 0) state.value = Snapshot(attempt, Phase.NETWORK_CHANGED)
    }

    companion object {
        fun outcome(result: CloudflareDns.Probe): Outcome = when {
            result.a > 0 && result.aaaa > 0 -> Outcome.WORKING
            result.a > 0 || result.aaaa > 0 -> Outcome.PARTIAL
            result.a != 0 || result.aaaa != 0 -> Outcome.NO_ADDRESSES
            else -> Outcome.NO_RESPONSE
        }
    }
}
