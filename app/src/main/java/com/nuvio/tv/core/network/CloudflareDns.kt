package com.nuvio.tv.core.network

// Adapted from Nuvio Native Legacy by Mauro Trindade (GPL-3.0).
// https://github.com/maurotrindade77/nuvio-plus/tree/8425838a2331fac9e5008087f24946d2f23cd23e/docs/features/dns-cloudflare

import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.LinkedHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.Address
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.SOARecord
import org.xbill.DNS.Section
import org.xbill.DNS.Type

internal class CloudflareDns(
    private val send: (Int, ByteArray, Long) -> ByteArray,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val closeTransport: () -> Unit = {},
) : Dns {
    internal sealed class LookupFailure(message: String) : UnknownHostException(message)
    internal class Unavailable : LookupFailure("Cloudflare DNS (DoH) unavailable")
    private class InvalidHost : LookupFailure("Cloudflare DNS: no address for hostname")
    private class InvalidAnswer : IOException()
    // Positive route: address received. Negative route: valid DNS response
    // without an address. Zero: no validated response from any route.
    data class Probe(val a: Int = 0, val aaaa: Int = 0, val elapsedMs: Int = 0)
    private data class Answer(
        val addresses: List<InetAddress>,
        val expires: Long,
        val nxDomain: Boolean = false,
        val route: Int = 0,
    )
    private data class Cached(val answer: Answer?, val expires: Long)
    private val lock = Any()
    private val cache = LinkedHashMap<Name, Cached>(64, 0.75f, true)
    private val flights = HashMap<Name, FutureTask<Answer>>()
    private val cooldown = LongArray(ENDPOINTS.size) { Long.MIN_VALUE }
    @Volatile private var closed = false

    fun close() {
        closed = true
        synchronized(lock) { cache.clear() }
        closeTransport()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (closed) throw Unavailable()
        val host = hostname.trimEnd('.').removeSurrounding("[", "]")
        val literal = Address.toByteArray(host, Address.IPv4) ?: Address.toByteArray(host, Address.IPv6)
        if (literal != null) return listOf(InetAddress.getByAddress(literal))
        if (host.equals("localhost", true) || host.endsWith(".localhost", true)) return listOf(
            InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
            InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 }),
        )
        val name = try { Name.fromString(host, Name.root) }
        catch (_: IOException) { throw InvalidHost() }
        return resolve(name).addresses.ifEmpty { throw InvalidHost() }
    }

    private fun resolve(name: Name): Answer {
        var owner = false
        val task = synchronized(lock) {
            cache[name]?.let {
                if (it.expires > now()) return it.answer ?: throw Unavailable()
                cache.remove(name)
            }
            flights[name] ?: run {
                if (flights.size >= MAX_FLIGHTS) throw Unavailable()
                owner = true
                FutureTask {
                    try {
                        val answer = queryBoth(name)
                        remember(name, answer, answer.expires)
                        answer
                    } catch (e: Unavailable) {
                        if (!Thread.currentThread().isInterrupted) remember(name, null, now() + FAILURE_MS)
                        throw e
                    }
                }.also { flights[name] = it }
            }
        }
        try {
            if (owner) task.run()
            val answer = task.get()
            if (closed) throw Unavailable()
            return answer
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw Unavailable()
        } catch (e: ExecutionException) {
            throw (e.cause as? UnknownHostException ?: Unavailable())
        } finally {
            if (owner) synchronized(lock) { flights.remove(name) }
        }
    }

    private fun remember(name: Name, answer: Answer?, expires: Long) = synchronized(lock) {
        if (closed || expires <= now()) return@synchronized
        cache[name] = Cached(answer, expires)
        if (cache.size > MAX_CACHE) cache.remove(cache.keys.first())
    }

    private fun queryBoth(name: Name): Answer {
        val start = now()
        val a = query(name, Type.A, start + TOTAL_MS / 2)
        if (a?.nxDomain == true) return a
        val aaaa = query(name, Type.AAAA, start + TOTAL_MS)
        if (a == null && aaaa == null) throw Unavailable()
        if (aaaa?.nxDomain == true && a?.addresses.isNullOrEmpty()) return aaaa
        val addresses = (a?.addresses.orEmpty() + aaaa?.addresses.orEmpty()).distinct()
        if (addresses.isEmpty() && (a == null || aaaa == null)) throw Unavailable()
        val partialExpiry = now() + PARTIAL_MS
        return Answer(addresses, minOf(a?.expires ?: partialExpiry, aaaa?.expires ?: partialExpiry))
    }

    fun probe(): Probe {
        val name = Name.fromString(PROBE_HOST, Name.root)
        val start = now()
        // Use the app's live DoH clients and the same wire validation. Each
        // user-initiated test has its own route cooldown and no cached answer.
        val testCooldown = LongArray(ENDPOINTS.size) { Long.MIN_VALUE }
        val a = query(name, Type.A, start + TOTAL_MS / 2, testCooldown)
        val aaaa = query(name, Type.AAAA, start + TOTAL_MS, testCooldown)
        return Probe(probeRoute(a), probeRoute(aaaa), (now() - start).coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
    }

    private fun probeRoute(answer: Answer?): Int = when {
        answer == null -> 0
        answer.addresses.isEmpty() -> -answer.route
        else -> answer.route
    }

    private fun query(name: Name, type: Int, deadline: Long, routeCooldown: LongArray = cooldown): Answer? {
        val request = Message.newQuery(Record.newRecord(name, type, DClass.IN))
        val wire = request.toWire()
        for (endpoint in ENDPOINTS.indices) {
            val remaining = deadline - now()
            if (closed || remaining <= 0 || Thread.currentThread().isInterrupted) return null
            if (synchronized(lock) { routeCooldown[endpoint] > now() }) continue
            val bytes = try { send(endpoint, wire, minOf(remaining, ATTEMPT_MS)) }
            catch (_: IOException) {
                if (Thread.currentThread().isInterrupted) return null
                synchronized(lock) { routeCooldown[endpoint] = now() + COOLDOWN_MS }
                continue
            }
            try { return decode(request, bytes).copy(route = endpoint + 1) }
            catch (_: IOException) { /* Try another Cloudflare route. */ }
        }
        return null
    }

    private fun decode(request: Message, wire: ByteArray): Answer {
        val msg = Message(wire)
        val head = msg.header
        val question = request.question
        if (head.id != request.header.id || !head.getFlag(Flags.QR.toInt()) ||
            head.opcode != Opcode.QUERY || head.getFlag(Flags.TC.toInt()) ||
            msg.getSection(Section.QUESTION).size != 1 || msg.question != question) throw InvalidAnswer()
        if (msg.rcode != Rcode.NOERROR && msg.rcode != Rcode.NXDOMAIN) throw InvalidAnswer()
        val received = now()
        val records = msg.getSection(Section.ANSWER).filter { it.dClass == DClass.IN }
        val visited = HashSet<Name>()
        var canonical = question.name
        var ttl = MAX_TTL
        while (visited.add(canonical) && visited.size <= MAX_ALIASES) {
            val aliases = records.filterIsInstance<CNAMERecord>().filter { it.name == canonical }
            if (aliases.isEmpty()) {
                val rr = records.filter { it.name == canonical && it.type == question.type }
                if (rr.isNotEmpty() && msg.rcode == Rcode.NOERROR) return Answer(rr.map {
                    when (it) {
                        is ARecord -> it.address
                        is AAAARecord -> it.address
                        else -> throw InvalidAnswer()
                    }
                }.distinct(), received + 1000 * minOf(ttl, rr.minOf { it.ttl }))
                val negative = msg.getSection(Section.AUTHORITY).filterIsInstance<SOARecord>()
                    .filter { it.dClass == DClass.IN && canonical.subdomain(it.name) }
                    .minOfOrNull { minOf(it.ttl, it.minimum) } ?: 0
                return Answer(emptyList(), received + 1000 * minOf(ttl, negative, NEGATIVE_TTL), msg.rcode == Rcode.NXDOMAIN)
            }
            val next = aliases.first().target
            if (aliases.any { it.target != next }) throw InvalidAnswer()
            ttl = minOf(ttl, aliases.minOf { it.ttl })
            canonical = next
        }
        throw InvalidAnswer()
    }

    companion object {
        private const val HOST = "cloudflare-dns.com"
        internal const val PROBE_HOST = "example.com"
        private const val ENDPOINT = "https://cloudflare-dns.com/dns-query"
        internal val ENDPOINTS = listOf("1.1.1.1", "1.0.0.1", "2606:4700:4700::1111", "2606:4700:4700::1001")
        private const val ATTEMPT_MS = 1000L
        private const val TOTAL_MS = 8000L
        private const val COOLDOWN_MS = 15_000L
        private const val MAX_TTL = 300L
        private const val NEGATIVE_TTL = 60L
        private const val PARTIAL_MS = 5000L
        private const val FAILURE_MS = 5000L
        private const val MAX_CACHE = 256
        private const val MAX_FLIGHTS = 24
        private const val MAX_ALIASES = 16
        private const val MAX_WIRE = 65_535L
        private val DNS_WIRE = "application/dns-message".toMediaType()

        fun create(): CloudflareDns {
            val clients = ENDPOINTS.map { address ->
                val bytes = Address.toByteArray(address, if (':' in address) Address.IPv6 else Address.IPv4)
                val pinned = InetAddress.getByAddress(bytes)
                OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
                    .followRedirects(false).followSslRedirects(false)
                    .dns(object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            if (hostname == HOST) listOf(pinned) else throw Unavailable()
                    })
                    .build()
            }
            return CloudflareDns(send = { endpoint, wire, timeout ->
                val request = Request.Builder().url(ENDPOINT)
                    .header("Accept", DNS_WIRE.toString()).post(wire.toRequestBody(DNS_WIRE)).build()
                val call = clients[endpoint].newCall(request)
                call.timeout().timeout(timeout, TimeUnit.MILLISECONDS)
                call.execute().use { response ->
                    val body = response.body ?: throw IOException("Missing DoH response body")
                    if (!response.isSuccessful || body.contentType()?.let { it.type == "application" && it.subtype == "dns-message" } != true)
                        throw IOException("Invalid DoH HTTP response")
                    val source = body.source()
                    if (source.request(MAX_WIRE + 1)) throw IOException("DoH response too large")
                    source.readByteArray()
                }
            }, closeTransport = {
                clients.forEach {
                    it.dispatcher.cancelAll()
                    it.connectionPool.evictAll()
                }
            })
        }
    }
}
