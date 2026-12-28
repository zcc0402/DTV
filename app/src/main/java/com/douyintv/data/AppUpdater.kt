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
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Mature TV OTA updater (BTV 4-thread Range chunking + silent background pre-download):
 * 1. Version-tagged APK cache (`DTV-v<ver>.apk`) with instant `getReadyApk()` verification so
 *    background pre-downloads install in 0 seconds with zero waiting.
 * 2. Parallel 64 KB Range race across domestic mirrors + GitHub: the first mirror delivering
 *    valid `206 Partial Content` + APK ZIP magic ("PK\x03\x04") + total length wins immediately
 *    and keeps its 64 KB head (zero wasted bytes).
 * 3. Remaining bytes are downloaded in 4 concurrent Range chunks written directly via
 *    RandomAccessFile; if any single chunk stalls or errors, only that chunk fails over to
 *    another healthy mirror without losing the rest of the download.
 * 4. Automatic single-stream fallback when Range is unavailable.
 */
object AppUpdater {

    private const val RELEASES_API = "https://api.github.com/repos/zcc0402/DTV/releases/latest"
    private const val MIN_VALID_APK_BYTES = 500_000L
    private const val PROBE_CHUNK_BYTES = 64 * 1024
    private const val CHUNK_THREADS = 4
    private const val RACE_SAMPLE_BYTES = 128 * 1024
    private const val STALL_CHECK_AFTER_MS = 2_500L
    private const val MIN_ACCEPTABLE_SPEED_BPS = 200L * 1024L

    private data class MirrorSpec(val label: String, val prefix: String)

    private data class RangeProbeHit(
        val mirror: MirrorSpec,
        val totalBytes: Long,
        val firstChunk: ByteArray,
        val firstChunkLength: Int
    )

    private val MIRRORS = listOf(
        MirrorSpec("v6.gh-proxy", "https://v6.gh-proxy.com/"),
        MirrorSpec("gh-proxy.org", "https://gh-proxy.org/"),
        MirrorSpec("ghfast 加速", "https://ghfast.top/"),
        MirrorSpec("ghproxy.net", "https://ghproxy.net/"),
        MirrorSpec("git.yylx 加速", "https://git.yylx.win/"),
        MirrorSpec("gh-proxy 加速", "https://gh-proxy.com/"),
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

    private val sharedPool = ConnectionPool(16, 2, TimeUnit.MINUTES)

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedPool)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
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

    fun getReadyApk(context: Context, versionName: String): File? {
        val apk = targetApkFile(context, versionName)
        if (!apk.isFile || apk.length() < MIN_VALID_APK_BYTES) return null
        val head = ByteArray(4)
        val read = runCatching { apk.inputStream().use { it.read(head) } }.getOrDefault(0)
        return if (isValidApkMagic(head, read)) apk else null
    }

    private fun targetApkFile(context: Context, versionName: String): File {
        val safeVer = versionName.replace(Regex("[^0-9A-Za-z._-]"), "_")
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        return File(dir, "DTV-v$safeVer.apk")
    }

