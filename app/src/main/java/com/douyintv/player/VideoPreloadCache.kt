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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Douyin-grade Media3 SimpleCache preloader:
 * - Preloads the fast-start head (MP4 moov + initial GOP) of N+1 (800 KB), N+2 (512 KB),
 *   and N+3 (512 KB) with 2 concurrent IO workers so rapid vertical zapping hits local disk
 *   in milliseconds.
 * - Uses stable custom cache keys so 302 redirects still hit cache deterministically.
 * - Immediately cancels any writer holding the currently playing item's cache key so ExoPlayer
 *   never blocks waiting on a CacheWriter lock.
 */
@OptIn(UnstableApi::class)
object VideoPreloadCache {

    data class PreloadTarget(
        val cacheKey: String,
        val url: String,
        val bytes: Long
    )

    private const val MAX_CACHE_BYTES = 200L * 1024L * 1024L
    const val PRIMARY_PRELOAD_BYTES = 800_000L
    const val SECONDARY_PRELOAD_BYTES = 512_000L
    private const val ALREADY_CACHED_THRESHOLD = 256_000L

    private val preloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val concurrencyGate = Semaphore(2)
    private val activeWriters = ConcurrentHashMap<String, CacheWriter>()
    private val activeJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    private var simpleCache: SimpleCache? = null

    fun cacheKeyFor(awemeId: String, urlIndex: Int = 0): String = "dtv_${awemeId}_$urlIndex"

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

    /**
     * Releases any active preload lock on [cacheKey] immediately before ExoPlayer starts
     * reading that exact video, preventing SimpleCache span lock stalls.
     */
    fun releaseForPlayback(cacheKey: String) {
        activeWriters.remove(cacheKey)?.let { runCatching { it.cancel() } }
        activeJobs.remove(cacheKey)?.cancel()
    }

    /**
     * Preloads up to 3 upcoming videos (N+1, N+2, N+3) using 2 concurrent workers while
     * keeping any still-relevant in-flight preload alive instead of restarting from 0.
     */
    fun preloadTargets(context: Context, targets: List<PreloadTarget>) {
        val valid = targets
            .filter { it.cacheKey.isNotBlank() && PlaybackPolicy.shouldPreloadVideoUrl(it.url) }
            .distinctBy { it.cacheKey }
            .take(3)
        val desiredKeys = valid.map { it.cacheKey }.toHashSet()

        // Cancel only stale targets outside the new lookahead window
        val staleKeys = activeJobs.keys.filter { it !in desiredKeys }
        for (key in staleKeys) {
            releaseForPlayback(key)
        }

        if (valid.isEmpty()) return
        val appCtx = context.applicationContext

        for (target in valid) {
            if (activeJobs[target.cacheKey]?.isActive == true) continue
            val job = preloadScope.launch {
                concurrencyGate.withPermit {
                    if (!isActive) return@withPermit
                    runCatching {
                        val cache = getOrCreateCache(appCtx)
                        if (cache.isCached(target.cacheKey, 0L, ALREADY_CACHED_THRESHOLD)) {
                            return@runCatching
                        }
                        val cacheDataSource = CacheDataSource.Factory()
                            .setCache(cache)
                            .setUpstreamDataSourceFactory(MediaHeaderFactory.createDataSourceFactory())
                            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                            .createDataSource()

                        val dataSpec = DataSpec.Builder()
                            .setUri(Uri.parse(target.url))
                            .setKey(target.cacheKey)
                            .setPosition(0L)
                            .setLength(target.bytes)
                            .build()

                        val writer = CacheWriter(cacheDataSource, dataSpec, null, null)
                        activeWriters[target.cacheKey] = writer
                        try {
                            writer.cache()
                        } finally {
                            activeWriters.remove(target.cacheKey, writer)
                        }
                    }
                }
            }
            activeJobs[target.cacheKey] = job
            job.invokeOnCompletion { activeJobs.remove(target.cacheKey, job) }
        }
    }

    fun preloadNext(context: Context, url: String) {
        preloadTargets(context, listOf(PreloadTarget(url, url, PRIMARY_PRELOAD_BYTES)))
    }

    fun cancelActivePreload() {
        val keys = activeJobs.keys.toList() + activeWriters.keys.toList()
        for (k in keys.distinct()) {
            releaseForPlayback(k)
        }
    }
}
