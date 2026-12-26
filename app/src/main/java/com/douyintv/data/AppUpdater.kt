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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * BTV-grade in-app OTA updater backed by GitHub Releases (zcc0402/DTV):
 * - Races direct GitHub + domestic mirrors concurrently so checks never block 10s on a dead route.
 * - Probes fastest mirror concurrently before downloading the APK.
 * - Exposes unknown-source permission helper for Android 8+ / Xiaomi HyperOS TV.
 */
object AppUpdater {

    private const val RELEASES_API = "https://api.github.com/repos/zcc0402/DTV/releases/latest"
    private val MIRROR_PREFIXES = listOf(
        "",
        "https://ghfast.top/",
        "https://gh-proxy.com/"
    )

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseNotes: String,
        val apkDownloadUrl: String
    )

    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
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

    private fun parseSemver(raw: String): List<Int> {
        val clean = raw.trim().removePrefix("v").removePrefix("V").substringBefore("-")
        return clean.split(".").map { it.toIntOrNull() ?: 0 }
    }

    /**
     * Concurrently races direct GitHub API and domestic mirrors; returns the first valid JSON.
     */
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
        val remaining = AtomicInteger(MIRROR_PREFIXES.size)
        val jobs = MIRROR_PREFIXES.map { prefix ->
            launch(Dispatchers.IO) {
                val targetUrl = if (prefix.isEmpty()) RELEASES_API else "$prefix$RELEASES_API"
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
     * Concurrently probes all mirror URLs (via HEAD/Range) to rank fastest reachable mirror first,
     * then streams the APK with real-time progress callbacks.
     */
    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        onProgress: (Int) -> Unit
    ): File? = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "DTV-update.apk")

        val rankedUrls = rankDownloadMirrors(downloadUrl)
        for (targetUrl in rankedUrls) {
            val ok = runCatching {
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
                            var lastPct = -1
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                    outFile.length() > 500_000L
                }
            }.getOrDefault(false)
            if (ok) return@withContext outFile
        }
        null
    }

    private suspend fun rankDownloadMirrors(downloadUrl: String): List<String> = coroutineScope {
        val candidates = MIRROR_PREFIXES.map { prefix ->
            if (prefix.isEmpty()) downloadUrl else "$prefix$downloadUrl"
        }
        val probed = candidates.map { url ->
            async(Dispatchers.IO) {
                val start = System.currentTimeMillis()
                val ok = runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .head()
                        .header("User-Agent", "DTV-AndroidTV")
                        .build()
                    probeClient.newCall(req).execute().use { it.isSuccessful }
                }.getOrDefault(false)
                val latency = if (ok) System.currentTimeMillis() - start else Long.MAX_VALUE
                url to latency
            }
        }.awaitAll()
        probed.sortedBy { it.second }.map { it.first }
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
