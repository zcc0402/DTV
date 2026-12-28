package com.douyintv

import android.app.Application
import android.webkit.CookieManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.douyintv.api.DouyinApiCore
import com.douyintv.data.DtvPrefs
import com.douyintv.data.WatchHistoryStore
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class DtvApp : Application(), ImageLoaderFactory {

    lateinit var prefs: DtvPrefs
        private set

    lateinit var historyStore: WatchHistoryStore
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = DtvPrefs(this)
        historyStore = WatchHistoryStore(this)
    }

    override fun newImageLoader(): ImageLoader {
        val okHttp = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 3, TimeUnit.MINUTES))
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val cookie = runCatching {
                    CookieManager.getInstance().getCookie("https://www.douyin.com")
                }.getOrNull().orEmpty()
                val reqBuilder = chain.request().newBuilder()
                    .header("User-Agent", DouyinApiCore.DESKTOP_USER_AGENT)
                    .header("Referer", "https://www.douyin.com/")
                if (cookie.isNotBlank()) {
                    reqBuilder.header("Cookie", cookie)
                }
                chain.proceed(reqBuilder.build())
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(okHttp)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(File(cacheDir, "dtv_image_cache"))
                    .maxSizeBytes(80L * 1024L * 1024L)
                    .build()
            }
            .crossfade(150)
            .build()
    }

    companion object {
        @Volatile
        lateinit var instance: DtvApp
            private set
    }
}
