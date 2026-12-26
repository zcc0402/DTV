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

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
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

    @OptIn(UnstableApi::class)
    fun createDataSourceFactory(): DataSource.Factory {
        return OkHttpDataSource.Factory(okHttpClient)
    }
}
