package com.douyintv.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.douyintv.api.DouyinApiCore
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * First-principles media transport & adaptive CDN host ranking:
 * - Never sends `www.douyin.com` Cookies to static video CDN edges (`douyinvod.com`, `zjcdn.com`,
 *   `bytegoofy.com`, etc.), preventing CDN edge cache bypass and WAF origin-pull stalls.
 * - Tracks real-time per-host success/stall scores so slow ISP CDN edges are automatically
 *   demoted behind fast edges on every subsequent video.
 */
object MediaHeaderFactory {

    private val sharedPool = ConnectionPool(12, 5, TimeUnit.MINUTES)
    private val hostScores = ConcurrentHashMap<String, Int>()

    private fun attachDouyinMediaHeaders(req: okhttp3.Request): okhttp3.Request {
        val host = req.url.host.lowercase()
        val builder = req.newBuilder()
            .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
            .header("Referer", "https://www.douyin.com/")
            .header("Accept", "*/*")
        // Only attach session cookies to Douyin API/redirect domains, NEVER to static video CDN edges
        if (host == "douyin.com" || host.endsWith(".douyin.com")) {
            val cookie = DouyinApiCore.currentCookie("https://www.douyin.com")
            if (cookie.isNotBlank()) {
                builder.header("Cookie", cookie)
            }
        } else {
            builder.removeHeader("Cookie")
        }
        return builder.build()
    }

    val playbackOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                chain.proceed(attachDouyinMediaHeaders(chain.request()))
            }
            .build()
    }

    /**
     * Separate OkHttpClient sharing the same ConnectionPool so background preloads can be
     * immediately cancelled by tag without ever touching active ExoPlayer playback calls.
     */
    val preloadOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                chain.proceed(attachDouyinMediaHeaders(chain.request()))
            }
            .build()
    }

    private val liveOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val host = chain.request().url.host.lowercase()
                val reqBuilder = chain.request().newBuilder()
                    .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
                    .header("Referer", "https://live.douyin.com/")
                    .header("Origin", "https://live.douyin.com")
                    .header("Cache-Control", "no-cache, no-store")
                    .header("Pragma", "no-cache")
                if (host.endsWith("douyin.com")) {
                    val cookie = DouyinApiCore.currentCookie("https://live.douyin.com")
                    if (cookie.isNotBlank()) {
                        reqBuilder.header("Cookie", cookie)
                    }
                }
                chain.proceed(reqBuilder.build())
            }
            .build()
    }

    fun reportHostFast(url: String) {
        val host = extractHost(url) ?: return
        hostScores.compute(host) { _, prev -> ((prev ?: 0) + 2).coerceAtMost(20) }
    }

    fun reportHostSlowOrFailed(url: String) {
        val host = extractHost(url) ?: return
        hostScores.compute(host) { _, prev -> ((prev ?: 0) - 5).coerceAtLeast(-30) }
    }

    fun rankUrlsByHostSpeed(urls: List<String>): List<String> {
        if (urls.size <= 1 || hostScores.isEmpty()) return urls
        return urls.sortedByDescending { u ->
            val host = extractHost(u)
            if (host != null) hostScores[host] ?: 0 else 0
        }
    }

    private fun extractHost(url: String): String? {
        return runCatching { Uri.parse(url).host?.lowercase()?.takeIf { it.isNotBlank() } }.getOrNull()
    }

    @OptIn(UnstableApi::class)
    fun createDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(playbackOkHttpClient)
    }

    @OptIn(UnstableApi::class)
    fun createPreloadDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(preloadOkHttpClient)
    }

    @OptIn(UnstableApi::class)
    fun createLiveDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(liveOkHttpClient)
    }
}
