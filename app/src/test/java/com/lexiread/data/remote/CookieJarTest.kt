package com.lexiread.data.remote

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared cookie jar is what makes a passed browser check usable over plain
 * HTTP: the WebView earns `cf_clearance` / `ddg_last_challenge`, the cookie is
 * copied in, and the retry rides the cleared session.
 *
 * Regression: the jar merged as `(stored + fresh).distinctBy { it.name }`, and
 * `distinctBy` keeps the *first* — so every refreshed value was discarded and
 * the stale one survived for the life of the process. Re-passing an expired
 * check then synced a dead cookie, the retry got 503 again, and the dialog
 * reopened in a loop.
 */
class CookieJarTest {

    private fun cookie(
        name: String,
        value: String,
        path: String = "/",
        host: String = "annas-archive.gl",
        expiresAt: Long = Long.MAX_VALUE
    ): Cookie = Cookie.Builder()
        .name(name)
        .value(value)
        .hostOnlyDomain(host)
        .path(path)
        .expiresAt(expiresAt)
        .build()

    @Test
    fun `a refreshed cookie replaces the stored value`() {
        val stored = listOf(cookie("cf_clearance", "expired-token"))
        val fresh = listOf(cookie("cf_clearance", "fresh-token"))

        val merged = RetrofitClient.mergeCookies(stored, fresh)

        assertEquals(1, merged.size)
        assertEquals(
            "the new clearance must win, otherwise the retry re-sends the dead one",
            "fresh-token",
            merged.single().value
        )
    }

    @Test
    fun `unrelated stored cookies survive a refresh`() {
        val stored = listOf(cookie("cf_clearance", "old"), cookie("session", "s1"))
        val fresh = listOf(cookie("cf_clearance", "new"))

        val merged = RetrofitClient.mergeCookies(stored, fresh)

        assertEquals(2, merged.size)
        assertEquals("new", merged.first { it.name == "cf_clearance" }.value)
        assertEquals("s1", merged.first { it.name == "session" }.value)
    }

    @Test
    fun `the same name on two paths is kept twice`() {
        val stored = listOf(cookie("pref", "root", path = "/"))
        val fresh = listOf(cookie("pref", "search", path = "/search"))

        val merged = RetrofitClient.mergeCookies(stored, fresh)

        assertEquals("path is part of a cookie's identity, not just its name", 2, merged.size)
        assertNotEquals(
            merged.first { it.path == "/" }.value,
            merged.first { it.path == "/search" }.value
        )
    }

    @Test
    fun `a deletion removes the matching cookie from the next request`() {
        val jar = RetrofitClient.CatalogCookieJar()
        val url = "https://annas-archive.gl/search".toHttpUrl()
        val scoped = cookie("session", "scoped", path = "/search")
        jar.saveFromResponse(url, listOf(cookie("session", "live"), scoped))
        val deletion = requireNotNull(Cookie.parse(url, "session=; Max-Age=0; Path=/"))

        jar.saveFromResponse(url, listOf(deletion))

        assertEquals(listOf(scoped), jar.loadForRequest(url))
    }

    @Test
    fun `a cookie expiring between requests is removed without another response`() {
        var now = 1000L
        val jar = RetrofitClient.CatalogCookieJar { now }
        val url = "https://annas-archive.gl/".toHttpUrl()
        val session = cookie("session", "live", expiresAt = 2000L)
        jar.saveFromResponse(url, listOf(session))
        assertEquals(listOf(session), jar.loadForRequest(url))

        now = 2000L
        assertTrue(jar.loadForRequest(url).isEmpty())
    }
}
