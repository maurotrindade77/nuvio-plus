package space.nuvio.nativelegacy

import android.content.SharedPreferences
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal object NvAndroidNetwork {
    private const val KEY = "cloudflare_doh"
    private lateinit var preferences: SharedPreferences
    @Volatile var strict = true
        private set

    fun start(prefs: SharedPreferences) {
        preferences = prefs
        strict = preference()
    }

    fun preference(): Boolean = preferences.getBoolean(KEY, true)
    fun save(enabled: Boolean): Boolean = preferences.edit().putBoolean(KEY, enabled).commit()

    private class Network {
        val dns = CloudflareDns.create()
        val direct = OkHttpClient.Builder()
            .dns(dns).proxy(Proxy.NO_PROXY)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val redirect = direct.newBuilder().addInterceptor(::follow).build()
        val revalidation = redirect.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()
    }
    private val lock = Any()
    @Volatile private var current: Network? = null

    private fun network(): Network = current ?: synchronized(lock) {
        current ?: Network().also { current = it }
    }

    fun networkChanged() {
        val old = synchronized(lock) { current.also { current = null } }
        old?.dns?.close()
        old?.direct?.dispatcher?.cancelAll()
        old?.direct?.connectionPool?.evictAll()
    }

    fun addresses(host: String): String {
        check(Looper.myLooper() != Looper.getMainLooper())
        val network = network()
        val addresses = network.dns.lookup(host)
        if (current !== network) throw CloudflareDns.Unavailable()
        return addresses.joinToString(" ") { it.hostAddress ?: "" }
    }

    fun probeDns(): CloudflareDns.Probe {
        check(strict && Looper.myLooper() != Looper.getMainLooper())
        val network = network()
        val result = network.dns.probe()
        if (current !== network) throw CloudflareDns.Unavailable()
        return result
    }

    fun calls(origin: HttpUrl? = null, revalidation: Boolean = false): Call.Factory = Call.Factory { request ->
        val network = network()
        val client = if (revalidation) network.revalidation else network.redirect
        client.newCall(if (origin != null && !sameOrigin(origin, request.url)) withoutCredentials(request) else request)
    }

    fun connection(url: URL, deadlineMs: Int = 0): HttpURLConnection =
        if (strict) StrictConnection(url, deadlineMs) else url.openConnection() as HttpURLConnection

    fun sameOrigin(from: HttpUrl, to: HttpUrl): Boolean =
        from.scheme == to.scheme && from.host == to.host && from.port == to.port

    fun publicHeader(name: String): Boolean = when (name.lowercase()) {
        "accept", "accept-encoding", "accept-language", "range", "user-agent" -> true
        else -> false
    }

    private fun withoutCredentials(request: Request): Request = request.newBuilder().apply {
        for (name in request.headers.names()) if (!publicHeader(name)) removeHeader(name)
    }.build()

    private fun follow(chain: Interceptor.Chain): Response {
        var request = chain.request()
        repeat(10) {
            val response = chain.proceed(request)
            val target = response.header("Location")?.let { request.url.resolve(it) }
            if (response.code !in setOf(300, 301, 302, 303, 307, 308) || target == null) return response
            val convert = (response.code == 303 && request.method != "HEAD") ||
                (response.code in 300..302 && request.method == "POST")
            val crossOrigin = !sameOrigin(request.url, target)
            response.close()
            if (crossOrigin && request.body != null && !convert)
                throw IOException("Redirecionamento HTTP com corpo para outra origem")
            if (crossOrigin) request = withoutCredentials(request)
            request = request.newBuilder().url(target).apply {
                if (convert) {
                    get()
                    removeHeader("Content-Length")
                    removeHeader("Content-Type")
                    removeHeader("Transfer-Encoding")
                }
                if (crossOrigin) removeHeader("Host")
            }.build()
        }
        throw IOException("Redirecionamentos HTTP demais")
    }

    // The parallel downloader already handles each redirect, retry and Range.
    // Expose the same connection contract so its worker/close logic stays intact.
    private class StrictConnection(url: URL, private val deadlineMs: Int) : HttpURLConnection(url) {
        private var output: ByteArrayOutputStream? = null
        @Volatile private var call: Call? = null
        @Volatile private var response: Response? = null
        @Volatile private var closed = false

        private fun startRequest(): Response {
            response?.let { return it }
            if (closed) throw IOException("Conexão cancelada")
            val request = Request.Builder().url(url.toString().toHttpUrl())
            for ((name, values) in requestProperties) for (value in values) request.addHeader(name, value)
            val body: RequestBody? = output?.toByteArray()?.toRequestBody()
                ?: if (requestMethod in setOf("POST", "PUT", "PATCH", "PROPPATCH", "REPORT")) ByteArray(0).toRequestBody() else null
            request.method(requestMethod, body)
            connected = true
            val state = network()
            val base = if (instanceFollowRedirects) state.redirect else state.direct
            // The direct Range path uses the shared client. The JNI fallback
            // may supply its own short deadline for a small response.
            val client = if (deadlineMs > 0) base.newBuilder()
                .connectTimeout(minOf(deadlineMs, 10000).toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(deadlineMs.toLong(), TimeUnit.MILLISECONDS).build() else base
            val pending = client.newCall(request.build())
            if (deadlineMs > 0) pending.timeout().timeout(deadlineMs.toLong(), TimeUnit.MILLISECONDS)
            call = pending
            if (closed) pending.cancel()
            val opened = pending.execute()
            response = opened
            if (closed) {
                opened.close()
                throw IOException("Conexão cancelada")
            }
            return opened
        }

        override fun connect() { startRequest() }
        override fun usingProxy() = false
        override fun disconnect() {
            closed = true
            call?.cancel()
            response?.close()
        }
        override fun setRequestMethod(method: String) {
            check(!connected)
            this.method = method
        }
        override fun getOutputStream() = output ?: ByteArrayOutputStream().also { output = it }
        override fun getInputStream(): InputStream = startRequest().body!!.byteStream()
        override fun getErrorStream(): InputStream? = response?.body?.byteStream()
        override fun getResponseCode() = startRequest().code
        override fun getResponseMessage() = startRequest().message
        override fun getHeaderField(name: String?): String? = name?.let { startRequest().header(it) }
        override fun getHeaderFields() = startRequest().headers.toMultimap()
        override fun getContentLengthLong() = startRequest().body?.contentLength() ?: -1L
    }
}
