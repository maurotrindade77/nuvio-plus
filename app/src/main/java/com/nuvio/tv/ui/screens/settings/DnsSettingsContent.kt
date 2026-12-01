package com.nuvio.tv.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.network.AppDns
import com.nuvio.tv.core.network.CloudflareDns
import com.nuvio.tv.core.network.DnsDiagnostic
import com.nuvio.tv.ui.components.NuvioDialog
import com.nuvio.tv.ui.screens.detail.requestFocusAfterFrames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DnsSettingsContent(initialFocusRequester: FocusRequester?) {
    val requested by AppDns.requestedCloudflare.collectAsStateWithLifecycle()
    val active = AppDns.activeCloudflare
    val mode = stringResource(
        if (active) R.string.dns_mode_cloudflare else R.string.dns_mode_system
    )
    val description = if (requested != active) {
        stringResource(R.string.dns_active_pending, mode)
    } else {
        stringResource(R.string.dns_active_mode, mode)
    }
    val testFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var saving by remember { mutableStateOf(false) }
    var showDiagnostic by remember { mutableStateOf(false) }

    LaunchedEffect(initialFocusRequester) { initialFocusRequester?.requestFocusAfterFrames() }

    Column(
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SettingsDetailHeader(stringResource(R.string.dns_settings_network), stringResource(R.string.dns_network_subtitle))
        SettingsGroupCard(modifier = Modifier.fillMaxWidth(), title = stringResource(R.string.dns_group_title)) {
            SettingsToggleRow(
                modifier = initialFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier,
                title = stringResource(R.string.dns_cloudflare),
                subtitle = description,
                checked = requested,
                onToggle = {
                    if (!saving) {
                        saving = true
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) { AppDns.setCloudflarePreference(!requested) }
                            saving = false
                            if (!saved) Toast.makeText(context, R.string.dns_save_error, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                expandSubtitleOnFocus = true
            )
            SettingsActionRow(
                modifier = Modifier.focusRequester(testFocus),
                title = stringResource(R.string.dns_test_title),
                subtitle = stringResource(R.string.dns_test_domain, CloudflareDns.PROBE_HOST),
                onClick = {
                    showDiagnostic = true
                    AppDns.test()
                }
            )
        }
    }

    if (showDiagnostic) {
        DnsDiagnosticDialog(active = active, requested = requested, onDismiss = {
            showDiagnostic = false
            scope.launch { testFocus.requestFocusAfterFrames() }
        })
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsDiagnosticDialog(active: Boolean, requested: Boolean, onDismiss: () -> Unit) {
    val snapshot by AppDns.diagnostic.collectAsStateWithLifecycle()
    val closeFocus = remember { FocusRequester() }
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.dns_test_title),
        subtitle = stringResource(R.string.dns_test_scope),
        width = 560.dp
    ) {
        Column(
            modifier = Modifier.weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(stringResource(R.string.dns_test_domain, CloudflareDns.PROBE_HOST))
            if (!active) {
                Text(
                    stringResource(if (requested) R.string.dns_test_pending else R.string.dns_test_disabled)
                )
            } else {
                when (snapshot.phase) {
                    DnsDiagnostic.Phase.IDLE, DnsDiagnostic.Phase.RUNNING -> {
                        Text(stringResource(R.string.dns_test_running), style = MaterialTheme.typography.titleMedium)
                        if (snapshot.attempt > 0) Text(stringResource(R.string.dns_test_attempt, snapshot.attempt))
                    }
                    DnsDiagnostic.Phase.NETWORK_CHANGED -> Text(stringResource(R.string.dns_test_network_changed))
                    DnsDiagnostic.Phase.DONE -> {
                        val result = snapshot.result
                        val outcome = when (DnsDiagnostic.outcome(result)) {
                            DnsDiagnostic.Outcome.WORKING -> R.string.dns_test_working
                            DnsDiagnostic.Outcome.PARTIAL -> R.string.dns_test_partial
                            DnsDiagnostic.Outcome.NO_ADDRESSES -> R.string.dns_test_no_addresses
                            DnsDiagnostic.Outcome.NO_RESPONSE -> R.string.dns_test_no_response
                        }
                        Text(stringResource(outcome), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.dns_test_attempt_duration, snapshot.attempt, result.elapsedMs))
                        DnsQueryResult(stringResource(R.string.dns_test_ipv4), result.a)
                        DnsQueryResult(stringResource(R.string.dns_test_ipv6), result.aaaa)
                    }
                }
            }
        }
        if (active) {
            Button(onClick = AppDns::test, enabled = snapshot.phase != DnsDiagnostic.Phase.RUNNING) {
                Text(stringResource(R.string.dns_test_retry))
            }
        }
        Button(onClick = onDismiss, modifier = Modifier.focusRequester(closeFocus)) {
            Text(stringResource(R.string.dns_test_close))
        }
        LaunchedEffect(Unit) { closeFocus.requestFocusAfterFrames() }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun DnsQueryResult(type: String, route: Int) {
    val label = when {
        route == 0 -> stringResource(R.string.dns_query_no_response, type)
        route < 0 -> stringResource(R.string.dns_query_no_addresses, type, CloudflareDns.ENDPOINTS[-route - 1])
        else -> stringResource(R.string.dns_query_addresses, type, CloudflareDns.ENDPOINTS[route - 1])
    }
    Text(label)
}
