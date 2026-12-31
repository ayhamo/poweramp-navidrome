package com.ayham.navidrome

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Two addresses, "home" (preferred) and "away", played by two local servers. */
class AddressSwitchTest {
    private class Address {
        @Volatile var up = true
        @Volatile var html = false
        @Volatile var badGateway = false
        val seen = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    seen += request
                    return when {
                        !up -> MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        badGateway -> MockResponse().setResponseCode(502)
                        html -> MockResponse().setBody("<html>Hotel Wi-Fi login</html>")
                        request.path!!.contains("/stream") -> MockResponse().setResponseCode(206).setBody("tail")
                        else -> MockResponse().setBody("""{"subsonic-response":{"status":"ok","type":"navidrome"}}""")
                    }
                }
            }
            start()
        }
        val url = server.url("/").toString()
        /** Requests that carried the login; the others are checks. */
        val real get() = seen.filter { it.requestUrl!!.queryParameter("t") != null }
        val probes get() = seen - real.toSet()
    }

    private val home = Address()
    private val away = Address()
    private val client = SubsonicClient(listOf(ServerAddress(home.url), ServerAddress(away.url)), "me", "salt", "token", false)

    @After fun stop() {
        home.server.shutdown()
        away.server.shutdown()
    }

    @Test fun prefersTheFirstAddress() {
        client.ping()
        assertEquals(home.url, client.activeUrl)
        assertEquals(1, home.real.size)
        assertEquals(0, away.real.size)
    }

    @Test fun usesTheSecondWhenTheFirstIsUnreachable() {
        home.up = false
        client.ping()
        assertEquals(away.url, client.activeUrl)
        assertEquals(1, away.real.size)
    }

    @Test fun movesOnWhenTheAddressInUseStopsAnswering() {
        client.ping()
        home.up = false
        client.ping()
        assertEquals(away.url, client.activeUrl)
        assertEquals(1, away.real.size)
    }

    @Test fun returnsHomeAfterANetworkChange() {
        home.up = false
        client.ping()
        home.up = true
        client.ping()
        assertEquals("stays until the network changes", away.url, client.activeUrl)
        client.recheck()
        client.ping()
        assertEquals(home.url, client.activeUrl)
    }

    @Test fun resumedDownloadKeepsItsPosition() {
        client.ping()
        home.up = false
        client.stream("song", from = 1000).use { assertEquals("tail", it.body!!.string()) }
        assertEquals("bytes=1000-", away.real.single().getHeader("Range"))
    }

    @Test fun skipsAPageThatIsNotTheServer() {
        home.html = true
        client.ping()
        assertEquals(away.url, client.activeUrl)
        assertTrue("the login went to the wrong device", home.real.isEmpty())
    }

    @Test fun skipsAProxyWithoutItsServer() {
        client.ping()
        home.badGateway = true
        client.ping()
        assertEquals(away.url, client.activeUrl)
    }

    @Test fun checksDoNotCarryTheLogin() {
        client.ping()
        assertTrue(home.probes.isNotEmpty())
        assertTrue(home.probes.all { it.requestUrl!!.queryParameterNames.none { n -> n in setOf("u", "t", "s") } })
    }

    @Test fun failsWhenNoneAnswersAndRecovers() {
        home.up = false
        away.up = false
        assertThrows(IOException::class.java) { client.ping() }
        assertNull(client.activeUrl)
        away.up = true
        Thread.sleep(1100)
        client.ping()
        assertEquals(away.url, client.activeUrl)
    }

    @Test fun aSingleAddressIsUsedWithoutChecks() {
        SubsonicClient(listOf(ServerAddress(home.url)), "me", "salt", "token", false).ping()
        assertEquals(1, home.seen.size)
    }
}
