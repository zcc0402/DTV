package com.douyintv.api

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Dual-Layer Hybrid Engine:
 * Runs a real-viewport WebView on https://www.douyin.com underneath the native UI.
 * 1. Passively intercepts Douyin's own fetch/XHR feed payloads (zero extra anti-bot risk).
 * 2. Executes same-origin fetch() through Douyin's bdms.js-hooked window.fetch so a_bogus/msToken
 *    signatures are attached automatically.
 * 3. Supports bringing the WebView to foreground for QR Login, Captcha verification, or 1-click
 *    Web Remote Control Mode fallback.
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

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectBridgeScript()
                if (!isEngineReady && url != null && url.contains("douyin.com")) {
                    isEngineReady = true
                    onReadyChanged(true)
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
                if (!targetUrl.isNullOrBlank() && webView.url != targetUrl) {
                    webView.loadUrl(targetUrl)
                }
                injectWebRemoteStyle(true)
                webView.requestFocus()
            } else {
                // Mute any background HTML5 video when returning to native ExoPlayer
                webView.evaluateJavascript(MUTE_ALL_MEDIA_JS, null)
                injectWebRemoteStyle(false)
            }
        }
    }

    fun openLoginPage() {
        mainHandler.post {
            webView.settings.mediaPlaybackRequiresUserGesture = true
            webView.evaluateJavascript(OPEN_LOGIN_MODAL_JS, null)
            webView.requestFocus()
        }
    }

    fun muteWebMedia() {
        mainHandler.post {
            webView.evaluateJavascript(MUTE_ALL_MEDIA_JS, null)
        }
    }

    fun dispatchRemoteKeyToWeb(keyCode: Int): Boolean {
        val jsKey = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
            KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
            KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "Space"
            else -> return false
        }
        mainHandler.post {
            webView.evaluateJavascript(
                "window.__dtvHandleRemoteKey && window.__dtvHandleRemoteKey('$jsKey');",
                null
            )
        }
        return true
    }

    suspend fun executeFetch(
        url: String,
        method: String = "GET",
        body: String? = null,
        timeoutMs: Long = 12_000L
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
            val js = "window.__dtvFetch && window.__dtvFetch(${JSONObject.quote(payload)});"
            webView.evaluateJavascript(js, null)
        }

        val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
        pending.remove(id)
        return result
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
                webView.evaluateJavascript(MUTE_ALL_MEDIA_JS, null)
            }
        }
    }

    private fun injectWebRemoteStyle(enabled: Boolean) {
        val js = if (enabled) ENABLE_WEB_REMOTE_CSS_JS else DISABLE_WEB_REMOTE_CSS_JS
        webView.evaluateJavascript(js, null)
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
        private val MUTE_ALL_MEDIA_JS = """
            (function() {
                document.querySelectorAll('video, audio').forEach(function(m) {
                    try { m.muted = true; m.pause(); } catch(e) {}
                });
            })();
        """.trimIndent()

        private val OPEN_LOGIN_MODAL_JS = """
            (function() {
                var btn = document.querySelector('[data-e2e="login-button"], button[class*="login"], .login-button');
                if (btn) { btn.click(); }
            })();
        """.trimIndent()

        private val ENABLE_WEB_REMOTE_CSS_JS = """
            (function() {
                if (document.getElementById('dtv-remote-style')) return;
                var style = document.createElement('style');
                style.id = 'dtv-remote-style';
                style.textContent = '*:focus { outline: 3px solid #FFFFFF !important; outline-offset: 2px !important; }';
                document.head.appendChild(style);
            })();
        """.trimIndent()

        private val DISABLE_WEB_REMOTE_CSS_JS = """
            (function() {
                var el = document.getElementById('dtv-remote-style');
                if (el) el.remove();
            })();
        """.trimIndent()

        private val BRIDGE_BOOTSTRAP_JS = """
            (function() {
                if (window.__dtvInstalled) return;
                window.__dtvInstalled = true;

                // Passive XHR interceptor to capture Douyin's own feed/live payloads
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
                            if (u.indexOf('/aweme/v1/web/tab/feed') >= 0 ||
                                u.indexOf('/aweme/v1/web/channel/feed') >= 0 ||
                                u.indexOf('/webcast/web/feed') >= 0) {
                                if (this.responseText && window.DtvBridge) {
                                    window.DtvBridge.onPassivePayload(u, this.responseText);
                                }
                            }
                        } catch(e) {}
                    });
                    return origSend.apply(this, arguments);
                };

                // Active same-origin fetch using Douyin's already-hooked window.fetch (auto-attaches a_bogus)
                window.__dtvFetch = function(payloadStr) {
                    try {
                        var cfg = JSON.parse(payloadStr);
                        var opts = {
                            method: cfg.method || 'GET',
                            credentials: 'include',
                            headers: { 'Accept': 'application/json, text/plain, */*' }
                        };
                        if (cfg.body) {
                            opts.body = cfg.body;
                            opts.headers['Content-Type'] = 'application/x-www-form-urlencoded; charset=UTF-8';
                        }
                        window.fetch(cfg.url, opts)
                            .then(function(resp) { return resp.text(); })
                            .then(function(txt) {
                                if (window.DtvBridge) window.DtvBridge.onFetchResult(cfg.id, txt || '');
                            })
                            .catch(function(err) {
                                if (window.DtvBridge) window.DtvBridge.onFetchError(cfg.id, String(err));
                            });
                    } catch(e) {
                        try {
                            var c = JSON.parse(payloadStr);
                            if (window.DtvBridge) window.DtvBridge.onFetchError(c.id, String(e));
                        } catch(_) {}
                    }
                };

                // Remote control key helper for Web Fallback Mode
                window.__dtvHandleRemoteKey = function(key) {
                    var target = document.activeElement || document.body;
                    var ev = new KeyboardEvent('keydown', { key: key, code: key, bubbles: true, cancelable: true });
                    target.dispatchEvent(ev);
                    document.dispatchEvent(ev);
                    if (key === 'Space') {
                        var v = document.querySelector('video');
                        if (v) { if (v.paused) v.play(); else v.pause(); }
                    }
                };

                // Periodic lightweight captcha detector
                setInterval(function() {
                    var captcha = document.querySelector('#captcha_container, .captcha_verify_container, [id*="verify-bar"]');
                    if (captcha && captcha.offsetParent !== null && window.DtvBridge) {
                        window.DtvBridge.onCaptcha();
                    }
                }, 2500);
            })();
        """.trimIndent()
    }
}