    private fun cleanupOldApks(dir: File, keepName: String) {
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name != keepName && (f.name.endsWith(".apk") || f.name.endsWith(".part"))) {
                runCatching { f.delete() }
            }
        }
    }

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        return clean.split(".").map { it.toIntOrNull() ?: 0 }
    }

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return -1L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return -1L
        return header.substring(slash + 1).trim().toLongOrNull() ?: -1L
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
            releaseNotes = root.optString("body").trim().take(520),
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

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (DownloadProgress) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        getReadyApk(context, release.versionName)?.let { ready ->
            onProgress(DownloadProgress(100, ready.length(), ready.length(), 0L, "本地已就绪"))
            return@withContext ready
        }

        val outFile = targetApkFile(context, release.versionName)
        val dir = outFile.parentFile ?: File(context.cacheDir, "updates").apply { mkdirs() }
        val tmpFile = File(dir, "${outFile.name}.part")

        // Stage 1: Parallel 64 KB Range race -> 4-thread concurrent chunked download
        val probeHit = raceRangeProbe(release.apkDownloadUrl)
        if (probeHit != null && probeHit.totalBytes >= MIN_VALID_APK_BYTES) {
            val ok = downloadChunked(probeHit, release.apkDownloadUrl, tmpFile, onProgress)
            if (ok && verifyAndFinalize(tmpFile, outFile, probeHit.totalBytes)) {
                cleanupOldApks(dir, outFile.name)
                return@withContext outFile
            }
            runCatching { tmpFile.delete() }
        }

        // Stage 2: Single-stream direct race fallback
        var candidates = MIRRORS.toList()
        var round = 0
        while (candidates.isNotEmpty() && round < 3) {
            round++
            val enforceStallGuard = (round < 3 && candidates.size > 1)
            when (val outcome = raceDirectDownload(candidates, release.apkDownloadUrl, outFile, enforceStallGuard, onProgress)) {
                StreamRaceOutcome.Success -> {
                    cleanupOldApks(dir, outFile.name)
                    return@withContext outFile
                }
                is StreamRaceOutcome.Stalled -> {
                    candidates = candidates.filterNot { it.label == outcome.mirrorLabel }
                }
                StreamRaceOutcome.Failed -> break
            }
        }
        null
    }

    private suspend fun raceRangeProbe(downloadUrl: String): RangeProbeHit? = coroutineScope {
        val winner = CompletableDeferred<RangeProbeHit?>()
        val remaining = AtomicInteger(MIRRORS.size)
        val activeCalls = CopyOnWriteArrayList<Call>()

        val jobs = MIRRORS.map { mirror ->
            launch(Dispatchers.IO) {
                val targetUrl = if (mirror.prefix.isEmpty()) downloadUrl else "${mirror.prefix}$downloadUrl"
                val hit = runCatching {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", "DTV-AndroidTV")
                        .header("Range", "bytes=0-${PROBE_CHUNK_BYTES - 1}")
                        .build()
                    val call = probeClient.newCall(req)
                    activeCalls.add(call)
                    call.execute().use { resp ->
                        if (resp.code != 206) return@use null
                        val total = parseTotalFromContentRange(resp.header("Content-Range"))
                        if (total < MIN_VALID_APK_BYTES) return@use null
                        val body = resp.body ?: return@use null
                        val buf = ByteArray(PROBE_CHUNK_BYTES)
                        val read = readAtLeast(body.byteStream(), buf, PROBE_CHUNK_BYTES)
                        if (read < PROBE_CHUNK_BYTES || !isValidApkMagic(buf, read)) return@use null
                        RangeProbeHit(mirror, total, buf, read)
                    }
                }.getOrNull()

                if (hit != null) {
                    if (winner.complete(hit)) {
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

    private suspend fun downloadChunked(
        hit: RangeProbeHit,
        downloadUrl: String,
        tmpFile: File,
        onProgress: (DownloadProgress) -> Unit
    ): Boolean = coroutineScope {
        val totalBytes = hit.totalBytes
        runCatching {
            if (tmpFile.exists()) tmpFile.delete()
            RandomAccessFile(tmpFile, "rw").use { raf ->
                raf.setLength(totalBytes)
                raf.seek(0L)
                raf.write(hit.firstChunk, 0, hit.firstChunkLength)
            }
        }.onFailure { return@coroutineScope false }

        val downloaded = AtomicLong(hit.firstChunkLength.toLong())
        val startMs = System.currentTimeMillis()
        val lastReportMs = AtomicLong(0L)

        fun reportProgress(label: String, force: Boolean = false) {
            val now = System.currentTimeMillis()
            val prev = lastReportMs.get()
            if (!force && now - prev < 150L) return
            if (!force && !lastReportMs.compareAndSet(prev, now)) return
            val done = downloaded.get().coerceAtMost(totalBytes)
            val elapsedSec = maxOf(0.15, (now - startMs) / 1000.0)
            val speed = (done / elapsedSec).toLong()
            val pct = ((done * 100L) / totalBytes).toInt().coerceIn(1, if (force) 100 else 99)
            onProgress(DownloadProgress(pct, done, totalBytes, speed, label))
        }

        reportProgress("${hit.mirror.label} · 4线程", force = false)

        val remainingStart = hit.firstChunkLength.toLong()
        val remainingLen = totalBytes - remainingStart
        val chunkSize = (remainingLen + CHUNK_THREADS - 1) / CHUNK_THREADS

        // Order mirrors with the proven winner first, followed by other mirrors for per-chunk failover
        val orderedMirrors = listOf(hit.mirror) + MIRRORS.filterNot { it.label == hit.mirror.label }

        val tasks = (0 until CHUNK_THREADS).mapNotNull { idx ->
            val start = remainingStart + idx * chunkSize
            if (start >= totalBytes) return@mapNotNull null
            val end = minOf(totalBytes - 1, start + chunkSize - 1)
            async(Dispatchers.IO) {
                downloadSingleRangeChunk(
                    tmpFile = tmpFile,
                    downloadUrl = downloadUrl,
                    orderedMirrors = orderedMirrors,
                    startByte = start,
                    endByte = end,
                    onBytes = { delta, label ->
                        downloaded.addAndGet(delta)
                        reportProgress("$label · 4线程")
                    }
                )
            }
        }

        val allOk = tasks.awaitAll().all { it }
        if (allOk) {
            reportProgress("${hit.mirror.label} · 4线程", force = true)
        }
        allOk
    }

    private fun downloadSingleRangeChunk(
        tmpFile: File,
        downloadUrl: String,
        orderedMirrors: List<MirrorSpec>,
        startByte: Long,
        endByte: Long,
        onBytes: (Long, String) -> Unit
    ): Boolean {
        val expectedLen = endByte - startByte + 1
        var writtenInChunk = 0L
        for (mirror in orderedMirrors) {
            val reqStart = startByte + writtenInChunk
            if (reqStart > endByte) return true
            val targetUrl = if (mirror.prefix.isEmpty()) downloadUrl else "${mirror.prefix}$downloadUrl"
            val ok = runCatching {
                val req = Request.Builder()
                    .url(targetUrl)
                    .header("User-Agent", "DTV-AndroidTV")
                    .header("Range", "bytes=$reqStart-$endByte")
                    .build()
                downloadClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206) return@use false
                    val input = resp.body?.byteStream() ?: return@use false
                    RandomAccessFile(tmpFile, "rw").use { raf ->
                        raf.seek(reqStart)
                        val buf = ByteArray(32 * 1024)
                        while (writtenInChunk < expectedLen) {
                            val toRead = minOf(buf.size.toLong(), expectedLen - writtenInChunk).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) break
                            raf.write(buf, 0, n)
                            writtenInChunk += n
                            onBytes(n.toLong(), mirror.label)
                        }
                    }
                    writtenInChunk == expectedLen
                }
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    private fun verifyAndFinalize(tmpFile: File, outFile: File, expectedSize: Long): Boolean {
        if (!tmpFile.isFile || tmpFile.length() < MIN_VALID_APK_BYTES) return false
        if (expectedSize > 0L && tmpFile.length() != expectedSize) return false
        val head = ByteArray(4)
        val read = runCatching { tmpFile.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (!isValidApkMagic(head, read)) return false
        if (outFile.exists()) outFile.delete()
        return tmpFile.renameTo(outFile)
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
                        val firstChunk = ByteArray(RACE_SAMPLE_BYTES)
                        val firstRead = readAtLeast(input, firstChunk, RACE_SAMPLE_BYTES)
                        if (firstRead < 4 || !isValidApkMagic(firstChunk, firstRead)) {
                            return@use
                        }

                        if (!winnerClaimed.compareAndSet(false, true)) {
                            return@use
                        }
                        claimedByMe = true
                        activeCalls.forEach { other ->
                            if (other !== call) runCatching { other.cancel() }
                        }

                        val tmpFile = File(outFile.parentFile, "${outFile.name}.part")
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

                        if (verifyAndFinalize(tmpFile, outFile, contentLength)) {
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
