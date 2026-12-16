package com.anki.loomi.home

import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** 使用虚构凭据验证两套样式的真实请求构造，测试不访问外网。 */
class CartoTilesTest {
    @Test fun bothStylesKeepKeyOutOfCacheAndEncodeItOnce() {
        for (dark in listOf(false, true)) {
            val style = cartoStyle(dark)
            assertTrue(style.contains(if (dark) "/dark_all/" else "/light_all/"))
            assertTrue(style.contains("© OpenStreetMap contributors, © CARTO"))
            assertFalse(style.contains("key="))
            val url = style.substringAfter("\"tiles\":[\"").substringBefore('"')
                .replace("{z}", "3").replace("{x}", "4").replace("{y}", "3")
            val original = Request.Builder().url(url).build()
            val signed = tileRequest(original, "test key+a/b=")
            assertNull(original.url.queryParameter("key"))
            assertEquals(listOf("test key+a/b="), signed.url.queryParameterValues("key"))
            assertEquals("basemaps.cartocdn.com", signed.url.host)
            assertNull(signed.header("Authorization"))
        }
    }

    @Test fun noUnkeyedFallbackOrForwardingToUntrustedUrls() {
        val target = "https://basemaps.cartocdn.com/rastertiles/light_all/2/1/1.png"
        val original = Request.Builder().url(target).build()
        assertThrows(IOException::class.java) { tileRequest(original, null) }
        assertThrows(IOException::class.java) { tileRequest(original, "  ") }
        for (url in listOf(target.replace("https:", "http:"), target.replace(".com/", ".com.invalid/"),
            target.replace(".com/", ".com:10443/"), target.replace("light_all", "other"))) {
            assertThrows(IOException::class.java) { tileRequest(Request.Builder().url(url).build(), "test") }
        }
    }
}
