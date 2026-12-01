package com.nuvio.tv.core.network

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import java.net.Proxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Dns
import okhttp3.OkHttpClient

/**
 * One choice and one DoH cache per process. The lifetime and preference model is
 * adapted from NvAndroidNetwork in Nuvio Native Legacy by Mauro Trindade, GPL-3.0.
 */
internal object AppDns {
    private const val KEY = "cloudflare_doh"
    private lateinit var preferences: SharedPreferences

    internal class Session(
        val cloudflareEnabled: Boolean,
        systemDns: Dns = Dns.SYSTEM,
        private val createResolver: () -> CloudflareDns = { CloudflareDns.create() }
    ) {
        private var resolver: CloudflareDns? = null

        @Synchronized
        private fun resolver(): CloudflareDns =
            resolver ?: createResolver().also { resolver = it }

        val dns: Dns = IPv4FirstDns(
            if (cloudflareEnabled) {
                object : Dns {
                    override fun lookup(hostname: String) = resolver().lookup(hostname)
                }
            } else {
                systemDns
            }
        )

        val diagnostic = DnsDiagnostic(probe = { resolver().probe() })

        fun test() {
            if (cloudflareEnabled) diagnostic.start()
        }

        @Synchronized
        fun networkChanged() {
            resolver?.close()
            resolver = null
            diagnostic.networkChanged()
        }
    }

    // The application initializes this before constructing its HTTP clients.
    @Volatile private var session = Session(cloudflareEnabled = false)
    private val preference = MutableStateFlow(false)
    val requestedCloudflare = preference.asStateFlow()
    val activeCloudflare get() = session.cloudflareEnabled
    val diagnostic get() = session.diagnostic.snapshots

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences("app_network", Context.MODE_PRIVATE)
        val enabled = preferences.getBoolean(KEY, false)
        preference.value = enabled
        session = Session(enabled)
        if (!enabled) return

        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
        val initialNetwork = connectivity.activeNetwork
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            private var network = initialNetwork
            private var link = initialNetwork?.let(connectivity::getLinkProperties)

            override fun onAvailable(network: Network) {
                if (this.network == network) return
                this.network = network
                link = null
                session.networkChanged()
            }

            override fun onLost(network: Network) {
                if (this.network != network) return
                this.network = null
                link = null
                session.networkChanged()
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (this.network != network) return
                val previous = link
                link = linkProperties
                if (previous != null && previous != linkProperties) session.networkChanged()
            }
        })
    }

    fun setCloudflarePreference(enabled: Boolean): Boolean {
        val saved = preferences.edit().putBoolean(KEY, enabled).commit()
        if (saved) preference.value = enabled
        return saved
    }

    fun test() = session.test()

    fun configure(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .dns(session.dns)
        .apply {
            // An HTTP proxy can resolve origin names itself, bypassing OkHttp's DNS.
            if (activeCloudflare) proxy(Proxy.NO_PROXY)
        }
}

internal fun OkHttpClient.Builder.withAppDns(): OkHttpClient.Builder = AppDns.configure(this)
