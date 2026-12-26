package com.douyintv.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * Media3 SimpleCache-backed preloader that warms the first ~1.5 MB (2-3s) of the next
 * short video in the feed so Up/Down zapping feels instantaneous with zero black-screen stutter.
 */
@OptIn(UnstableApi::class)
object VideoPreloadCache {

    private const val MAX_CACHE_BYTES = 200L * 1024L * 1024L
    private const val PRELOAD_BYTES = 1_500_000L
    private const val ALREADY_CACHED_THRESHOLD = 256_000L

    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var simpleCache: SimpleCache? = null

    @Volatile
    private var currentJob: Job? = null

    @Volatile
    private var activeWriter: CacheWriter? = null

    @Synchronized
    private fun getOrCreateCache(context: Context): SimpleCache {
        simpleCache?.let { return it }
        val cacheDir = File(context.applicationContext.cacheDir, "dtv_media_cache")
        val evictor = LeastRecentlyUsedCacheEvictor(MAX_CACHE_BYTES)
        val dbProvider = StandaloneDatabaseProvider(context.applicationContext)
        return SimpleCache(cacheDir, evictor, dbProvider).also { simpleCache = it }
    }

    fun createCacheDataSourceFactory(context: Context): DataSource.Factory {
        val cache = getOrCreateCache(context)
        val upstream = MediaHeaderFactory.createDataSourceFactory()
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun preloadNext(context: Context, url: String) {
        if (!PlaybackPolicy.shouldPreloadVideoUrl(url)) return
        cancelActivePreload()

        val appCtx = context.applicationContext
        currentJob = preloadScope.launch {
            runCatching {
                val cache = getOrCreateCache(appCtx)
                if (cache.isCached(url, 0L, ALREADY_CACHED_THRESHOLD)) {
                    return@runCatching
                }
                val cacheDataSource = CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(MediaHeaderFactory.createDataSourceFactory())
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource()

                val dataSpec = DataSpec.Builder()
                    .setUri(Uri.parse(url))
                    .setPosition(0L)
                    .setLength(PRELOAD_BYTES)
                    .build()

                val writer = CacheWriter(cacheDataSource, dataSpec, null, null)
                activeWriter = writer
                writer.cache()
            }
        }
    }

    fun cancelActivePreload() {
        runCatching { activeWriter?.cancel() }
        activeWriter = null
        currentJob?.cancel()
        currentJob = null
    }
}
