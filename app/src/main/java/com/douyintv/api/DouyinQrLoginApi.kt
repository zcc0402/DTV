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
 * Native TV QR Login flow for Douyin SSO so users never need to navigate PC web login modals
 * with a TV remote. Fetches QR code directly via OkHttp and syncs resulting session cookies
 * into Android's CookieManager.
 */
object DouyinQrLoginApi {

    private const val SERVICE_URL = "https://www.douyin.com"

    data class QrSession(
        val token: String,
        val bitmap: Bitmap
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
        val url = "https://sso.douyin.com/get_qrcode/?service=$svc&need_logo=false&aid=6383&account_sdk_source=sso&language=zh"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
            .header("Referer", "https://www.douyin.com/")
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                syncSetCookies("https://sso.douyin.com", resp.headers("Set-Cookie"))
                val json = JSONObject(resp.body?.string().orEmpty())
                val data = json.optJSONObject("data") ?: return@use null
                val token = data.optString("token")
                if (token.isBlank()) return@use null

                val qrIndexUrl = data.optString("qrcode_index_url")
                val qrB64 = data.optString("qrcode")
                val bmp = when {
                    qrIndexUrl.startsWith("http") -> LanSearchServer.generateQrBitmap(qrIndexUrl, 320)
                    qrB64.isNotBlank() -> {
                        val bytes = Base64.decode(qrB64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                    else -> null
                } ?: return@use null

                QrSession(token = token, bitmap = bmp)
            }
        }.getOrNull()
    }

    suspend fun pollStatus(token: String): PollResult = withContext(Dispatchers.IO) {
        val svc = URLEncoder.encode(SERVICE_URL, StandardCharsets.UTF_8.name())
        val tk = URLEncoder.encode(token, StandardCharsets.UTF_8.name())
        val url = "https://sso.douyin.com/check_qrconnect/?token=$tk&service=$svc&aid=6383&account_sdk_source=sso"
        val cookie = runCatching {
            CookieManager.getInstance().getCookie("https://sso.douyin.com")
        }.getOrNull().orEmpty()

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
            .header("Referer", "https://www.douyin.com/")
            .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
            .build()

        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use PollResult.Waiting
                syncSetCookies("https://sso.douyin.com", resp.headers("Set-Cookie"))
                val json = JSONObject(resp.body?.string().orEmpty())
                val data = json.optJSONObject("data") ?: return@use PollResult.Waiting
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
            }
        }.getOrElse { PollResult.Error(it.message.orEmpty()) }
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
