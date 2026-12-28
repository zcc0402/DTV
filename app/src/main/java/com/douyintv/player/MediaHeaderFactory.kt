package com.douyintv.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.douyintv.api.DouyinApiCore
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object MediaHeaderFactory {

    private val sharedPool = ConnectionPool(10, 5, TimeUnit.MINUTES)

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val headers = DouyinApiCore.mediaHeaders()
                val reqBuilder = chain.request().newBuilder()
                headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                chain.proceed(reqBuilder.build())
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
                val cookie = DouyinApiCore.currentCookie("https://live.douyin.com")
                val reqBuilder = chain.request().newBuilder()
                    .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
                    .header("Referer", "https://live.douyin.com/")
                    .header("Origin", "https://live.douyin.com")
                    .header("Cache-Control", "no-cache, no-store")
                    .header("Pragma", "no-cache")
                if (cookie.isNotBlank()) {
                    reqBuilder.header("Cookie", cookie)
                }
                chain.proceed(reqBuilder.build())
            }
            .build()
    }

    @OptIn(UnstableApi::class)
    fun createDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(okHttpClient)
    }

    @OptIn(UnstableApi::class)
    fun createLiveDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(liveOkHttpClient)
    }
}
