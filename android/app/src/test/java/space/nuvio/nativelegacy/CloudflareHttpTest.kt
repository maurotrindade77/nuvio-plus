package space.nuvio.nativelegacy

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class CloudflareHttpTest {
    @Test fun devicePreferenceTakesEffectOnNextStart() {
        var saved: Boolean? = null
        lateinit var editor: SharedPreferences.Editor
        editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader, arrayOf(SharedPreferences.Editor::class.java),
        ) { _, call, args ->
            when (call.name) {
                "putBoolean" -> { saved = args[1] as Boolean; editor }
                "commit" -> true
                else -> error(call.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, call, args ->
            when (call.name) {
                "getBoolean" -> saved ?: args[1]
                "edit" -> editor
                else -> error(call.name)
            }
        } as SharedPreferences
        try {
            NvAndroidNetwork.start(prefs)
            assertTrue(NvAndroidNetwork.strict)
            assertTrue(NvAndroidNetwork.save(false))
            assertFalse(NvAndroidNetwork.preference())
            assertTrue(NvAndroidNetwork.strict)
            NvAndroidNetwork.start(prefs)
            assertFalse(NvAndroidNetwork.strict)
        } finally {
            saved = null
            NvAndroidNetwork.start(prefs)
        }
    }

    @Test fun jniHttpFallbackAdapterStreamsBinaryBodyAndHeaders() {
        MockWebServer().use { origin ->
            origin.enqueue(MockResponse().setResponseCode(206).setBody("xyz")
                .setHeader("Content-Range", "bytes 42-44/100"))
            val conn = NvAndroidNetwork.connection(origin.url("/range").toUrl(), 3000)
            try {
                conn.requestMethod = "PATCH"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(2)
                conn.setRequestProperty("Range", "bytes=42-44")
                conn.outputStream.use { it.write(byteArrayOf(0, 127)) }
                assertEquals(206, conn.responseCode)
                assertEquals("bytes 42-44/100", conn.getHeaderField("Content-Range"))
                assertEquals("xyz", conn.inputStream.use { it.reader().readText() })
                val request = origin.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("PATCH", request.method)
                assertEquals("bytes=42-44", request.getHeader("Range"))
                assertTrue(byteArrayOf(0, 127).contentEquals(request.body.readByteArray()))
            } finally {
                conn.disconnect()
                NvAndroidNetwork.networkChanged()
            }
        }
    }

    @Test fun crossOriginRedirectKeepsRangeAndDropsSourceCredentials() {
        MockWebServer().use { dest ->
            MockWebServer().use { source ->
                dest.enqueue(MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes 42-44/100").setBody("xyz"))
                val target = dest.url("/part").newBuilder().host("localhost").build()
                source.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target))
                val request = Request.Builder().url(source.url("/file"))
                    .header("Authorization", "source-auth").header("Cookie", "session=source")
                    .header("X-Addon-Key", "source-key").header("Range", "bytes=42-44").build()
                try {
                    NvAndroidNetwork.calls().newCall(request).execute().use { res ->
                        assertEquals(206, res.code)
                        assertEquals("bytes 42-44/100", res.header("Content-Range"))
                        assertEquals("xyz", res.body!!.string())
                    }
                    val first = source.takeRequest(2, TimeUnit.SECONDS)!!
                    val next = dest.takeRequest(2, TimeUnit.SECONDS)!!
                    assertEquals("source-auth", first.getHeader("Authorization"))
                    assertEquals("bytes=42-44", next.getHeader("Range"))
                    assertNull(next.getHeader("Authorization"))
                    assertNull(next.getHeader("Cookie"))
                    assertNull(next.getHeader("X-Addon-Key"))
                } finally {
                    NvAndroidNetwork.networkChanged()
                }
            }
        }
    }
}
