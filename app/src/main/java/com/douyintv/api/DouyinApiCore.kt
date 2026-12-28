package com.douyintv.api

import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Core transport bridge for Douyin Web API calls.
 * Caches CookieManager IPC lookups in memory for 15s so rapid ExoPlayer video/segment
 * requests never stall on Chromium's main cookie lock.
 */
object DouyinApiCore {

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"

    private const val BASE_URL = "https://www.douyin.com"
    private const val LIVE_BASE_URL = "https://live.douyin.com"
    private const val COOKIE_CACHE_TTL_MS = 15_000L

    @Volatile
    private var engine: DouyinWebEngine? = null

    @Volatile
    private var cachedMainCookie: String = ""

    @Volatile
    private var cachedMainCookieAtMs: Long = 0L

    @Volatile
    private var cachedLiveCookie: String = ""

    @Volatile
    private var cachedLiveCookieAtMs: Long = 0L

    private val directClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun attachEngine(webEngine: DouyinWebEngine) {
        engine = webEngine
    }

    fun detachEngine(webEngine: DouyinWebEngine) {
        if (engine === webEngine) {
            engine = null
        }
    }

    fun invalidateCookieCache() {
        cachedMainCookieAtMs = 0L
        cachedLiveCookieAtMs = 0L
    }

    fun isEngineReady(): Boolean = engine?.isEngineReady == true

    fun isLoggedIn(): Boolean = engine?.checkLoginCookie() == true

    fun currentCookie(domainUrl: String = BASE_URL): String {
        val now = System.currentTimeMillis()
        val isLive = domainUrl.contains("live.douyin.com")
        if (isLive && now - cachedLiveCookieAtMs < COOKIE_CACHE_TTL_MS && cachedLiveCookieAtMs > 0L) {
            return cachedLiveCookie
        }
        if (!isLive && now - cachedMainCookieAtMs < COOKIE_CACHE_TTL_MS && cachedMainCookieAtMs > 0L) {
            return cachedMainCookie
        }
        val fresh = runCatching {
            val cm = CookieManager.getInstance()
            val primary = cm.getCookie(domainUrl).orEmpty()
            if (primary.isNotBlank()) primary else cm.getCookie(BASE_URL).orEmpty()
        }.getOrNull().orEmpty()
        if (isLive) {
            cachedLiveCookie = fresh
            cachedLiveCookieAtMs = now
        } else {
            cachedMainCookie = fresh
            cachedMainCookieAtMs = now
        }
        return fresh
    }

    fun mediaHeaders(): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = DESKTOP_USER_AGENT
        headers["Referer"] = "$BASE_URL/"
        val cookie = currentCookie(BASE_URL)
        if (cookie.isNotBlank()) {
            headers["Cookie"] = cookie
        }
        return headers
    }

    suspend fun fetchRawUrl(fullUrl: String, timeoutMs: Long = 10_000L): String? {
        val eng = waitForEngine() ?: return null
        return eng.executeFetch(fullUrl, method = "GET", timeoutMs = timeoutMs)
    }

    suspend fun extractDomQrDataUrl(timeoutMs: Long = 6_000L): String? {
        val eng = waitForEngine() ?: return null
        return eng.extractDomQrDataUrl(timeoutMs = timeoutMs)
    }

    fun closeDomLoginModal() {
        engine?.closeDomLoginModal()
    }

    suspend fun get(path: String, params: Map<String, String> = emptyMap()): String? {
        val eng = waitForEngine() ?: return null
        val fullUrl = buildUrl(BASE_URL, path, defaultWebParams() + params)
        return eng.executeFetch(fullUrl, method = "GET")
    }

    /**
     * Direct OkHttp GET for live.douyin.com endpoints to avoid WebView cross-origin CORS blocks.
     */
    suspend fun directGetLive(path: String, params: Map<String, String> = emptyMap()): String? =
        withContext(Dispatchers.IO) {
            val fullUrl = buildUrl(LIVE_BASE_URL, path, defaultWebParams() + params)
            val cookie = currentCookie(LIVE_BASE_URL)
            val req = Request.Builder()
                .url(fullUrl)
                .header("User-Agent", DESKTOP_USER_AGENT)
                .header("Referer", "$LIVE_BASE_URL/")
                .header("Accept", "application/json, text/plain, */*")
                .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                .build()
            runCatching {
                directClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.string() else null
                }
            }.getOrNull()
        }

    suspend fun post(
        path: String,
        queryParams: Map<String, String> = emptyMap(),
        formParams: Map<String, String> = emptyMap()
    ): String? {
        val eng = waitForEngine() ?: return null
        val fullUrl = buildUrl(BASE_URL, path, defaultWebParams() + queryParams)
        val body = formParams.entries.joinToString("&") { (k, v) ->
            "${encode(k)}=${encode(v)}"
        }
        return eng.executeFetch(fullUrl, method = "POST", body = body)
    }

    private suspend fun waitForEngine(): DouyinWebEngine? {
        repeat(30) {
            val eng = engine
            if (eng != null && eng.isEngineReady) return eng
            delay(200L)
        }
        return engine
    }

    private fun defaultWebParams(): Map<String, String> = mapOf(
        "device_platform" to "webapp",
        "aid" to "6383",
        "channel" to "channel_pc_web",
        "pc_client_type" to "1",
        "version_code" to "190500",
        "version_name" to "19.5.0",
        "cookie_enabled" to "true",
        "screen_width" to "1920",
        "screen_height" to "1080",
        "browser_language" to "zh-CN",
        "browser_platform" to "Win32",
        "browser_name" to "Chrome",
        "browser_version" to "128.0.0.0",
        "browser_online" to "true"
    )

    private fun buildUrl(base: String, path: String, params: Map<String, String>): String {
        val query = params.entries.joinToString("&") { (k, v) ->
            "${encode(k)}=${encode(v)}"
        }
        return if (path.contains("?")) "$base$path&$query" else "$base$path?$query"
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
