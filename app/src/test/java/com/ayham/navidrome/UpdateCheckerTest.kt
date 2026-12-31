package com.ayham.navidrome

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class UpdateCheckerTest {
    private val repo = "https://github.com/ayhamo/poweramp-navidrome/releases"

    private fun json(page: String, vararg assets: String) =
        """{"tag_name":"v1.2.0","html_url":"$page","assets":[${assets.joinToString { """{"browser_download_url":"$it"}""" }}]}"""

    @Test fun comparesVersionsByNumber() {
        assertTrue(UpdateChecker.isNewer("1.10.0", "1.9.2"))
        assertTrue(UpdateChecker.isNewer("1.1", "1.0.9"))
        assertFalse(UpdateChecker.isNewer("1.1.0", "1.1.0"))
        assertFalse(UpdateChecker.isNewer("1.1", "1.1.0"))
        assertFalse(UpdateChecker.isNewer("1.0.0", "1.1.0"))
        assertFalse(UpdateChecker.isNewer("1.1.0", "0.0.0-dev+abc1234"))
        assertFalse(UpdateChecker.isNewer("nightly", "1.0.0"))
    }

    @Test fun picksTheApk() {
        val apk = "$repo/download/v1.2.0/app-1.2.0.apk"
        assertEquals(Release("1.2.0", apk, "$repo/tag/v1.2.0"), UpdateChecker.parse(json("$repo/tag/v1.2.0", "$apk.sha256", apk)))
    }

    @Test fun fallsBackToThePage() {
        assertEquals("$repo/tag/v1.2.0", UpdateChecker.parse(json("$repo/tag/v1.2.0", "https://example.com/x.apk")).download)
    }

    @Test fun refusesAnotherSite() {
        assertThrows(IOException::class.java) { UpdateChecker.parse(json("https://example.com/v1.2.0")) }
    }

    @Test fun rateLimitIsAnError() {
        MockWebServer().use {
            it.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
            assertThrows(IOException::class.java) { UpdateChecker.fetch(it.url("/").toString()) }
        }
    }
}
