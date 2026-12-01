package space.nuvio.nativelegacy

import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.SOARecord
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class CloudflareDnsTest {
    private val host = "stream.example"
    private val zone = Name.fromString("example.")

    private fun reply(query: ByteArray, code: Int = Rcode.NOERROR, ttl: Long = 3): ByteArray {
        val sent = Message(query)
        val question = sent.question
        val result = Message(sent.header.id)
        result.header.setFlag(Flags.QR.toInt())
        result.header.rcode = code
        result.addRecord(question, Section.QUESTION)
        when (code) {
            Rcode.NOERROR -> if (question.type == Type.A) {
                result.addRecord(ARecord(question.name, DClass.IN, ttl,
                    InetAddress.getByAddress(byteArrayOf(10, 0, 0, 5))), Section.ANSWER)
            } else {
                result.addRecord(AAAARecord(question.name, DClass.IN, ttl,
                    InetAddress.getByAddress(ByteArray(16).also { it[0] = 0x20; it[15] = 5 })), Section.ANSWER)
            }
            Rcode.NXDOMAIN -> result.addRecord(SOARecord(zone, DClass.IN, ttl, zone, zone,
                1, 1, 1, 1, 2), Section.AUTHORITY)
        }
        return result.toWire()
    }

    @Test fun ipv4BootstrapCanReturnBothFamiliesAndCacheExpires() {
        var now = 0L
        val attempts = mutableListOf<Pair<Int, Int>>()
        val dns = CloudflareDns({ endpoint, q, _ ->
            attempts += endpoint to Message(q).question.type
            reply(q)
        }, { now })
        assertEquals(2, dns.lookup(host).size)
        now = 2999
        assertEquals(2, dns.lookup("STREAM.example.").size)
        assertEquals(listOf(0 to Type.A, 0 to Type.AAAA), attempts)
        now = 3000
        dns.lookup(host)
        assertEquals(4, attempts.size)
    }

    @Test fun eachDiagnosticRefreshesBothFamiliesEvenWhenLookupIsCached() {
        val attempts = mutableListOf<Pair<Int, Int>>()
        val dns = CloudflareDns({ endpoint, query, _ ->
            val question = Message(query).question
            assertEquals("example.com.", question.name.toString())
            attempts += endpoint to question.type
            reply(query)
        }, { 0L })

        dns.lookup(CloudflareDns.PROBE_HOST)
        assertEquals(CloudflareDns.Probe(1, 1), dns.probe())
        assertEquals(CloudflareDns.Probe(1, 1), dns.probe())
        dns.lookup(CloudflareDns.PROBE_HOST)

        val queryPair = listOf(0 to Type.A, 0 to Type.AAAA)
        assertEquals(queryPair + queryPair + queryPair, attempts)
    }

    @Test fun diagnosticReportsTheRouteForEachFamilyAndRetriesOnTheNextTest() {
        var primaryAaaaFails = true
        val dns = CloudflareDns({ endpoint, query, _ ->
            if (primaryAaaaFails && endpoint == 0 && Message(query).question.type == Type.AAAA)
                throw SocketTimeoutException()
            reply(query)
        }, { 0L })

        assertEquals(CloudflareDns.Probe(1, 2), dns.probe())
        primaryAaaaFails = false
        assertEquals(CloudflareDns.Probe(1, 1), dns.probe())
    }

    @Test fun diagnosticReportsMissingFamiliesWithoutFallbackToSystemDns() {
        var answerIpv4 = true
        val dns = CloudflareDns({ _, query, _ ->
            if (answerIpv4 && Message(query).question.type == Type.A) reply(query)
            else throw ConnectException()
        }, { 0L })

        assertEquals(CloudflareDns.Probe(1, 0), dns.probe())
        answerIpv4 = false
        assertEquals(CloudflareDns.Probe(), dns.probe())
    }

    @Test fun diagnosticDistinguishesDnsReplyWithoutAddressesAndReportsElapsedTime() {
        var now = 0L
        val dns = CloudflareDns({ _, query, _ ->
            now += 12
            reply(query, if (Message(query).question.type == Type.AAAA) Rcode.NXDOMAIN else Rcode.NOERROR)
        }, { now })

        assertEquals(CloudflareDns.Probe(a = 1, aaaa = -1, elapsedMs = 24), dns.probe())
    }

    @Test fun primaryConnectionFailureReadTimeoutAndHttpFailureUseAlternate() {
        for (error in listOf(ConnectException(), SocketTimeoutException(), IOException("HTTP 503"))) {
            val attempts = mutableListOf<Int>()
            val dns = CloudflareDns({ endpoint, q, timeout ->
                attempts += endpoint
                assertTrue(timeout in 1..1000)
                if (endpoint == 0) throw error
                reply(q)
            })
            assertEquals(2, dns.lookup(host).size)
            assertEquals(listOf(0, 1, 1), attempts)
        }
    }

    @Test fun ipv6RouteStillResolvesBothFamiliesIfIpv4IsUnavailable() {
        val attempts = mutableListOf<Int>()
        val dns = CloudflareDns({ endpoint, q, _ ->
            attempts += endpoint
            if (endpoint < 2) throw ConnectException()
            reply(q)
        })
        assertEquals(2, dns.lookup(host).size)
        assertEquals(listOf(0, 1, 2, 2), attempts)
    }

    @Test fun dnsServfailTriesAlternateButNxdomainDoesNot() {
        val attempts = mutableListOf<Int>()
        var now = 0L
        val dns = CloudflareDns({ endpoint, q, _ ->
            attempts += endpoint
            reply(q, if (endpoint == 0) Rcode.SERVFAIL else Rcode.NXDOMAIN)
        }, { now })
        val missing = assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        assertTrue(missing !is CloudflareDns.Unavailable)
        assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        assertEquals(listOf(0, 1), attempts)
        now = 2000
        assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        assertEquals(listOf(0, 1, 0, 1), attempts)
    }

    @Test fun allRoutesFailWithoutSystemFallbackOrRepeatedWait() {
        var now = 0L
        val attempts = mutableListOf<Int>()
        val dns = CloudflareDns({ endpoint, _, timeout ->
            attempts += endpoint
            now += timeout
            throw SocketTimeoutException()
        }, { now })
        // A system resolver would know this name. The strict resolver must
        // still report failure after exhausting its four Cloudflare routes.
        assertThrows(CloudflareDns.Unavailable::class.java) { dns.lookup("example.com") }
        assertEquals(listOf(0, 1, 2, 3), attempts)
        assertEquals(4000L, now)
        assertThrows(CloudflareDns.Unavailable::class.java) { dns.lookup("example.com") }
        assertEquals(4, attempts.size)
        now += 15001
        assertThrows(CloudflareDns.Unavailable::class.java) { dns.lookup("example.com") }
        assertEquals(8, attempts.size)
    }

    @Test fun closingARouteGenerationDiscardsCachedResults() {
        var closed = false
        val dns = CloudflareDns(send = { _, q, _ -> reply(q) }, closeTransport = { closed = true })
        assertEquals(2, dns.lookup(host).size)
        dns.close()
        assertTrue(closed)
        assertThrows(CloudflareDns.Unavailable::class.java) { dns.lookup(host) }
    }

    @Test fun literalsAndLoopbackSkipDnsQueries() {
        val dns = CloudflareDns({ _, _, _ -> throw AssertionError("unexpected DNS query") })
        assertEquals(1, dns.lookup("127.0.0.1").size)
        assertEquals(1, dns.lookup("[::1]").size)
        assertEquals(2, dns.lookup("localhost.").size)
    }
}
