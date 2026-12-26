package com.douyintv.data

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight local LAN HTTP server so users can scan a QR code on the TV Search screen
 * to type Chinese search keywords OR paste a Douyin share link from their phone to play on Xiaomi TV.
 */
class LanSearchServer(
    private val onKeywordReceived: (String) -> Unit,
    private val onLinkPushed: (String) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var workerThread: Thread? = null

    var boundPort: Int = 0
        private set

    fun start(): String? {
        if (running.getAndSet(true)) return buildUrl()
        val socket = openPort() ?: run {
            running.set(false)
            return null
        }
        serverSocket = socket
        boundPort = socket.localPort

        workerThread = Thread({
            while (running.get()) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching { handleClient(client) }
                runCatching { client.close() }
            }
        }, "DtvLanSearchServer").apply {
            isDaemon = true
            start()
        }
        return buildUrl()
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerThread = null
    }

    private fun openPort(): ServerSocket? {
        for (port in 18080..18090) {
            val s = runCatching { ServerSocket(port) }.getOrNull()
            if (s != null) return s
        }
        return runCatching { ServerSocket(0) }.getOrNull()
    }

    private fun handleClient(socket: java.net.Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val path = parts[1]

        // Drain headers
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
        }

        val responseHtml = when {
            path.startsWith("/push?") -> {
                val rawParam = path.substringAfter("url=", "").substringBefore("&")
                val decoded = URLDecoder.decode(rawParam, StandardCharsets.UTF_8.name()).trim()
                val extracted = DouyinLinkParser.extractDouyinUrl(decoded)
                if (extracted != null) {
                    onLinkPushed(extracted)
                    buildHtmlPage("已推送抖音链接到电视播放：$extracted")
                } else {
                    buildHtmlPage("未识别到有效抖音链接，请粘贴包含 douyin.com 的分享口令")
                }
            }
            path.startsWith("/search?") -> {
                val queryPart = path.substringAfter("q=", "").substringBefore("&")
                val keyword = URLDecoder.decode(queryPart, StandardCharsets.UTF_8.name()).trim()
                val extracted = DouyinLinkParser.extractDouyinUrl(keyword)
                when {
                    extracted != null -> {
                        onLinkPushed(extracted)
                        buildHtmlPage("识别为抖音链接，已推送到电视播放：$extracted")
                    }
                    keyword.isNotBlank() -> {
                        onKeywordReceived(keyword)
                        buildHtmlPage("已发送搜索词到电视：$keyword")
                    }
                    else -> buildHtmlPage("")
                }
            }
            else -> buildHtmlPage("")
        }

        val bytes = responseHtml.toByteArray(StandardCharsets.UTF_8)
        val writer = OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8)
        writer.write("HTTP/1.1 200 OK\r\n")
        writer.write("Content-Type: text/html; charset=UTF-8\r\n")
        writer.write("Content-Length: ${bytes.size}\r\n")
        writer.write("Connection: close\r\n\r\n")
        writer.write(responseHtml)
        writer.flush()
    }

    private fun buildUrl(): String? {
        val ip = findLocalIpv4() ?: return null
        return "http://$ip:$boundPort/"
    }

    private fun buildHtmlPage(statusMessage: String): String {
        val safeMsg = statusMessage
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val statusBlock = if (safeMsg.isNotBlank()) {
            "<p class='ok'>$safeMsg</p>"
        } else {
            ""
        }
        return """
            <!doctype html>
            <html lang="zh-CN">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>DTV 电视远程搜片与推链</title>
            <style>
            body{background:#000;color:#fff;font-family:-apple-system,sans-serif;padding:24px 18px;margin:0}
            h2{font-weight:600;font-size:20px;margin:0 0 18px}
            .card{background:#1c1c1e;border:1px solid #2c2c2e;border-radius:16px;padding:16px;margin-bottom:16px}
            .label{font-size:13px;color:#8e8e93;margin-bottom:10px}
            form{display:flex;gap:10px}
            input{flex:1;padding:13px 14px;border-radius:12px;border:1px solid #3a3a3c;background:#000;color:#fff;font-size:15px}
            button{padding:13px 18px;border-radius:12px;border:none;background:#fff;color:#000;font-weight:600;font-size:15px;white-space:nowrap}
            .ok{margin:14px 0 0;color:#30d158;font-size:14px;word-break:break-all}
            </style>
            </head>
            <body>
            <h2>DTV 手机遥控输入</h2>
            <div class="card">
              <div class="label">1. 输入关键词到电视搜索</div>
              <form action="/search" method="get">
                <input name="q" placeholder="输入视频、图文或博主名" autofocus required>
                <button type="submit">搜索</button>
              </form>
            </div>
            <div class="card">
              <div class="label">2. 粘贴手机抖音分享口令 / 链接直接播</div>
              <form action="/push" method="get">
                <input name="url" placeholder="粘贴 v.douyin.com 分享口令或链接" required>
                <button type="submit">推到电视</button>
              </form>
            </div>
            $statusBlock
            </body>
            </html>
        """.trimIndent()
    }

    companion object {
        fun findLocalIpv4(): String? {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
                null
            }.getOrNull()
        }

        fun generateQrBitmap(content: String, sizePx: Int = 260): Bitmap? {
            return runCatching {
                val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
                val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
                for (x in 0 until sizePx) {
                    for (y in 0 until sizePx) {
                        bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                    }
                }
                bmp
            }.getOrNull()
        }
    }
}
