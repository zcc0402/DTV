package com.douyintv.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fast-start shared-pool OTA updater backed by GitHub Releases (zcc0402/DTV):
 * - Zero double-probe delay: launches direct APK GET streams across domestic mirrors + GitHub
 *   simultaneously on a shared ConnectionPool.
 * - First mirror delivering valid APK magic bytes ("PK\x03\x04") claims the winner lock,
 *   immediately cancels all slower calls so full TV bandwidth goes to the winner, and streams
 *   straight to disk.
 * - Includes a low-speed stall guard (< 40 KB/s after 3.5s) that automatically fails over to
 *   remaining mirrors instead of crawling on a congested proxy.
 */
object AppUpdater {

    private const val RELEASES_API = "https://api.github.com/repos/zcc0402/DTV/releases/latest"
    private const val MIN_VALID_APK_BYTES = 500_000L
    private const val STALL_CHECK_AFTER_MS = 3_500L
    private const val MIN_ACCEPTABLE_SPEED_BPS = 40L * 1024L

    private data class MirrorSpec(val label: String, val prefix: String)

    private val MIRRORS = listOf(
        MirrorSpec("ghfast 加速", "https://ghfast.top/"),
        MirrorSpec("gh-proxy 加速", "https://gh-proxy.com/"),
        MirrorSpec("gh-proxy.org", "https://gh-proxy.org/"),
        MirrorSpec("ghproxy.net", "https://ghproxy.net/"),
        MirrorSpec("mirror.ghproxy", "https://mirror.ghproxy.com/"),
        MirrorSpec("GitHub 直连", "")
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

    private sealed class StreamRaceOutcome {
        data object Success : StreamRaceOutcome()
        data class Stalled(val mirrorLabel: String) : StreamRaceOutcome()
        data object Failed : StreamRaceOutcome()
    }

    private val sharedPool = ConnectionPool(10, 2, TimeUnit.MINUTES)

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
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

    fun isValidApkMagic(header: ByteArray, length: Int): Boolean {
        return length >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()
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
        val activeCalls = CopyOnWriteArrayList<Call>()
        val jobs = MIRRORS.map { mirror ->
            launch(Dispatchers.IO) {
                val targetUrl = if (mirror.prefix.isEmpty()) RELEASES_API else "${mirror.prefix}$RELEASES_API"
                val candidate = runCatching {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("Accept", "application/vnd.github+json")
                        .header("User-Agent", "DTV-AndroidTV/$currentVersion")
                        .build()
                    val call = probeClient.newCall(req)
                    activeCalls.add(call)
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.string()
                    }
                }.getOrNull()
                if (!candidate.isNullOrBlank() && candidate.trimStart().startsWith("{")) {
                    if (winner.complete(candidate)) {
                        activeCalls.forEach { runCatching { it.cancel() } }
                    }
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
     * Zero-probe direct-stream race:
     * Round 1 races all mirrors with stall protection; if the first winner stalls (< 40 KB/s),
     * Round 2 immediately races the remaining mirrors without stall cutoff so download completes.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (DownloadProgress) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "DTV-update.apk")

        var candidates = MIRRORS.toList()
        var round = 0
        while (candidates.isNotEmpty() && round < 2) {
            round++
            val enforceStallGuard = (round == 1 && candidates.size > 1)
            when (val outcome = raceDirectDownload(candidates, downloadUrl, outFile, enforceStallGuard, onProgress)) {
                StreamRaceOutcome.Success -> return@withContext outFile
                is StreamRaceOutcome.Stalled -> {
                    candidates = candidates.filterNot { it.label == outcome.mirrorLabel }
                }
                StreamRaceOutcome.Failed -> break
            }
        }
        null
    }

    private suspend fun raceDirectDownload(
        mirrors: List<MirrorSpec>,
        downloadUrl: String,
        outFile: File,
        enforceStallGuard: Boolean,
        onProgress: (DownloadProgress) -> Unit
    ): StreamRaceOutcome = coroutineScope {
        val winnerClaimed = AtomicBoolean(false)
        val remaining = AtomicInteger(mirrors.size)
        val resultDeferred = CompletableDeferred<StreamRaceOutcome>()
        val activeCalls = CopyOnWriteArrayList<Call>()

        val jobs = mirrors.map { mirror ->
            launch(Dispatchers.IO) {
                val targetUrl = if (mirror.prefix.isEmpty()) downloadUrl else "${mirror.prefix}$downloadUrl"
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "DTV-AndroidTV")
                    .header("Accept", "application/vnd.android.package-archive, application/octet-stream, */*")
                    .build()
                val call = downloadClient.newCall(req)
                activeCalls.add(call)

                var claimedByMe = false
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val body = resp.body ?: return@use
                        val contentLength = body.contentLength()
                        if (contentLength in 1L until MIN_VALID_APK_BYTES) return@use

                        val input = body.byteStream()
                        val firstChunk = ByteArray(32 * 1024)
                        val firstRead = readAtLeast(input, firstChunk, 4)
                        if (firstRead < 4 || !isValidApkMagic(firstChunk, firstRead)) {
                            return@use
                        }

                        if (!winnerClaimed.compareAndSet(false, true)) {
                            return@use
                        }
                        claimedByMe = true
                        // Immediately cancel all other mirrors so this winning stream gets 100% bandwidth
                        activeCalls.forEach { other ->
                            if (other !== call) runCatching { other.cancel() }
                        }

                        val tmpFile = File(outFile.parentFile, "DTV-update.part")
                        val startMs = System.currentTimeMillis()
                        var lastReportMs = 0L
                        var downloaded = 0L
                        var stalled = false

                        tmpFile.outputStream().use { output ->
                            output.write(firstChunk, 0, firstRead)
                            downloaded += firstRead
                            val initPct = if (contentLength > 0L) {
                                ((downloaded * 100L) / contentLength).toInt().coerceIn(1, 99)
                            } else 1
                            onProgress(DownloadProgress(initPct, downloaded, contentLength, downloaded * 4L, mirror.label))

                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                val elapsedMs = now - startMs
                                if (enforceStallGuard && elapsedMs >= STALL_CHECK_AFTER_MS) {
                                    val avgBps = (downloaded * 1000L) / elapsedMs.coerceAtLeast(1L)
                                    if (avgBps < MIN_ACCEPTABLE_SPEED_BPS) {
                                        stalled = true
                                        break
                                    }
                                }
                                if (now - lastReportMs >= 160L) {
                                    lastReportMs = now
                                    val elapsedSec = maxOf(0.15, elapsedMs / 1000.0)
                                    val speed = (downloaded / elapsedSec).toLong()
                                    val pct = if (contentLength > 0L) {
                                        ((downloaded * 100L) / contentLength).toInt().coerceIn(1, 99)
                                    } else 0
                                    onProgress(DownloadProgress(pct, downloaded, contentLength, speed, mirror.label))
                                }
                            }
                        }

                        if (stalled) {
                            tmpFile.delete()
                            resultDeferred.complete(StreamRaceOutcome.Stalled(mirror.label))
                            return@use
                        }

                        val sizeMatches = contentLength <= 0L || downloaded == contentLength
                        if (sizeMatches && tmpFile.length() >= MIN_VALID_APK_BYTES) {
                            if (outFile.exists()) outFile.delete()
                            if (tmpFile.renameTo(outFile)) {
                                val elapsedSec = maxOf(0.15, (System.currentTimeMillis() - startMs) / 1000.0)
                                onProgress(
                                    DownloadProgress(
                                        percent = 100,
                                        downloadedBytes = downloaded,
                                        totalBytes = downloaded,
                                        speedBytesPerSec = (downloaded / elapsedSec).toLong(),
                                        mirrorLabel = mirror.label
                                    )
                                )
                                resultDeferred.complete(StreamRaceOutcome.Success)
                                return@use
                            }
                        }
                        tmpFile.delete()
                        resultDeferred.complete(StreamRaceOutcome.Stalled(mirror.label))
                    }
                } catch (_: Throwable) {
                    if (claimedByMe && !resultDeferred.isCompleted) {
                        resultDeferred.complete(StreamRaceOutcome.Stalled(mirror.label))
                    }
                } finally {
                    if (!claimedByMe && remaining.decrementAndGet() == 0 && !winnerClaimed.get()) {
                        resultDeferred.complete(StreamRaceOutcome.Failed)
                    }
                }
            }
        }

        val outcome = resultDeferred.await()
        activeCalls.forEach { runCatching { it.cancel() } }
        jobs.forEach { it.cancel() }
        outcome
    }

    private fun readAtLeast(input: java.io.InputStream, buf: ByteArray, minBytes: Int): Int {
        var total = 0
        while (total < minBytes) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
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
