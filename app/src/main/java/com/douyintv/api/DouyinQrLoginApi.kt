package com.douyintv.api

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.CookieManager
import com.douyintv.data.LanSearchServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * 3-Tier Native TV QR Login flow for Douyin:
 * Tier 1: WebView-context fetch to sso.douyin.com/get_qrcode/ (carries live ttwid/WAF cookies).
 * Tier 2: OkHttp direct fetch with merged WebView cookies.
 * Tier 3: Official Douyin DOM login modal QR image/canvas capture (100% immune to API WAF HTML).
 */
object DouyinQrLoginApi {

    private const val SERVICE_URL = "https://www.douyin.com"

    enum class QrMode {
        API_POLL,
        COOKIE_WATCH
    }

    data class QrSession(
        val token: String,
        val bitmap: Bitmap,
        val mode: QrMode = QrMode.API_POLL
    )

    sealed class PollResult {
        data object Waiting : PollResult()
        data object Scanned : PollResult()
        data object Expired : PollResult()
        data class Confirmed(val redirectUrl: String) : PollResult()
        data class Error(val message: String) : PollResult()
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    suspend fun requestQrCode(): QrSession? = withContext(Dispatchers.IO) {
        val svc = URLEncoder.encode(SERVICE_URL, StandardCharsets.UTF_8.name())
        val url = "https://sso.douyin.com/get_qrcode/?service=$svc&need_logo=false&aid=6383&account_sdk_source=sso&is_vcd=1&language=zh"

        // Tier 1: Execute fetch inside the warm WebView so ByteDance ttwid/WAF cookies are attached
        val webBody = DouyinApiCore.fetchRawUrl(url)
        parseQrResponse(webBody)?.let { return@withContext it }

        // Tier 2: Direct OkHttp with merged sso.douyin.com + www.douyin.com cookies
        val directBody = directGetWithCookies(url)
        parseQrResponse(directBody)?.let { return@withContext it }

        // Tier 3: Open Douyin's own login modal in the hidden WebView and capture its official QR image
        val domDataUrl = DouyinApiCore.extractDomQrDataUrl()
        val domBmp = decodeImagePayload(domDataUrl)
        if (domBmp != null) {
            return@withContext QrSession(
                token = "",
                bitmap = domBmp,
                mode = QrMode.COOKIE_WATCH
            )
        }

        null
    }

    suspend fun pollStatus(session: QrSession): PollResult = withContext(Dispatchers.IO) {
        if (session.mode == QrMode.COOKIE_WATCH || session.token.isBlank()) {
            return@withContext if (DouyinApiCore.isLoggedIn()) {
                DouyinApiCore.closeDomLoginModal()
                PollResult.Confirmed(SERVICE_URL)
            } else {
                PollResult.Waiting
            }
        }

        val svc = URLEncoder.encode(SERVICE_URL, StandardCharsets.UTF_8.name())
        val tk = URLEncoder.encode(session.token, StandardCharsets.UTF_8.name())
        val url = "https://sso.douyin.com/check_qrconnect/?token=$tk&service=$svc&aid=6383&account_sdk_source=sso"

        val body = DouyinApiCore.fetchRawUrl(url)?.takeIf { it.trimStart().startsWith("{") }
            ?: directGetWithCookies(url)
            ?: return@withContext PollResult.Waiting

        runCatching {
            val json = JSONObject(body)
            val data = json.optJSONObject("data") ?: return@runCatching PollResult.Waiting
            when (data.optString("status")) {
                "1" -> PollResult.Waiting
                "2" -> PollResult.Scanned
                "3" -> {
                    val redirect = data.optString("redirect_url")
                    if (redirect.startsWith("http")) {
                        finalizeRedirectCookies(redirect)
                    }
                    PollResult.Confirmed(redirect)
                }
                "4", "5" -> PollResult.Expired
                else -> PollResult.Waiting
            }
        }.getOrElse { PollResult.Waiting }
    }

    internal fun parseQrResponse(rawBody: String?): QrSession? {
        if (rawBody.isNullOrBlank()) return null
        val trimmed = rawBody.trimStart()
        if (!trimmed.startsWith("{")) return null
        return runCatching {
            val json = JSONObject(trimmed)
            val data = json.optJSONObject("data") ?: return@runCatching null
            val token = data.optString("token")
            if (token.isBlank()) return@runCatching null

            val qrIndexUrl = data.optString("qrcode_index_url")
            val qrB64 = data.optString("qrcode")
            val bmp = when {
                qrIndexUrl.startsWith("http") -> LanSearchServer.generateQrBitmap(qrIndexUrl, 320)
                qrB64.isNotBlank() -> decodeImagePayload(qrB64)
                else -> null
            } ?: return@runCatching null

            QrSession(token = token, bitmap = bmp, mode = QrMode.API_POLL)
        }.getOrNull()
    }

    internal fun decodeImagePayload(raw: String?): Bitmap? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            return runCatching {
                val req = Request.Builder()
                    .url(cleaned)
                    .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
                    .header("Referer", "$SERVICE_URL/")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val bytes = resp.body?.bytes() ?: return@use null
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                }
            }.getOrNull()
        }
        val b64 = if (cleaned.contains(",")) cleaned.substringAfter(",") else cleaned
        return runCatching {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun directGetWithCookies(url: String): String? {
        val cookie = mergedCookies()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
            .header("Referer", "$SERVICE_URL/")
            .header("Origin", SERVICE_URL)
            .header("Accept", "application/json, text/plain, */*")
            .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                syncSetCookies("https://sso.douyin.com", resp.headers("Set-Cookie"))
                resp.body?.string()
            }
        }.getOrNull()
    }

    private fun mergedCookies(): String {
        return runCatching {
            val cm = CookieManager.getInstance()
            val c1 = cm.getCookie("https://sso.douyin.com").orEmpty()
            val c2 = cm.getCookie(SERVICE_URL).orEmpty()
            listOf(c1, c2).filter { it.isNotBlank() }.joinToString("; ")
        }.getOrNull().orEmpty()
    }

    private fun finalizeRedirectCookies(redirectUrl: String) {
        var currentUrl = redirectUrl
        repeat(5) {
            val cookie = runCatching {
                CookieManager.getInstance().getCookie(currentUrl)
            }.getOrNull().orEmpty()
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
                .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                .build()
            val nextUrl = runCatching {
                client.newCall(req).execute().use { resp ->
                    syncSetCookies(currentUrl, resp.headers("Set-Cookie"))
                    syncSetCookies(SERVICE_URL, resp.headers("Set-Cookie"))
                    resp.header("Location")
                }
            }.getOrNull()
            if (nextUrl.isNullOrBlank() || !nextUrl.startsWith("http")) return
            currentUrl = nextUrl
        }
    }

    private fun syncSetCookies(url: String, cookies: List<String>) {
        if (cookies.isEmpty()) return
        runCatching {
            val cm = CookieManager.getInstance()
            cookies.forEach { c -> cm.setCookie(url, c) }
            cm.flush()
        }
    }
}
