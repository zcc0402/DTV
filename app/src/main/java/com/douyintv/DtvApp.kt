package com.douyintv

import android.app.Application
import android.webkit.CookieManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.douyintv.api.DouyinApiCore
import com.douyintv.data.DtvPrefs
import com.douyintv.data.WatchHistoryStore
import okhttp3.OkHttpClient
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
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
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
            .crossfade(true)
            .build()
    }

    companion object {
        @Volatile
        lateinit var instance: DtvApp
            private set
    }
}
