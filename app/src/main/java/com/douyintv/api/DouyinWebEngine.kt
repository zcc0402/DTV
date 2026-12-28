package com.douyintv.api

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import java.io.ByteArrayInputStream
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-Layer Hybrid Engine:
 * Runs a WebView on https://www.douyin.com underneath the native UI.
 * - Freezes background HTML5 video/animations during native playback so ExoPlayer gets full
 *   MT9653 GPU & hardware decoder bandwidth.
 * - Hooks both XHR and fetch for passive feed capture + uses relative same-origin URLs so
 *   ByteDance's bdms/acrawler signer attaches fresh a_bogus/msToken after login.
 */
class DouyinWebEngine(
    private val webView: WebView,
    private val onReadyChanged: (Boolean) -> Unit,
    private val onPassiveFeedCaptured: (String, String) -> Unit,
    private val onCaptchaDetected: () -> Unit,
    private val onLoginStateChanged: (Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reqSeq = AtomicLong(1L)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<String>>()

    @Volatile
    var isEngineReady: Boolean = false
        private set

    @Volatile
    var isWebFallbackMode: Boolean = false
        private set

    @SuppressLint("SetJavaScriptEnabled")
    fun initialize() {
        runCatching {
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = true
            userAgentString = DouyinApiCore.DESKTOP_USER_AGENT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(JsBridge(), "DtvBridge")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString().orEmpty()
                return !(url.startsWith("https://") || url.startsWith("http://"))
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (!isWebFallbackMode) {
                    val rawUrl = request?.url?.toString().orEmpty().lowercase()
                    if (isBackgroundVideoTraffic(rawUrl)) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            204,
                            "No Content",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0))
                        )
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectBridgeScript()
                if (url != null && url.contains("douyin.com")) {
                    val wasReady = isEngineReady
                    isEngineReady = true
                    if (!wasReady) {
                        onReadyChanged(true)
                    }
                }
                checkLoginCookie()
            }
        }

        webView.loadUrl("https://www.douyin.com/")
    }

    fun setFallbackMode(enabled: Boolean, targetUrl: String? = null) {
        isWebFallbackMode = enabled
        mainHandler.post {
            webView.settings.mediaPlaybackRequiresUserGesture = !enabled
            if (enabled) {
                webView.onResume()
                if (!targetUrl.isNullOrBlank() && webView.url != targetUrl) {
                    webView.loadUrl(targetUrl)
                }
                webView.requestFocus()
            } else {
                freezeBackgroundMedia()
            }
        }
    }

    /**
     * Reloads the underlying Douyin page with the newly authenticated cookies.
     * Resets [isEngineReady] immediately so callers wait for the fresh page & JS bridge
     * instead of firing XHR into an unloading document.
     */
    fun reloadForSession() {
        DouyinApiCore.invalidateCookieCache()
        isEngineReady = false
        onReadyChanged(false)
        val staleKeys = pending.keys.toList()
        for (key in staleKeys) {
            pending.remove(key)?.complete("")
        }
        mainHandler.post {
            webView.stopLoading()
            webView.loadUrl("https://www.douyin.com/")
        }
    }

    /**
     * Strips and pauses all background HTML5 <video>/<audio> decoders so WebView never competes
     * with native Media3 ExoPlayer on Xiaomi TV's hardware decoder pipeline.
     */
    private fun isBackgroundVideoTraffic(lowerUrl: String): Boolean {
        if (lowerUrl.isEmpty()) return false
        if (lowerUrl.contains("douyinvod.com") ||
            lowerUrl.contains("zjcdn.com") ||
            lowerUrl.contains("/aweme/v1/play/")
        ) {
            return true
        }
        val pathOnly = lowerUrl.substringBefore('?')
        return pathOnly.endsWith(".mp4") ||
            pathOnly.endsWith(".m4s") ||
            pathOnly.endsWith(".m3u8") ||
            pathOnly.endsWith(".flv") ||
            pathOnly.endsWith(".ts")
    }

    fun freezeBackgroundMedia() {
        mainHandler.post {
            if (!isWebFallbackMode) {
                webView.evaluateJavascript(FREEZE_BACKGROUND_MEDIA_JS, null)
            }
        }
    }

    fun dispatchVirtualClick(x: Float, y: Float) {
        mainHandler.post {
            val downTime = SystemClock.uptimeMillis()
            val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
            val upEvent = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, x, y, 0)
            webView.dispatchTouchEvent(downEvent)
            webView.dispatchTouchEvent(upEvent)
            downEvent.recycle()
            upEvent.recycle()
        }
    }

    fun scrollWebBy(dx: Int, dy: Int) {
        mainHandler.post {
            webView.evaluateJavascript("window.scrollBy($dx, $dy);", null)
        }
    }

    suspend fun executeFetch(
        url: String,
        method: String = "GET",
        body: String? = null,
        timeoutMs: Long = 10_000L
    ): String? {
        val id = "req_${reqSeq.getAndIncrement()}"
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred

        val payload = JSONObject().apply {
            put("id", id)
            put("url", url)
            put("method", method)
            if (body != null) put("body", body)
        }.toString()

        mainHandler.post {
            val js = """
                (function() {
                    if (!window.__dtvFetch) {
                        $BRIDGE_BOOTSTRAP_JS
                    }
                    if (window.__dtvFetch) {
                        window.__dtvFetch(${JSONObject.quote(payload)});
                    } else if (window.DtvBridge) {
                        window.DtvBridge.onFetchError(${JSONObject.quote(id)}, 'bridge_missing');
                    }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return result?.takeIf { it.isNotBlank() }
    }

    suspend fun extractDomQrDataUrl(timeoutMs: Long = 6_000L): String? {
        val id = "qr_${reqSeq.getAndIncrement()}"
        val deferred = CompletableDeferred<String>()
        pending[id] = deferred

        mainHandler.post {
            val js = """
                (function() {
                    var reqId = ${JSONObject.quote(id)};
                    function finish(val) {
                        if (window.DtvBridge) window.DtvBridge.onFetchResult(reqId, val || '');
                    }
                    function findQrSrc() {
                        var imgs = document.querySelectorAll('img');
                        for (var i = 0; i < imgs.length; i++) {
                            var img = imgs[i];
                            var src = img.getAttribute('src') || '';
                            var alt = (img.getAttribute('alt') || '').toLowerCase();
                            var cls = (img.className || '').toLowerCase();
                            var w = img.naturalWidth || img.width || 0;
                            var h = img.naturalHeight || img.height || 0;
                            var isSquare = w >= 100 && h >= 100 && Math.abs(w - h) <= 30;
                            if (src.indexOf('data:image/') === 0 && (isSquare || src.length > 1500)) {
                                return src;
                            }
                            if ((alt.indexOf('qr') >= 0 || alt.indexOf('码') >= 0 || cls.indexOf('qrcode') >= 0) && src) {
                                return src;
                            }
                        }
                        var canvases = document.querySelectorAll('canvas');
                        for (var j = 0; j < canvases.length; j++) {
                            var c = canvases[j];
                            if (c.width >= 100 && c.height >= 100 && Math.abs(c.width - c.height) <= 30) {
                                try {
                                    var d = c.toDataURL('image/png');
                                    if (d && d.length > 1500) return d;
                                } catch(e) {}
                            }
                        }
                        return '';
                    }
                    try {
                        var existing = findQrSrc();
                        if (existing) { finish(existing); return; }
                        var trigger = document.querySelector('[data-e2e="login-button"], #login-pannel button, button[class*="login"]');
                        if (!trigger) {
                            var btns = document.querySelectorAll('button, a, div');
                            for (var k = 0; k < btns.length; k++) {
                                var t = (btns[k].innerText || '').trim();
                                if (t === '登录' || t === '立即登录') { trigger = btns[k]; break; }
                            }
                        }
                        if (trigger) trigger.click();
                        var attempts = 0;
                        var timer = setInterval(function() {
                            attempts++;
                            var found = findQrSrc();
                            if (found || attempts >= 18) {
                                clearInterval(timer);
                                finish(found);
                            }
                        }, 250);
                    } catch(e) {
                        finish('');
                    }
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return result?.takeIf { it.isNotBlank() }
    }

    fun closeDomLoginModal() {
        mainHandler.post {
            val js = """
                (function() {
                    var closeBtn = document.querySelector('[class*="dy-account-close"], [aria-label="关闭"], .web-login-close');
                    if (closeBtn) closeBtn.click();
                })();
            """.trimIndent()
            webView.evaluateJavascript(js, null)
        }
    }

    fun checkLoginCookie(): Boolean {
        val cookie = runCatching {
            CookieManager.getInstance().getCookie("https://www.douyin.com")
        }.getOrNull().orEmpty()
        val loggedIn = cookie.contains("sessionid=") || cookie.contains("passport_auth_status=1")
        onLoginStateChanged(loggedIn)
        return loggedIn
    }

    fun destroy() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        mainHandler.post {
            webView.removeJavascriptInterface("DtvBridge")
            webView.stopLoading()
            webView.destroy()
        }
    }

    private fun injectBridgeScript() {
        mainHandler.post {
            webView.evaluateJavascript(BRIDGE_BOOTSTRAP_JS, null)
            if (!isWebFallbackMode) {
                webView.evaluateJavascript(FREEZE_BACKGROUND_MEDIA_JS, null)
            }
        }
    }

    inner class JsBridge {
        @JavascriptInterface
        fun onFetchResult(id: String, body: String) {
            pending.remove(id)?.complete(body)
        }

        @JavascriptInterface
        fun onFetchError(id: String, @Suppress("UNUSED_PARAMETER") error: String) {
            pending.remove(id)?.complete("")
        }

        @JavascriptInterface
        fun onPassivePayload(url: String, body: String) {
            if (body.length > 64) {
                onPassiveFeedCaptured(url, body)
            }
        }

        @JavascriptInterface
        fun onCaptcha() {
            onCaptchaDetected()
        }
    }

    companion object {
        private val FREEZE_BACKGROUND_MEDIA_JS = """
            (function() {
                document.querySelectorAll('video, audio').forEach(function(m) {
                    try {
                        m.muted = true;
                        m.pause();
                        m.removeAttribute('src');
                        m.load();
                    } catch(e) {}
                });
            })();
        """.trimIndent()

        private val BRIDGE_BOOTSTRAP_JS = """
            (function() {
                if (window.__dtvInstalled) return;
                window.__dtvInstalled = true;

                function isPassiveFeedUrl(u) {
                    return u.indexOf('/aweme/v1/web/tab/feed') >= 0 ||
                        u.indexOf('/aweme/v1/web/channel/feed') >= 0 ||
                        u.indexOf('/aweme/v1/web/follow/feed') >= 0 ||
                        u.indexOf('/webcast/web/feed') >= 0;
                }

                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__dtvUrl = typeof url === 'string' ? url : '';
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    this.addEventListener('load', function() {
                        try {
                            var u = this.__dtvUrl || '';
                            if (isPassiveFeedUrl(u) && this.responseText && window.DtvBridge) {
                                window.DtvBridge.onPassivePayload(u, this.responseText);
                            }
                        } catch(e) {}
                    });
                    return origSend.apply(this, arguments);
                };

                if (window.fetch) {
                    var origFetch = window.fetch;
                    window.fetch = function(input, init) {
                        var u = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                        var p = origFetch.apply(this, arguments);
                        if (isPassiveFeedUrl(u)) {
                            p.then(function(resp) {
                                try {
                                    resp.clone().text().then(function(txt) {
                                        if (txt && txt.length > 64 && window.DtvBridge) {
                                            window.DtvBridge.onPassivePayload(u, txt);
                                        }
                                    }).catch(function() {});
                                } catch(e) {}
                            }).catch(function() {});
                        }
                        return p;
                    };
                }

                window.__dtvFetch = function(payloadStr) {
                    try {
                        var cfg = JSON.parse(payloadStr);
                        var method = cfg.method || 'GET';
                        var reqUrl = cfg.url || '';
                        // Use relative path for same-origin douyin.com so bdms/acrawler XHR hooks sign a_bogus cleanly
                        if (reqUrl.indexOf('https://www.douyin.com/') === 0 && location.hostname.indexOf('douyin.com') >= 0) {
                            reqUrl = reqUrl.substring('https://www.douyin.com'.length);
                        }

                        function fallbackFetch() {
                            var opts = { method: method, credentials: 'include' };
                            if (cfg.body) {
                                opts.body = cfg.body;
                                opts.headers = { 'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8' };
                            }
                            window.fetch(reqUrl, opts)
                                .then(function(r) { return r.text(); })
                                .then(function(t) { if (window.DtvBridge) window.DtvBridge.onFetchResult(cfg.id, t || ''); })
                                .catch(function(err) { if (window.DtvBridge) window.DtvBridge.onFetchError(cfg.id, String(err)); });
                        }

                        var xhr = new XMLHttpRequest();
                        xhr.open(method, reqUrl, true);
                        xhr.withCredentials = true;
                        xhr.timeout = 8500;
                        try { xhr.setRequestHeader('Accept', 'application/json, text/plain, */*'); } catch(_) {}
                        if (cfg.body) {
                            try { xhr.setRequestHeader('Content-Type', 'application/x-www-form-urlencoded; charset=UTF-8'); } catch(_) {}
                        }
                        xhr.onload = function() {
                            var txt = xhr.responseText || '';
                            if (xhr.status >= 200 && xhr.status < 300 && txt.length >= 16) {
                                if (window.DtvBridge) window.DtvBridge.onFetchResult(cfg.id, txt);
                            } else {
                                fallbackFetch();
                            }
                        };
                        xhr.onerror = fallbackFetch;
                        xhr.ontimeout = fallbackFetch;
                        xhr.send(cfg.body || null);
                    } catch(e) {
                        try {
                            var c = JSON.parse(payloadStr);
                            if (window.DtvBridge) window.DtvBridge.onFetchError(c.id, String(e));
                        } catch(_) {}
                    }
                };

                setInterval(function() {
                    var captcha = document.querySelector('#captcha_container, .captcha_verify_container, [id*="verify-bar"]');
                    if (captcha && captcha.offsetParent !== null && window.DtvBridge) {
                        window.DtvBridge.onCaptcha();
                    }
                }, 3000);
            })();
        """.trimIndent()
    }
}
