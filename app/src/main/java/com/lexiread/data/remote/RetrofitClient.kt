package com.lexiread.data.remote

import android.content.Context
import com.lexiread.BuildConfig
import com.lexiread.data.remote.api.AnnasArchiveApi
import com.lexiread.data.remote.api.ClaudeApi
import com.lexiread.data.remote.api.DictionaryApi
import com.lexiread.data.remote.api.InternetArchiveApi
import com.lexiread.data.remote.api.MyLibApi
import com.lexiread.data.remote.api.MyLibEapiApi
import com.lexiread.data.remote.api.PgaApi
import com.lexiread.data.remote.api.StandardEbooksApi
import com.lexiread.data.remote.api.GeminiApi
import com.lexiread.data.remote.api.OpenAiChatApi
import com.lexiread.data.remote.api.TranslationApi
import com.lexiread.data.remote.googlebooks.GoogleBooksApi
import com.lexiread.data.remote.gutendex.GutendexApi
import com.lexiread.data.remote.openlibrary.OpenLibraryApi
import com.squareup.moshi.Moshi
import okhttp3.Cache
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.logging.HttpLoggingInterceptor
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.util.concurrent.TimeUnit

object RetrofitClient {

    private const val HTTP_CACHE_BYTES = 10L * 1024 * 1024
    private const val HTTP_CACHE_MAX_AGE_SECONDS = 60 * 60 * 6
    private const val CACHE_DIRECTORY = "http_cache"
    private const val MAX_REDIRECTS = 3

    /**
     * Hard response-size caps for the clients whose callers do not enforce one.
     *
     * Book and page downloads stream through [com.lexiread.core.util.SafeDownloader]
     * or [com.lexiread.core.util.TextEncoding] with their own caps, so they are
     * deliberately left unbounded at the client level. The typed catalogue JSON
     * and the Coil cover fetches had no cap anywhere: a hostile allow-listed host
     * (or mirror) could stream an arbitrarily large body into heap before Moshi
     * decoded it or Coil rejected it.
     */
    private const val MAX_JSON_BYTES = 4L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 10L * 1024 * 1024

    /**
     * Backstop for every catalogue response.
     *
     * The JSON guard keys off `Content-Type`, which a hostile mirror controls: it
     * can answer a typed search with a huge body mislabelled `text/plain` so the
     * JSON cap is skipped and Retrofit's buffering converter reads it all. This
     * ceiling sits above the largest legitimate download (40 MB) so it never
     * interferes with real content, but bounds the spoofed case.
     */
    private const val MAX_CATALOG_RESPONSE_BYTES = 64L * 1024 * 1024

    /**
     * The User-Agent used until a real browser has identified itself.
     *
     * Only a placeholder: the app cannot know the device's browser string
     * before one has run, and a browser check refuses a request that claims
     * to be a browser it is not.
     */
    private const val DEFAULT_BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    private val moshi: Moshi = Moshi.Builder()
        .build()

    @Volatile
    private var httpCache: Cache? = null
    private val cacheLock = Any()

    /**
     * Installs the shared OkHttp disk cache. Call once from
     * [android.app.Application.onCreate] before anything touches a service.
     *
     * The cache needs a directory, and an `object` cannot receive a Context in a
     * constructor, so installation is explicit rather than lazy. Every client
     * below picks the cache up whenever it is first built, which is always after
     * Application.onCreate.
     */
    fun installCache(context: Context) {
        if (httpCache != null) return
        synchronized(cacheLock) {
            if (httpCache == null) {
                httpCache = Cache(
                    File(context.applicationContext.cacheDir, CACHE_DIRECTORY),
                    HTTP_CACHE_BYTES
                )
            }
        }
    }

