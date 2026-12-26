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
 * Runs a WebView on https://www.douyin.com underneath the native UI.
 * - Freezes background HTML5 video/animations during native playback so ExoPlayer gets full
 *   MT9653 GPU & hardware decoder bandwidth.
 * - Dispatches genuine MotionEvent clicks for the TV Virtual Mouse Cursor in Web Fallback Mode.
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

    fun reloadForSession() {
        mainHandler.post {
            webView.loadUrl("https://www.douyin.com/")
        }
    }

    /**
     * Strips and pauses all background HTML5 <video>/<audio> decoders so WebView never competes
     * with native Media3 ExoPlayer on Xiaomi TV's hardware decoder pipeline.
     */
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
