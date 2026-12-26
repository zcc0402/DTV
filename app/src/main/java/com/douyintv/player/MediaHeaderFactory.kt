package com.douyintv.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.douyintv.api.DouyinApiCore
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object MediaHeaderFactory {

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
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
