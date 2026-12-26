package com.douyintv.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * BTV-grade in-app OTA updater backed by GitHub Releases (zcc0402/DTV):
 * - Winner-takes-all concurrent mirror racing (zero dead-route waiting).
 * - 4-thread HTTP Range concurrent downloader (RandomAccessFile) with seamless single-stream fallback.
 * - Real-time percent, MB, speed (KB/s or MB/s), and active mirror label callbacks.
 */
object AppUpdater {

    private const val RELEASES_API = "https://api.github.com/repos/zcc0402/DTV/releases/latest"
    private const val RANGE_THREADS = 4
    private const val MIN_VALID_APK_BYTES = 500_000L

    private data class MirrorSpec(val label: String, val prefix: String)

    private val MIRRORS = listOf(
        MirrorSpec("GitHub 直连", ""),
        MirrorSpec("ghfast 加速", "https://ghfast.top/"),
        MirrorSpec("gh-proxy 加速", "https://gh-proxy.com/")
    )

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String
    )

    data class DownloadProgress(
        val percent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val mirrorLabel: String
    )

    private data class ProbedMirror(
        val label: String,
        val url: String,
        val contentLength: Long,
        val supportsRange: Boolean
    )

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun isNewerVersion(remoteVersion: String, currentVersion: String): Boolean {
        val rParts = parseSemver(remoteVersion)
        val cParts = parseSemver(currentVersion)
        val len = maxOf(rParts.size, cParts.size)
        for (i in 0 until len) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    fun formatSpeed(bytesPerSec: Long): String {
        return when {
            bytesPerSec >= 1_048_576L -> String.format("%.1f MB/s", bytesPerSec / 1_048_576.0)
            bytesPerSec >= 1024L -> "${bytesPerSec / 1024L} KB/s"
            else -> "$bytesPerSec B/s"
        }
    }

    fun formatMb(bytes: Long): String {
        return String.format("%.1f MB", bytes / 1_048_576.0)
    }

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        return clean.split(".").map { it.toIntOrNull() ?: 0 }
    }

    suspend fun checkLatestRelease(currentVersion: String): ReleaseInfo? = withContext(Dispatchers.IO) {
        val jsonBody = raceFirstJson(currentVersion) ?: return@withContext null

        val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return@withContext null
        val tag = root.optString("tag_name").trim()
        if (tag.isBlank()) return@withContext null
        val cleanVer = tag.removePrefix("v").removePrefix("V")
        if (!isNewerVersion(cleanVer, currentVersion)) return@withContext null

        val assets = root.optJSONArray("assets")
        var apkUrl = ""
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name").lowercase()
                val dl = a.optString("browser_download_url")
                if (name.endsWith(".apk") && name.contains("release") && dl.startsWith("http")) {
                    apkUrl = dl
                    break
                }
                if (apkUrl.isBlank() && name.endsWith(".apk") && dl.startsWith("http")) {
                    apkUrl = dl
                }
            }
        }
        if (apkUrl.isBlank()) return@withContext null

        ReleaseInfo(
            tagName = tag,
            versionName = cleanVer,
            releaseNotes = root.optString("body").trim().take(480),
            apkDownloadUrl = apkUrl
        )
    }

    private suspend fun raceFirstJson(currentVersion: String): String? = coroutineScope {
        val winner = CompletableDeferred<String?>()
        val remaining = AtomicInteger(MIRRORS.size)
        val jobs = MIRRORS.map { mirror ->
            launch(Dispatchers.IO) {
                val targetUrl = if (mirror.prefix.isEmpty()) RELEASES_API else "${mirror.prefix}$RELEASES_API"
                val candidate = runCatching {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "DTV-AndroidTV/$currentVersion")
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.string()
                    }
                }.getOrNull()
                if (!candidate.isNullOrBlank() && candidate.trimStart().startsWith("{")) {
                    winner.complete(candidate)
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        result
    }

    /**
     * Winner-takes-all mirror race -> 4-thread Range concurrent download -> single-stream fallback.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (DownloadProgress) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "DTV-update.apk")

        val winner = raceFirstDownloadMirror(downloadUrl)
        val orderedCandidates = buildList {
            if (winner != null) add(winner)
            MIRRORS.forEach { m ->
                val u = if (m.prefix.isEmpty()) downloadUrl else "${m.prefix}$downloadUrl"
                if (winner == null || u != winner.url) {
                    add(ProbedMirror(m.label, u, -1L, false))
                }
            }
        }

        for (candidate in orderedCandidates) {
            if (candidate.supportsRange && candidate.contentLength > MIN_VALID_APK_BYTES) {
                val rangeOk = downloadMultiRange(candidate, outFile, onProgress)
                if (rangeOk) return@withContext outFile
            }
            val singleOk = downloadSingleStream(candidate.label, candidate.url, outFile, onProgress)
            if (singleOk) return@withContext outFile
        }
        null
    }

    private suspend fun raceFirstDownloadMirror(downloadUrl: String): ProbedMirror? = coroutineScope {
        val winner = CompletableDeferred<ProbedMirror?>()
        val remaining = AtomicInteger(MIRRORS.size)
        val jobs = MIRRORS.map { mirror ->
            launch(Dispatchers.IO) {
                val targetUrl = if (mirror.prefix.isEmpty()) downloadUrl else "${mirror.prefix}$downloadUrl"
                val probed = runCatching {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("Range", "bytes=0-0")
                        .header("User-Agent", "DTV-AndroidTV")
                        .build()
                    probeClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        val supportsRange = resp.code == 206 ||
                            resp.header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
                        val totalLen = parseTotalLength(resp.header("Content-Range"))
                            ?: resp.header("Content-Length")?.toLongOrNull()
                            ?: -1L
                        ProbedMirror(
                            label = mirror.label,
                            url = targetUrl,
                            contentLength = totalLen,
                            supportsRange = supportsRange && totalLen > MIN_VALID_APK_BYTES
                        )
                    }
                }.getOrNull()

                if (probed != null) {
                    winner.complete(probed)
                } else if (remaining.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }
        }
        val result = winner.await()
        jobs.forEach { it.cancel() }
        result
    }

    private fun parseTotalLength(contentRange: String?): Long? {
        if (contentRange.isNullOrBlank()) return null
        val slash = contentRange.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= contentRange.length) return null
        return contentRange.substring(slash + 1).trim().toLongOrNull()
    }

    private suspend fun downloadMultiRange(
        mirror: ProbedMirror,
        outFile: File,
        onProgress: (DownloadProgress) -> Unit
    ): Boolean = coroutineScope {
        val total = mirror.contentLength
        if (total <= MIN_VALID_APK_BYTES) return@coroutineScope false

        val tmpFile = File(outFile.parentFile, "DTV-update.part")
        runCatching {
            RandomAccessFile(tmpFile, "rw").use { it.setLength(total) }
        }.onFailure { return@coroutineScope false }

        val chunkSize = (total + RANGE_THREADS - 1) / RANGE_THREADS
        val downloaded = AtomicLong(0L)
        val startMs = System.currentTimeMillis()
        val lastReportMs = AtomicLong(0L)

        val partsOk = (0 until RANGE_THREADS).map { idx ->
            val start = idx * chunkSize
            val end = minOf(total - 1, start + chunkSize - 1)
            async(Dispatchers.IO) {
                if (start > end) return@async true
                runCatching {
                    val req = Request.Builder()
                        .url(mirror.url)
                        .header("Range", "bytes=$start-$end")
                        .header("User-Agent", "DTV-AndroidTV")
                        .build()
                    downloadClient.newCall(req).execute().use { resp ->
                        if (resp.code != 206) return@use false
                        val body = resp.body ?: return@use false
                        RandomAccessFile(tmpFile, "rw").use { raf ->
                            raf.seek(start)
                            val buf = ByteArray(32 * 1024)
                            var written = 0L
                            body.byteStream().use { input ->
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    raf.write(buf, 0, read)
                                    written += read
                                    val cur = downloaded.addAndGet(read.toLong())
                                    val now = System.currentTimeMillis()
                                    val prev = lastReportMs.get()
                                    if (now - prev >= 180L && lastReportMs.compareAndSet(prev, now)) {
                                        val elapsedSec = maxOf(0.2, (now - startMs) / 1000.0)
                                        val speed = (cur / elapsedSec).toLong()
                                        val pct = ((cur * 100L) / total).toInt().coerceIn(0, 100)
                                        onProgress(DownloadProgress(pct, cur, total, speed, "${mirror.label} · 4线程"))
                                    }
                                }
                            }
                            written == (end - start + 1)
                        }
                    }
                }.getOrDefault(false)
            }
        }.awaitAll()

        if (partsOk.all { it } && tmpFile.length() == total) {
            if (outFile.exists()) outFile.delete()
            val renamed = tmpFile.renameTo(outFile)
            if (renamed) {
                val elapsedSec = maxOf(0.2, (System.currentTimeMillis() - startMs) / 1000.0)
                onProgress(DownloadProgress(100, total, total, (total / elapsedSec).toLong(), "${mirror.label} · 4线程"))
            }
            renamed
        } else {
            tmpFile.delete()
            false
        }
    }

    private fun downloadSingleStream(
        label: String,
        targetUrl: String,
        outFile: File,
        onProgress: (DownloadProgress) -> Unit
    ): Boolean {
        val startMs = System.currentTimeMillis()
        var lastReportMs = 0L
        return runCatching {
            val req = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "DTV-AndroidTV")
                .build()
            downloadClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body ?: return@use false
                val total = body.contentLength()
                body.byteStream().use { input ->
                    outFile.outputStream().use { output ->
                        val buf = ByteArray(32 * 1024)
                        var downloaded = 0L
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 180L) {
                                lastReportMs = now
                                val elapsedSec = maxOf(0.2, (now - startMs) / 1000.0)
                                val speed = (downloaded / elapsedSec).toLong()
                                val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                                onProgress(DownloadProgress(pct, downloaded, total, speed, label))
                            }
                        }
                    }
                }
                outFile.length() > MIN_VALID_APK_BYTES
            }
        }.getOrDefault(false)
    }

    fun needsInstallPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun installApk(context: Context, apkFile: File): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