    /**
     * The catalogues return no `Cache-Control` header, so OkHttp would store
     * nothing and every scroll would re-hit the network. This adds one for small
     * JSON responses only: caching book files as well would blow the 10 MB budget
     * and evict the metadata we actually want to keep.
     */
    private class CatalogCacheInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            val isJson = response.header("Content-Type").orEmpty().contains("json", ignoreCase = true)
            if (request.method != "GET" || !isJson || response.header("Cache-Control") != null) {
                return response
            }
            return response.newBuilder()
                .header("Cache-Control", "public, max-age=$HTTP_CACHE_MAX_AGE_SECONDS")
                .removeHeader("Pragma")
                .build()
        }
    }

    /**
     * Rejects a response whose body exceeds [maxBytes], checking the declared
     * `Content-Length` first and enforcing the limit while the body is read.
     *
     * The streaming half matters: a hostile server can omit `Content-Length`
     * (chunked transfer) and keep sending, so a header-only check would not bound
     * anything. The wrapped source throws as soon as the running total crosses
     * the cap, which closes the connection instead of buffering the whole body.
     *
     * [onlyJson] scopes the guard to JSON responses so it can sit on the shared
     * catalogue client without capping the book/page downloads that share it and
     * carry their own, larger limits.
     */
    private class ResponseSizeLimitInterceptor(
        private val maxBytes: Long,
        private val label: String,
        private val onlyJson: Boolean = false
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            if (onlyJson &&
                !response.header("Content-Type").orEmpty().contains("json", ignoreCase = true)
            ) {
                return response
            }
            val body = response.body ?: return response
            if (body.contentLength() > maxBytes) {
                response.close()
                throw java.io.IOException(tooLarge())
            }
            return response.newBuilder().body(body.bounded(maxBytes, ::tooLarge)).build()
        }

        private fun tooLarge(): String =
            "$label exceeds the ${maxBytes / (1024 * 1024)}MB limit."
    }

    /** Wraps [this] so reading past [maxBytes] fails instead of buffering. */
    private fun ResponseBody.bounded(maxBytes: Long, message: () -> String): ResponseBody {
        val delegate = this
        return object : ResponseBody() {
            override fun contentType() = delegate.contentType()
            override fun contentLength() = delegate.contentLength()
            override fun source(): BufferedSource {
                val counting = object : ForwardingSource(delegate.source()) {
                    private var read = 0L
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n > 0) {
                            read += n
                            if (read > maxBytes) throw java.io.IOException(message())
                        }
                        return n
                    }
                }
                return counting.buffer()
            }
        }
    }

    /**
     * Which allow-list a redirect hop is checked against.
     *
     * There is more than one because the app fetches more than one kind of thing:
     * book files, cover images, and API responses. Reusing the widest list for all
     * three would let an API or image redirect land on a host that is only trusted
     * for book downloads.
     */
    private enum class RedirectPolicy {
        /** Book downloads and catalogue reads: the download + image allow-lists. */
        TRUSTED_HOSTS,

        /** P2-1: API clients (OpenAI/Gemini/...) never reuse the book allow-list. */
        SAME_HOST_ONLY,

        /**
         * Cover images. Mirrors the image allow-list
         * [com.lexiread.core.util.CoverUrls] applies to the entry URL, including
         * hosts registered at runtime, so a redirect cannot land somewhere the
         * entry check would have refused.
         */
        IMAGE_HOSTS
    }

    /**
     * Follows redirects manually so every hop can be re-validated.
     *
     * OkHttp follows redirects on its own, which means [com.lexiread.core.util.UrlValidator]
     * would only ever see the first URL. An open redirect on an allow-listed host
     * would then make the app fetch from an arbitrary host and store the response
     * as a book file. Automatic redirects are therefore disabled on every client
     * and this interceptor re-checks each `Location` before following it.
     */
    private class RedirectGuard(private val policy: RedirectPolicy) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            var request = chain.request()
            var response = chain.proceed(request)
            var hops = 0
            while (response.isRedirect) {
                if (hops >= MAX_REDIRECTS) {
                    response.close()
                    throw java.io.IOException("Too many redirects for ${request.url}")
                }
                val location = response.header("Location")
                val target = location?.let { request.url.resolve(it) }
                if (target == null) {
                    return response
                }
                try {
                    when (policy) {
                        RedirectPolicy.SAME_HOST_ONLY ->
                            com.lexiread.core.util.UrlValidator.requireSameHostRedirect(
                                request.url.toString(),
                                target.toString()
                            )

                        RedirectPolicy.IMAGE_HOSTS -> {
                            val fromHost = request.url.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() }
                            val extra = if (fromHost != null) setOf(fromHost) else emptySet()
                            com.lexiread.core.util.UrlValidator.requireTrustedImageRedirect(
                                request.url.toString(),
                                target.toString(),
                                extra
                            )
                        }

                        RedirectPolicy.TRUSTED_HOSTS -> {
                            val fromHost = request.url.host?.lowercase()?.trimEnd('.')?.takeIf { it.isNotBlank() }
                            val extra = if (fromHost != null) setOf(fromHost) else emptySet()
                            com.lexiread.core.util.UrlValidator.requireTrustedRedirect(
                                request.url.toString(),
                                target.toString(),
                                extra
                            )
                        }
                    }
                } catch (e: Throwable) {
                    // The validator rejected this hop (SecurityException) or a
                    // resolver failed: the 3xx response is still open and this
                    // interceptor is its only owner, so close it before the
                    // exception propagates. Without this the body and its pooled
                    // connection leak on every rejected redirect — cheap and
                    // repeatable during scrolled cover rendering.
                    response.close()
                    throw e
                }
                response.close()
                request = request.newBuilder().url(target).build()
                response = chain.proceed(request)
                hops++
            }
            return response
        }
    }

    private fun OkHttpClient.Builder.applyCache(): OkHttpClient.Builder = apply {
        httpCache?.let { cache(it) }
    }

    /** Disables automatic redirects and installs the guard that re-validates them. */
    private fun OkHttpClient.Builder.applyRedirectGuard(
        policy: RedirectPolicy = RedirectPolicy.TRUSTED_HOSTS
    ): OkHttpClient.Builder = apply {
        followRedirects(false)
        followSslRedirects(false)
        addInterceptor(RedirectGuard(policy))
    }

    /** P2-1: API traffic follows same-host redirects only, never the book allow-list. */
    private fun OkHttpClient.Builder.applyApiRedirectGuard(): OkHttpClient.Builder =
        applyRedirectGuard(RedirectPolicy.SAME_HOST_ONLY)

    /** Key-masking debug logger shared by the catalogue and API clients. */
    private fun sanitizedLogging(): HttpLoggingInterceptor =
        HttpLoggingInterceptor { message ->
            var sanitized = message.replace(Regex("(?i)(key=)[^&\\s]+"), "$1[REDACTED]")
            sanitized = sanitized.replace(Regex("(?i)([?&]q=)[^&\\s]+"), "$1[REDACTED]")
            sanitized = sanitized.replace(Regex("(?i)(langpair=)[^&\\s]+"), "$1[REDACTED]")
            // Latent-header guard: BASIC never logs headers today, but a future
            // HEADERS/BODY bump must not leak Bearer / API keys.
            sanitized = sanitized.replace(Regex("(?i)(Authorization:\\s*Bearer\\s+)\\S+"), "$1[REDACTED]")
            sanitized = sanitized.replace(Regex("(?i)(x-(goog-)?api-key:\\s*)\\S+"), "$1[REDACTED]")
            sanitized = sanitized.replace(Regex("(?i)(anthropic-version[^\\n]*\\n[^\\n]*x-api-key:\\s*)\\S+"), "$1[REDACTED]")
            if (BuildConfig.DEBUG) {
                android.util.Log.d("RetrofitClient", sanitized)
            }
        }.apply {
            level = if (BuildConfig.DEBUG) HttpLoggingInterceptor.Level.BASIC else HttpLoggingInterceptor.Level.NONE
        }

    /**
     * The User-Agent the browser-checked sources are asked with.
     *
     * A browser check fingerprints the client that passed it, and the
     * clearance it hands out belongs to that browser. Anna's Archive sits
     * behind such a check, so the retry has to present the same User-Agent
     * the WebView presented — the device's own, not a hardcoded desktop
     * string, which would not match the fingerprint that earned the cookie.
     */
    @Volatile
    private var browserUserAgent: String = DEFAULT_BROWSER_USER_AGENT

    /**
     * Records the User-Agent of the browser that cleared a check.
     *
     * A blank value is ignored: the fallback stays in place until a real
     * browser has identified itself.
     */
    fun setBrowserUserAgent(userAgent: String) {
        if (userAgent.isNotBlank()) browserUserAgent = userAgent
    }

    /** Catalogue reads: cached, so a repeated query or a back-navigation is instant. */
    private val catalogOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .cookieJar(appCookieJar)
            .addInterceptor(CatalogCacheInterceptor())
            .addInterceptor(sanitizedLogging())
            .addInterceptor(
                ResponseSizeLimitInterceptor(MAX_CATALOG_RESPONSE_BYTES, "Catalogue response")
            )
            .addInterceptor(
                ResponseSizeLimitInterceptor(
                    MAX_JSON_BYTES,
                    "Catalogue JSON response",
                    onlyJson = true
                )
            )
            .applyCache()
            .applyRedirectGuard()
            .build()
    }

    /**
     * Anna's Archive, on a client of its own.
     *
     * It shares [catalogOkHttpClient] — same cookie jar, same cache, same
     * redirect guard — and only adds the User-Agent the browser check saw.
     */
    private val annasArchiveOkHttpClient: OkHttpClient by lazy {
        catalogOkHttpClient.newBuilder()
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", browserUserAgent)
                        .build()
                )
            }
            .build()
    }

    // Primary API Client (REST APIs), logging only in debug builds
    private val apiOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .addInterceptor(sanitizedLogging())
            .applyApiRedirectGuard()
            .build()
    }

    /**
     * Cover images, fetched by Coil.
     *
     * [com.lexiread.core.util.CoverUrls] allow-lists the URL before it reaches
     * Coil, but that only covers the URL the caller supplied: the request itself
     * can be answered with a redirect, and Coil's default client would follow it
     * wherever it points. This client carries the same per-hop guard the
     * catalogue clients use, so every `Location` is re-checked against the image
     * allow-list before it is followed.
     *
     * The shared HTTP cache is deliberately not attached. Image hosts do send
     * cache headers, so caching covers here would fill the 10 MB budget the
     * catalogue JSON needs; Coil keeps its own disk cache.
     */
    val imageOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .addInterceptor(ResponseSizeLimitInterceptor(MAX_IMAGE_BYTES, "Cover image"))
            .applyRedirectGuard(RedirectPolicy.IMAGE_HOSTS)
            .build()
    }

    /**
     * Shared in-memory cookies for catalogue clients.
     *
     * Z-Library answers file downloads with a Cloudflare JS challenge (503)
     * that plain HTTP can never pass. The app lets a WebView pass it once
     * (real browser engine), then [syncWebViewCookies] copies the resulting
     * cookies here so later downloads ride the cleared session.
     */
    private val appCookieJar = CatalogCookieJar()

    internal class CatalogCookieJar(
        private val nowMillis: () -> Long = System::currentTimeMillis
    ) : CookieJar {
        private val store = mutableMapOf<String, MutableList<Cookie>>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val merged = mergeCookies(store[url.host].orEmpty(), cookies, nowMillis())
            if (merged.isEmpty()) store.remove(url.host)
            else store[url.host] = merged.toMutableList()
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val cookies = store[url.host] ?: return emptyList()
            val now = nowMillis()
            cookies.removeAll { it.expiresAt <= now }
            if (cookies.isEmpty()) store.remove(url.host)
            return cookies.filter { it.matches(url) }
        }
    }

    /**
     * Merges freshly received cookies over the ones already stored.
     *
     * **The fresh value has to win.** The previous form was
     * `(stored + fresh).distinctBy { it.name }`, and `distinctBy` keeps the
     * *first* occurrence — so every `Set-Cookie` that refreshed a name already
     * in the jar was silently dropped and the stale value lived until the
     * process died. That broke the one flow this jar exists for: after the user
     * re-passes a browser check, [syncWebViewCookies] hands over a new
     * `cf_clearance`/`ddg_last_challenge`, the old (expired) one won, the retry
     * got 503 again, and the dialog reopened in a loop. A rotated session cookie
     * froze the same way.
     *
     * Identity is `(name, path)`, not `name` alone: a server may legitimately
     * hold the same cookie name at `/` and at `/search`, and collapsing them
     * lost whichever path was written second.
     */
    internal fun mergeCookies(
        stored: List<Cookie>,
        fresh: List<Cookie>,
        nowMillis: Long = System.currentTimeMillis()
    ): List<Cookie> =
        // Apply replacements before expiry so a deletion also removes the old value.
        (fresh + stored).distinctBy { it.name to it.path }.filter { it.expiresAt > nowMillis }

    /**
     * Copies cookies a WebView earned (e.g. after passing a browser
     * challenge) into [appCookieJar] so OkHttp sends them too.
     */
    fun syncWebViewCookies(url: String) {
        val httpUrl = url.toHttpUrlOrNull() ?: return
        val header = runCatching {
            android.webkit.CookieManager.getInstance().getCookie(url)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val cookies = header.split(';').mapNotNull { pair ->
            val name = pair.substringBefore('=').trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val value = pair.substringAfter('=', "").trim()
            Cookie.Builder().name(name).value(value).hostOnlyDomain(httpUrl.host).secure().httpOnly().path("/").build()
        }
        if (cookies.isNotEmpty()) appCookieJar.saveFromResponse(httpUrl, cookies)
    }

    private fun <T> buildService(baseUrl: String, client: OkHttpClient, service: Class<T>, moshi: Boolean = true): T {
        val builder = Retrofit.Builder().baseUrl(baseUrl).client(client)
        if (moshi) builder.addConverterFactory(MoshiConverterFactory.create(this.moshi))
        return builder.build().create(service)
    }

    // --- Book catalogues ---

    val gutendexApi: GutendexApi by lazy {
        buildService("https://gutendex.com/", catalogOkHttpClient, GutendexApi::class.java)
    }

    val openLibraryApi: OpenLibraryApi by lazy {
        buildService("https://openlibrary.org/", catalogOkHttpClient, OpenLibraryApi::class.java)
    }

    val googleBooksApi: GoogleBooksApi by lazy {
        buildService("https://www.googleapis.com/", catalogOkHttpClient, GoogleBooksApi::class.java)
    }

    val standardEbooksApi: StandardEbooksApi by lazy {
        buildService("https://standardebooks.org/", catalogOkHttpClient, StandardEbooksApi::class.java, moshi = false)
    }

    val internetArchiveApi: InternetArchiveApi by lazy {
        buildService("https://archive.org/", catalogOkHttpClient, InternetArchiveApi::class.java)
    }

    val pgaApi: PgaApi by lazy {
        buildService("https://gutenberg.net.au/", catalogOkHttpClient, PgaApi::class.java, moshi = false)
    }

    /**
     * Scraped HTML, so no converter: the raw body goes straight to Jsoup. The
     * base URL only anchors relative links and is never requested directly.
     */
    val myLibApi: MyLibApi by lazy {
        buildService(
            "https://${com.lexiread.data.source.MyLibConfig.DEFAULT_HOST}/",
            catalogOkHttpClient,
            MyLibApi::class.java,
            moshi = false
        )
    }

    /**
     * EAPI search client. The base URL is only an anchor: every call passes
     * its full mirror URL, so failover across mirrors keeps working.
     */
    val myLibEapiApi: MyLibEapiApi by lazy {
        buildService("https://z-library.ec/", catalogOkHttpClient, MyLibEapiApi::class.java)
    }

    /**
     * Anna's Archive. Scraped HTML, so no converter: the raw body goes straight
     * to Jsoup. Shares [catalogOkHttpClient] on purpose — that is the client
     * carrying `appCookieJar`, so the clearance cookie the WebView earns
     * during a challenge is sent on the retry.
     */
    val annasArchiveApi: AnnasArchiveApi by lazy {
        buildService(
            "https://${com.lexiread.data.source.AnnasArchiveConfig.DEFAULT_HOST}/",
            annasArchiveOkHttpClient,
            AnnasArchiveApi::class.java,
            moshi = false
        )
    }

    val dictionaryApi: DictionaryApi by lazy {
        buildService("https://api.dictionaryapi.dev/", apiOkHttpClient, DictionaryApi::class.java)
    }

    val translationApi: TranslationApi by lazy {
        buildService("https://api.mymemory.translated.net/", apiOkHttpClient, TranslationApi::class.java)
    }

    val geminiApi: GeminiApi by lazy {
        buildService("https://generativelanguage.googleapis.com/", apiOkHttpClient, GeminiApi::class.java)
    }

    val openAiApi: OpenAiChatApi by lazy {
        buildService("https://api.openai.com/", apiOkHttpClient, OpenAiChatApi::class.java)
    }

    val deepSeekApi: OpenAiChatApi by lazy {
        buildService("https://api.deepseek.com/", apiOkHttpClient, OpenAiChatApi::class.java)
    }

    val claudeApi: ClaudeApi by lazy {
        buildService("https://api.anthropic.com/", apiOkHttpClient, ClaudeApi::class.java)
    }
}

