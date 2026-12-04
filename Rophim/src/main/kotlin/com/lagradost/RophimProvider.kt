package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class RophimProvider : MainAPI() {
    override var mainUrl = "https://rophimz.to"
    override var name = "Rophim"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        private const val EMBED_BASE = "https://api.clubc.org"
        private const val XOR_KEY = "mySecretKey2024"
        private const val DEFAULT_SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    }

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )

    @Volatile
    private var tmdbPrefer = 0

    private val tmdbKeys = listOf(
        "c3d997893bf55c01f39f821b53781547",
        "439c478a771f35c05022f9feabcca01c",
        "8476a7ab80ad76f0936744df0430e67c"
    )

    private val imdbCache = ConcurrentHashMap<Int, String>()
    private val tmdbSearchCache = ConcurrentHashMap<String, Int>()

    private val blockedHostRegex = Regex(
        "gdflix|katdrive|sendcm|1fichier|fastpic|faststream|gdriveplayer|gdtot|filepress|sharer",
        RegexOption.IGNORE_CASE
    )

    private val blockedWebViewDomains = listOf(
        "clarity.ms", "googletagmanager.com", "google-analytics.com",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
        "adsterra.com", "adcash.com", "rtmark.net", "histats.com",
        "disable-devtool", "cloudflareinsights.com", "/ads/"
    )

    @Volatile
    private var cachedProxySpec: String = ""

    @Volatile
    private var cachedClient: OkHttpClient? = null

    override val mainPage = mainPageOf(
        "hot" to "Rophim • Phim Hot & Đề Cử",
        "collections" to "Rophim • Bộ Sưu Tập Mới",
        "path:/phim-bo" to "Rophim • Phim Bộ Mới",
        "path:/phim-le" to "Rophim • Phim Lẻ Mới",
        "path:/the-loai/hanh-dong" to "Rophim • Hành Động",
        "path:/the-loai/tam-ly" to "Rophim • Tâm Lý",
        "path:/the-loai/chinh-kich" to "Rophim • Chính Kịch",
        "path:/the-loai/hai-huoc" to "Rophim • Hài Hước",
        "path:/the-loai/kinh-di" to "Rophim • Kinh Dị",
        "path:/the-loai/vien-tuong" to "Rophim • Viễn Tưởng",
        "path:/the-loai/hoat-hinh" to "Rophim • Hoạt Hình",
        "path:/quoc-gia/han-quoc" to "Rophim • Phim Hàn Quốc",
        "path:/quoc-gia/trung-quoc" to "Rophim • Phim Trung Quốc",
        "path:/quoc-gia/au-my" to "Rophim • Phim Âu Mỹ",
        "path:/the-loai/phim-18" to "Rophim • Phim 18+"
    )

    // =========================================================================
    // Settings, Proxy & Relay Aware HTTP Client + Anti-403 Cloudflare Session
    // =========================================================================

    private fun resolveAppContext(): Context? {
        RophimSettingsStore.getAppContext()?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val method = at.getMethod("currentApplication")
            method.invoke(null) as? Context
        }.getOrNull()
    }

    private fun getSetting(key: String): String {
        val ctx = resolveAppContext() ?: return ""
        return runCatching {
            ctx.getSharedPreferences(RophimSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, "")?.trim() ?: ""
        }.getOrDefault("")
    }

    private fun resolveRelayUrl(): String = getSetting(RophimSettingsStore.KEY_RELAY_URL)
    private fun resolveProxySpec(): String = getSetting(RophimSettingsStore.KEY_PROXY_ADDR)
    private fun resolveSubdlApiKey(): String =
        getSetting(RophimSettingsStore.KEY_SUBDL_API).ifBlank { DEFAULT_SUBDL_API_KEY.trim() }

    private fun getOkHttpClient(proxySpec: String): OkHttpClient {
        val existing = cachedClient
        if (existing != null && cachedProxySpec == proxySpec) return existing

        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (proxySpec.isNotBlank()) {
            val isSocks = proxySpec.startsWith("socks", ignoreCase = true)
            val clean = proxySpec
                .removePrefix("socks5://")
                .removePrefix("socks4://")
                .removePrefix("socks://")
                .removePrefix("https://")
                .removePrefix("http://")
                .trimEnd('/')
            val parts = clean.split(":")
            val host = parts.getOrNull(0)?.trim().orEmpty()
            val port = parts.getOrNull(1)?.trim()?.toIntOrNull() ?: if (isSocks) 1080 else 8080
            if (host.isNotBlank() && port in 1..65535) {
                val proxyType = if (isSocks) Proxy.Type.SOCKS else Proxy.Type.HTTP
                builder.proxy(Proxy(proxyType, InetSocketAddress(host, port)))
            }
        }

        val created = builder.build()
        cachedProxySpec = proxySpec
        cachedClient = created
        return created
    }

    private fun applyRelayIfConfigured(targetUrl: String): String {
        val relay = resolveRelayUrl()
        if (relay.isBlank()) return targetUrl
        val encoded = URLEncoder.encode(targetUrl, "UTF-8")
        return when {
            relay.contains("{url}") -> relay.replace("{url}", encoded)
            relay.endsWith("=") -> "$relay$encoded"
            relay.contains("?") -> "${relay.trimEnd('&')}&url=$encoded"
            else -> "${relay.trimEnd('/')}/?url=$encoded"
        }
    }

    @Volatile
    private var webViewUa: String? = null

    @Volatile
    private var preferWebView: Boolean = false

    private val cfBypassLogOnce = AtomicBoolean(false)

    private fun effectiveUa(): String {
        webViewUa?.takeIf { it.isNotBlank() }?.let { return it }
        val ctx = resolveAppContext()
        if (ctx != null) {
            val resolved = runCatching { WebSettings.getDefaultUserAgent(ctx) }.getOrNull()
            if (!resolved.isNullOrBlank()) {
                webViewUa = resolved
                return resolved
            }
        }
        return ua
    }

    private fun rophimHeaders(referer: String = "$mainUrl/trang-chu"): Map<String, String> {
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = effectiveUa()
        hdrs["Accept"] = "application/json, text/html, text/plain, */*"
        hdrs["Accept-Language"] = "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
        hdrs["Referer"] = referer
        val cookie = runCatching { CookieManager.getInstance().getCookie(mainUrl) ?: "" }.getOrDefault("").trim()
        if (cookie.isNotBlank()) {
            hdrs["Cookie"] = cookie
        }
        return hdrs
    }

    private fun isCloudflareChallengeText(text: String): Boolean {
        if (text.isBlank()) return false
        val head = text.take(1800)
        return head.contains("Just a moment", ignoreCase = true) ||
            head.contains("cf-challenge", ignoreCase = true) ||
            head.contains("__cf_chl_", ignoreCase = true) ||
            head.contains("challenge-platform", ignoreCase = true) ||
            head.contains("Attention Required", ignoreCase = true)
    }

    private class RophimJsBridge(
        private val onResult: (String, Int, String) -> Unit
    ) {
        @JavascriptInterface
        fun deliver(reqId: String, status: Int, body: String) {
            onResult(reqId, status, body)
        }
    }

    private object RophimWebSession {
        private var sharedWv: WebView? = null
        private var isWarmed: Boolean = false
        private var isWarming: Boolean = false
        private var lastWarmedAt: Long = 0L
        private var lastWarmError: String = ""
        private var idleDetachRunnable: Runnable? = null
        private val warmWaiters = mutableListOf<(Boolean) -> Unit>()
        private val pendingFetches = ConcurrentHashMap<String, (HttpFetchResult) -> Unit>()
        private val reqSeq = AtomicInteger(0)

        private fun scheduleIdleDetach(handler: Handler, wv: WebView) {
            idleDetachRunnable?.let { handler.removeCallbacks(it) }
            if (pendingFetches.isNotEmpty() || isWarming) return
            val task = Runnable {
                if (pendingFetches.isEmpty() && !isWarming) {
                    runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                }
            }
            idleDetachRunnable = task
            handler.postDelayed(task, 3_000L)
        }

        private fun ensureAttachedOffscreen(handler: Handler, wv: WebView, width: Int = 1080, height: Int = 1920) {
            idleDetachRunnable?.let { handler.removeCallbacks(it) }
            runCatching { wv.onResume() }
            runCatching { wv.resumeTimers() }
            if (wv.parent == null) {
                runCatching {
                    CommonActivity.activity?.addContentView(wv, ViewGroup.LayoutParams(width, height))
                }
            }
        }

        private fun notifyWaiters(ok: Boolean) {
            val copy = warmWaiters.toList()
            warmWaiters.clear()
            isWarming = false
            copy.forEach { cb -> runCatching { cb(ok) } }
        }

        @SuppressLint("SetJavaScriptEnabled")
        private fun ensureWarmedOnMain(
            provider: RophimProvider,
            handler: Handler,
            forceRefresh: Boolean,
            onDone: (Boolean) -> Unit
        ) {
            val now = System.currentTimeMillis()
            val existing = sharedWv
            if (!forceRefresh && existing != null && isWarmed && (now - lastWarmedAt) < 5 * 60_000L) {
                ensureAttachedOffscreen(handler, existing)
                onDone(true)
                return
            }

            warmWaiters.add(onDone)
            if (isWarming) return

            isWarming = true
            isWarmed = false
            lastWarmError = ""
            idleDetachRunnable?.let { handler.removeCallbacks(it) }

            if (forceRefresh || existing == null) {
                runCatching {
                    existing?.stopLoading()
                    (existing?.parent as? ViewGroup)?.removeView(existing)
                    existing?.destroy()
                }
                sharedWv = null
            }

            val ctx = provider.resolveAppContext()
            if (ctx == null) {
                lastWarmError = "no-context"
                notifyWaiters(false)
                return
            }

            try {
                val w = 1080
                val h = 1920
                val wv = WebView(ctx).apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    isClickable = false
                    alpha = 0f
                    translationX = -4000f
                }
                sharedWv = wv

                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    databaseEnabled = true
                    javaScriptCanOpenWindowsAutomatically = false
                    setSupportMultipleWindows(false)
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                }
                val realUa = wv.settings.userAgentString
                if (!realUa.isNullOrBlank()) {
                    provider.webViewUa = realUa
                }

                wv.addJavascriptInterface(RophimJsBridge { reqId, status, body ->
                    pendingFetches.remove(reqId)?.invoke(HttpFetchResult(status, body))
                    handler.post {
                        sharedWv?.let { scheduleIdleDetach(handler, it) }
                    }
                }, "__rophimBridge")

                val settled = AtomicBoolean(false)
                var pollRunnable: Runnable? = null
                var timeoutRunnable: Runnable? = null

                fun completeWarm(ok: Boolean, reason: String = "") {
                    if (!settled.compareAndSet(false, true)) return
                    pollRunnable?.let { handler.removeCallbacks(it) }
                    timeoutRunnable?.let { handler.removeCallbacks(it) }
                    if (ok) {
                        runCatching { CookieManager.getInstance().flush() }
                        isWarmed = true
                        lastWarmedAt = System.currentTimeMillis()
                        provider.preferWebView = true
                    } else {
                        isWarmed = false
                        lastWarmError = reason
                        runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
                    }
                    notifyWaiters(ok)
                }

                val readyCheckJs = """
                    (function(){
                        try {
                            var t = document.title || '';
                            var h = document.documentElement ? document.documentElement.innerHTML : '';
                            var isCf = (t.indexOf('Just a moment') !== -1 ||
                                t.indexOf('Attention Required') !== -1 ||
                                t.indexOf('Cloudflare') !== -1 ||
                                h.indexOf('cf-challenge') !== -1 ||
                                h.indexOf('__cf_chl_') !== -1 ||
                                h.indexOf('challenge-platform') !== -1);
                            var hasSite = h.indexOf('__next_f') !== -1 || h.indexOf('/phim/') !== -1 || t.indexOf('Rophim') !== -1 || t.indexOf('RoPhim') !== -1;
                            var ready = !isCf &&
                                (document.readyState === 'interactive' || document.readyState === 'complete') &&
                                hasSite && h.length > 400;
                            return JSON.stringify({ ready: ready, cf: isCf, title: t.slice(0, 60), len: h.length });
                        } catch (e) {
                            return JSON.stringify({ ready: false, cf: false, title: 'err', len: 0 });
                        }
                    })();
                """.trimIndent()

                val poller = object : Runnable {
                    override fun run() {
                        if (settled.get()) return
                        try {
                            wv.evaluateJavascript(readyCheckJs) { resStr ->
                                if (settled.get()) return@evaluateJavascript
                                val raw = resStr?.trim()
                                val unwrapped = if (raw != null && raw.startsWith("\"")) {
                                    runCatching { JSONObject("{\"v\":$raw}").optString("v") }.getOrNull()
                                } else raw
                                val obj = unwrapped?.let { runCatching { JSONObject(it) }.getOrNull() }
                                if (obj != null && obj.optBoolean("ready", false)) {
                                    completeWarm(true)
                                } else {
                                    if (obj != null) {
                                        lastWarmError = "title=${obj.optString("title")} cf=${obj.optBoolean("cf")} len=${obj.optInt("len")}"
                                    }
                                    handler.postDelayed(this, 450L)
                                }
                            }
                        } catch (_: Exception) {
                            handler.postDelayed(this, 450L)
                        }
                    }
                }
                pollRunnable = poller

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        if (provider.blockedWebViewDomains.any { u.contains(it, true) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!settled.get()) {
                            handler.post(poller)
                        }
                    }
                }

                val onTimeout = Runnable {
                    completeWarm(false, lastWarmError.ifBlank { "warmup-timeout" })
                }
                timeoutRunnable = onTimeout

                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, w, h)
                ensureAttachedOffscreen(handler, wv, w, h)

                handler.postDelayed(onTimeout, 12_000L)
                handler.postDelayed(poller, 500L)
                wv.loadUrl("${provider.mainUrl}/trang-chu")
            } catch (e: Exception) {
                lastWarmError = e.message ?: "wv-init-error"
                notifyWaiters(false)
            }
        }

        private fun dispatchJsFetch(
            wv: WebView,
            mainUrl: String,
            reqId: String,
            targetUrl: String
        ) {
            val fetchTarget = if (targetUrl.startsWith(mainUrl, true)) {
                targetUrl.substring(mainUrl.length).ifEmpty { "/" }
            } else {
                targetUrl
            }
            val qId = JSONObject.quote(reqId)
            val qUrl = JSONObject.quote(fetchTarget)
            val js = """
                (function(id, url){
                    try {
                        fetch(url, {
                            method: 'GET',
                            credentials: 'include',
                            headers: { 'Accept': 'application/json, text/html, text/plain, */*' }
                        }).then(function(r){
                            return r.text().then(function(t){
                                window.__rophimBridge.deliver(id, r.status || 0, t || '');
                            });
                        }).catch(function(err){
                            window.__rophimBridge.deliver(id, 0, 'FETCH_ERR:' + String(err));
                        });
                    } catch(ex) {
                        window.__rophimBridge.deliver(id, 0, 'JS_ERR:' + String(ex));
                    }
                })($qId, $qUrl);
            """.trimIndent()
            wv.evaluateJavascript(js, null)
        }

        suspend fun fetchUrl(
            provider: RophimProvider,
            targetUrl: String,
            timeoutMs: Long = 20_000L
        ): HttpFetchResult {
            return suspendCoroutine { cont ->
                val handler = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                var activeReqId: String? = null
                var timeoutTask: Runnable? = null

                fun finish(res: HttpFetchResult) {
                    if (!done.compareAndSet(false, true)) return
                    activeReqId?.let { pendingFetches.remove(it) }
                    timeoutTask?.let { handler.removeCallbacks(it) }
                    cont.resume(res)
                }

                timeoutTask = Runnable {
                    finish(HttpFetchResult(403, lastWarmError))
                }.also {
                    handler.postDelayed(it, timeoutMs)
                }

                fun runAttempt(forceRefresh: Boolean, canRetryOn403: Boolean) {
                    if (done.get()) return
                    ensureWarmedOnMain(provider, handler, forceRefresh) { ok ->
                        if (done.get()) return@ensureWarmedOnMain
                        val wv = sharedWv
                        if (!ok || wv == null) {
                            finish(HttpFetchResult(403, lastWarmError))
                            return@ensureWarmedOnMain
                        }
                        val reqId = reqSeq.incrementAndGet().toString()
                        activeReqId = reqId
                        pendingFetches[reqId] = { res ->
                            if (!done.get()) {
                                if (canRetryOn403 && (res.code == 403 || res.code == 0 || provider.isCloudflareChallengeText(res.text))) {
                                    handler.post {
                                        isWarmed = false
                                        runAttempt(forceRefresh = true, canRetryOn403 = false)
                                    }
                                } else {
                                    finish(res)
                                }
                            }
                        }
                        try {
                            dispatchJsFetch(wv, provider.mainUrl, reqId, targetUrl)
                        } catch (e: Exception) {
                            pendingFetches.remove(reqId)
                            finish(HttpFetchResult(0, e.message ?: ""))
                        }
                    }
                }

                handler.post {
                    runAttempt(forceRefresh = false, canRetryOn403 = true)
                }
            }
        }
    }

    private data class HttpFetchResult(val code: Int, val text: String)

    private suspend fun httpGetUrl(
        rawUrl: String,
        headers: Map<String, String> = rophimHeaders(),
        timeoutSec: Long = 15L,
        useRelay: Boolean = true,
        useProxy: Boolean = true
    ): HttpFetchResult {
        val relayUrl = if (useRelay) resolveRelayUrl() else ""
        val proxySpec = if (useProxy) resolveProxySpec() else ""
        val finalUrl = if (relayUrl.isNotBlank()) applyRelayIfConfigured(rawUrl) else rawUrl
        val isRophimOrigin = rawUrl.startsWith(mainUrl, ignoreCase = true)

        return try {
            if (relayUrl.isBlank() && proxySpec.isBlank()) {
                if (isRophimOrigin && preferWebView) {
                    val wvRes = RophimWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                    if (wvRes.code in 200..299 && wvRes.text.isNotBlank() && !isCloudflareChallengeText(wvRes.text)) {
                        return wvRes
                    }
                }

                val resp = app.get(finalUrl, headers = headers, timeout = timeoutSec)
                if (isRophimOrigin && (resp.code == 403 || resp.code == 429 || resp.code == 503 || isCloudflareChallengeText(resp.text))) {
                    if (cfBypassLogOnce.compareAndSet(false, true)) {
                        ClipboardLogger.logAndCopy(
                            "CF Bypass",
                            "HTTP ${resp.code} -> kích hoạt WebView Session vượt Cloudflare cho rophimz.to..."
                        )
                    }
                    val wvRes = RophimWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 20_000L))
                    if (wvRes.code in 200..299 || wvRes.text.isNotBlank()) {
                        return wvRes
                    }
                }
                HttpFetchResult(resp.code, resp.text)
            } else {
                suspendCoroutine { cont ->
                    Thread {
                        try {
                            val client = getOkHttpClient(proxySpec)
                            val reqBuilder = Request.Builder().url(finalUrl)
                            headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                            client.newCall(reqBuilder.build()).execute().use { resp ->
                                val body = resp.body?.string() ?: ""
                                cont.resume(HttpFetchResult(resp.code, body))
                            }
                        } catch (e: Exception) {
                            ClipboardLogger.logAndCopy("HTTP Err", "${rawUrl.take(90)} -> ${e.message}")
                            cont.resume(HttpFetchResult(0, ""))
                        }
                    }.apply { isDaemon = true }.start()
                }
            }
        } catch (e: Exception) {
            if (isRophimOrigin && relayUrl.isBlank() && proxySpec.isBlank()) {
                val wvRes = RophimWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                if (wvRes.code in 200..299) return wvRes
            }
            ClipboardLogger.logAndCopy("HTTP Err", "${rawUrl.take(90)} -> ${e.message}")
            HttpFetchResult(0, "")
        }
    }

    // =========================================================================
    // Helpers, URL Normalization, Next.js __next_f Extractor & Decryption
    // =========================================================================

    private fun normalizeFullUrl(rawUrl: String?, defaultBase: String = mainUrl): String? {
        if (rawUrl.isNullOrBlank() || rawUrl == "null") return null
        val t = rawUrl.trim()
        val normalized = when {
            t.startsWith("https://", true) || t.startsWith("http://", true) -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> "${defaultBase.trimEnd('/')}$t"
            else -> "https://$t"
        }
        return if (normalized.contains("image.tmdb.org", ignoreCase = true)) {
            "https://wsrv.nl/?url=${URLEncoder.encode(normalized, "UTF-8")}&output=webp"
        } else {
            normalized
        }
    }

    private fun normalizePosterImage(rawUrl: String?): String? =
        normalizeFullUrl(rawUrl, mainUrl)

    private fun stripHtmlTags(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""[ \t]{2,}"""), " ")
            .trim()
    }

    private fun decodeNextFStream(html: String): String {
        val sb = StringBuilder()
        val regex = Regex("""self\.__next_f\.push\(\[1,"((?:[^"\\]|\\.)*)"\]\)""")
        for (m in regex.findAll(html)) {
            val rawStr = m.groupValues[1]
            val decoded = runCatching {
                JSONObject("{\"v\":\"$rawStr\"}").optString("v", "")
            }.getOrNull()
            if (!decoded.isNullOrEmpty()) {
                sb.append(decoded).append('\n')
            }
        }
        return sb.toString()
    }

    private fun extractBalancedJsonObject(text: String, openBraceIdx: Int): String? {
        if (openBraceIdx < 0 || openBraceIdx >= text.length || text[openBraceIdx] != '{') return null
        var depth = 0
        var inString = false
        var escapeNext = false
        for (i in openBraceIdx until text.length) {
            val ch = text[i]
            if (escapeNext) {
                escapeNext = false
                continue
            }
            if (inString) {
                if (ch == '\\') {
                    escapeNext = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return text.substring(openBraceIdx, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun extractMovieObjectsFromNextF(decodedNextF: String, markerKey: String): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        val seenIds = HashSet<String>()
        val needle = "\"$markerKey\":{"
        var searchFrom = 0
        while (searchFrom < decodedNextF.length) {
            val idx = decodedNextF.indexOf(needle, searchFrom)
            if (idx == -1) break
            val braceIdx = idx + markerKey.length + 3
            val jsonStr = extractBalancedJsonObject(decodedNextF, braceIdx)
            if (jsonStr != null) {
                val obj = runCatching { JSONObject(jsonStr) }.getOrNull()
                if (obj != null && obj.has("slug") && obj.has("name")) {
                    val key = "${obj.optInt("id", 0)}:${obj.optString("slug")}"
                    if (seenIds.add(key)) {
                        out.add(obj)
                    }
                }
                searchFrom = braceIdx + jsonStr.length
            } else {
                searchFrom = braceIdx + 1
            }
        }
        return out
    }

    private fun hexXorDecrypt(hexStr: String, key: String = XOR_KEY): String {
        val clean = hexStr.trim()
        if (clean.length < 2 || clean.length % 2 != 0 || key.isEmpty()) return ""
        val sb = StringBuilder(clean.length / 2)
        var i = 0
        while (i + 1 < clean.length) {
            val byteVal = clean.substring(i, i + 2).toIntOrNull(16) ?: return ""
            val keyChar = key[(i / 2) % key.length].code
            sb.append((byteVal xor keyChar).toChar())
            i += 2
        }
        return sb.toString()
    }

    private fun jsonStr(obj: JSONObject, key: String): String {
        if (obj.isNull(key)) return ""
        val v = obj.optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    private fun jsonItemToSearchResponse(obj: JSONObject): SearchResponse? {
        val slug = jsonStr(obj, "slug")
        if (slug.isBlank()) return null
        val type = jsonStr(obj, "type").ifBlank { "movie" }.lowercase()
        val vnTitle = jsonStr(obj, "name")
        val originTitle = jsonStr(obj, "origin_name")
        val displayTitle = when {
            vnTitle.isNotBlank() && originTitle.isNotBlank() && !vnTitle.equals(originTitle, true) ->
                "$vnTitle ($originTitle)"
            vnTitle.isNotBlank() -> vnTitle
            else -> originTitle
        }
        if (displayTitle.isBlank()) return null

        val year = obj.optInt("publish_year", 0).takeIf { it > 1900 }
        val poster = normalizePosterImage(jsonStr(obj, "poster").ifBlank { jsonStr(obj, "thumbnail") })
        val fullUrl = "$mainUrl/phim/$slug"

        return if (type == "series") {
            newTvSeriesSearchResponse(displayTitle, fullUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(displayTitle, fullUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    // =========================================================================
    // Main Page & Search (Rophim API + Next.js SSR Pages)
    // =========================================================================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val tab = request.data

        if (tab == "hot") {
            if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val apiUrl = "$mainUrl/baseapi/api/v1/movies/hot"
            val res = httpGetUrl(apiUrl)
            if (res.code !in 200..299 || !res.text.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("Browse Err", "HTTP ${res.code} -> $apiUrl")
                return newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
            val arr = runCatching { JSONObject(res.text).optJSONArray("result") }.getOrNull() ?: JSONArray()
            val items = mutableListOf<SearchResponse>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { obj ->
                    jsonItemToSearchResponse(obj)?.let { items.add(it) }
                }
            }
            return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = false), hasNext = false)
        }

        if (tab == "collections") {
            val apiUrl = "$mainUrl/baseapi/api/v1/lists/homepageLists?page=$page&limit=8"
            val res = httpGetUrl(apiUrl)
            if (res.code !in 200..299 || !res.text.trimStart().startsWith("{")) {
                ClipboardLogger.logAndCopy("Browse Err", "HTTP ${res.code} -> $apiUrl")
                return newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
            val json = runCatching { JSONObject(res.text) }.getOrNull()
                ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val collections = json.optJSONObject("result")?.optJSONArray("collections") ?: JSONArray()
            val items = mutableListOf<SearchResponse>()
            val seen = HashSet<String>()
            for (ci in 0 until collections.length()) {
                val movies = collections.optJSONObject(ci)?.optJSONArray("movies") ?: continue
                for (mi in 0 until movies.length()) {
                    val m = movies.optJSONObject(mi) ?: continue
                    val resp = jsonItemToSearchResponse(m) ?: continue
                    if (seen.add(resp.url)) items.add(resp)
                }
            }
            val hasNext = collections.length() >= 8
            return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = false), hasNext = hasNext)
        }

        val path = tab.removePrefix("path:")
        val pageUrl = if (page > 1) "$mainUrl$path?page=$page" else "$mainUrl$path"
        val res = httpGetUrl(pageUrl)
        if (res.code !in 200..299 || res.text.isBlank()) {
            ClipboardLogger.logAndCopy("Browse Err", "HTTP ${res.code} -> $pageUrl")
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val nextF = decodeNextFStream(res.text)
        val movieObjs = extractMovieObjectsFromNextF(nextF, "item")
        val items = movieObjs.mapNotNull { jsonItemToSearchResponse(it) }

        val pagMatch = Regex(""""totalPages"\s*:\s*(\d+)\s*,\s*"currentPage"\s*:\s*(\d+)""").find(nextF)
        val totalPages = pagMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: page
        val currentPage = pagMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: page
        val hasNext = currentPage < totalPages && items.isNotEmpty()

        return newHomePageResponse(HomePageList(request.name, items, isHorizontalImages = false), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val apiUrl = "$mainUrl/baseapi/api/v1/movies/search?keyword=$encoded"
        val res = httpGetUrl(apiUrl)

        if (res.code in 200..299 && res.text.trimStart().startsWith("{")) {
            val arr = runCatching { JSONObject(res.text).optJSONArray("result") }.getOrNull() ?: JSONArray()
            val items = mutableListOf<SearchResponse>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { obj ->
                    jsonItemToSearchResponse(obj)?.let { items.add(it) }
                }
            }
            if (items.isNotEmpty()) return items
        } else {
            ClipboardLogger.logAndCopy("Search Err", "HTTP ${res.code} -> $apiUrl, fallback sang trang tìm kiếm HTML")
        }

        val htmlRes = httpGetUrl("$mainUrl/tim-kiem?q=$encoded")
        if (htmlRes.code in 200..299 && htmlRes.text.isNotBlank()) {
            val nextF = decodeNextFStream(htmlRes.text)
            return extractMovieObjectsFromNextF(nextF, "item").mapNotNull { jsonItemToSearchResponse(it) }
        }
        return emptyList()
    }

    // =========================================================================
    // Load Movie / Series Details + Fetch All Rophim Server Episodes
    // =========================================================================

    private fun extractMovieSlug(url: String): String? {
        Regex("""/(?:phim|xem-phim)/([^/?#]+)""", RegexOption.IGNORE_CASE).find(url)?.let { m ->
            return m.groupValues[1].trim()
        }
        return null
    }

    private fun parseDurationMinutes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return Regex("""(\d+)""").find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseEpisodeNumber(epObj: JSONObject, fallbackIndex: Int): Int {
        val name = epObj.optString("name", "")
        Regex("""(\d+)""").find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        val slug = epObj.optString("slug", "")
        Regex("""(\d+)""").find(slug)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return fallbackIndex
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = extractMovieSlug(url) ?: run {
            ClipboardLogger.logAndCopy("Load Err", "URL Rophim không hợp lệ: $url")
            return null
        }

        val detailUrl = "$mainUrl/phim/$slug"
        val res = httpGetUrl(detailUrl)
        if (res.code !in 200..299 || res.text.isBlank()) {
            ClipboardLogger.logAndCopy("Load Err", "HTTP ${res.code} -> $detailUrl")
            throw ErrorLoadingException("Không tải được chi tiết phim từ Rophim (HTTP ${res.code}).")
        }

        val nextF = decodeNextFStream(res.text)
        val movieObj = extractMovieObjectsFromNextF(nextF, "movie").firstOrNull()
            ?: extractMovieObjectsFromNextF(nextF, "item").firstOrNull()
            ?: throw ErrorLoadingException("Không phân tích được dữ liệu phim từ Rophim ($slug).")

        val movieId = movieObj.optInt("id", 0)
        val type = jsonStr(movieObj, "type").ifBlank { "movie" }.lowercase()
        val isSeries = type == "series"
        val vnTitle = jsonStr(movieObj, "name")
        val originTitle = jsonStr(movieObj, "origin_name")
        val displayTitle = when {
            vnTitle.isNotBlank() && originTitle.isNotBlank() && !vnTitle.equals(originTitle, true) ->
                "$vnTitle ($originTitle)"
            vnTitle.isNotBlank() -> vnTitle
            else -> originTitle.ifBlank { "Rophim #$movieId" }
        }
        val plot = stripHtmlTags(jsonStr(movieObj, "description"))
        val year = movieObj.optInt("publish_year", 0).takeIf { it > 1900 }
        val durationMin = parseDurationMinutes(jsonStr(movieObj, "episode_time"))
        val poster = normalizePosterImage(jsonStr(movieObj, "poster"))
        val backdropMatch = Regex("""background-image:url\((https?://[^)]+)\)""").find(nextF)?.groupValues?.getOrNull(1)
            ?: Regex("""background-image:url\((https?://[^)]+)\)""").find(res.text)?.groupValues?.getOrNull(1)
        val backdrop = normalizePosterImage(jsonStr(movieObj, "thumbnail"))
            ?: normalizePosterImage(backdropMatch)
            ?: poster

        val tmdbId = jsonStr(movieObj, "tmdb_id").toIntOrNull()
            ?: movieObj.optInt("tmdb_id", 0)
        val imdbId = jsonStr(movieObj, "imdb_id").takeIf { it.startsWith("tt") } ?: ""

        val tags = mutableListOf<String>()
        jsonStr(movieObj, "quality").takeIf { it.isNotBlank() }?.let { tags.add(it) }
        jsonStr(movieObj, "language").takeIf { it.isNotBlank() }?.let { tags.add(it) }
        val cats = movieObj.optJSONArray("categories")
        if (cats != null) {
            for (i in 0 until cats.length()) {
                val catObj = cats.optJSONObject(i) ?: continue
                val cname = jsonStr(catObj, "name")
                if (cname.isNotBlank()) tags.add(cname)
            }
        }

        // Fetch all episode rows across every Rophim server (Phụ đề, Thuyết Minh, Lồng Tiếng, ...)
        var epArray = JSONArray()
        if (movieId > 0) {
            val epUrl = "$mainUrl/baseapi/api/v1/episodes/by-idMovie/$movieId"
            val epRes = httpGetUrl(epUrl)
            if (epRes.code in 200..299 && epRes.text.trimStart().startsWith("[")) {
                epArray = runCatching { JSONArray(epRes.text) }.getOrNull() ?: JSONArray()
            } else {
                val directEpUrl = "$EMBED_BASE/api/v1/episodes/by-idMovie/$movieId"
                val dRes = httpGetUrl(directEpUrl, rophimHeaders(detailUrl))
                if (dRes.code in 200..299 && dRes.text.trimStart().startsWith("[")) {
                    epArray = runCatching { JSONArray(dRes.text) }.getOrNull() ?: JSONArray()
                }
            }
        }

        if (!isSeries) {
            val epServers = JSONArray()
            for (i in 0 until epArray.length()) {
                val ep = epArray.optJSONObject(i) ?: continue
                val epId = ep.optInt("id", 0)
                if (epId <= 0) continue
                epServers.put(
                    JSONObject().apply {
                        put("id", epId)
                        put("server", ep.optString("server", "Server #${i + 1}").trim().ifBlank { "Server #${i + 1}" })
                        put("name", ep.optString("name", "Full").trim())
                    }
                )
            }

            val payload = JSONObject().apply {
                put("movieId", movieId)
                put("slug", slug)
                put("tmdbId", tmdbId)
                put("imdbId", imdbId)
                put("type", "movie")
                put("title", vnTitle.ifBlank { originTitle })
                put("originName", originTitle)
                put("year", year ?: 0)
                put("epServers", epServers)
            }.toString()

            return newMovieLoadResponse(displayTitle, detailUrl, TvType.Movie, payload) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.duration = durationMin
                this.tags = tags
            }
        } else {
            // Group by (seasonNumber, episodeNumber) while preserving ALL Rophim servers per episode
            data class EpGroup(
                val season: Int,
                val episode: Int,
                var label: String,
                var poster: String?,
                val servers: MutableList<JSONObject> = mutableListOf()
            )

            val grouped = LinkedHashMap<Pair<Int, Int>, EpGroup>()
            val perServerSeq = HashMap<String, Int>()

            for (i in 0 until epArray.length()) {
                val ep = epArray.optJSONObject(i) ?: continue
                val epId = ep.optInt("id", 0)
                if (epId <= 0) continue
                val serverName = ep.optString("server", "Rophim").trim().ifBlank { "Rophim" }
                val seasonNum = ep.optInt("season_number", 1).let { if (it > 0) it else 1 }
                val seqKey = "$seasonNum:$serverName"
                val nextIdx = (perServerSeq[seqKey] ?: 0) + 1
                perServerSeq[seqKey] = nextIdx

                val epNum = parseEpisodeNumber(ep, nextIdx)
                val epName = ep.optString("name", "Tập $epNum").trim().ifBlank { "Tập $epNum" }
                val epPoster = normalizePosterImage(ep.optString("poster", ""))

                val key = seasonNum to epNum
                val grp = grouped.getOrPut(key) {
                    EpGroup(seasonNum, epNum, epName, epPoster)
                }
                if (grp.poster.isNullOrBlank() && !epPoster.isNullOrBlank()) grp.poster = epPoster
                if (grp.servers.none { it.optInt("id", 0) == epId }) {
                    grp.servers.add(
                        JSONObject().apply {
                            put("id", epId)
                            put("server", serverName)
                            put("name", epName)
                        }
                    )
                }
            }

            val episodes = grouped.values
                .sortedWith(compareBy<EpGroup> { it.season }.thenBy { it.episode })
                .map { grp ->
                    val arr = JSONArray()
                    grp.servers.forEach { arr.put(it) }
                    val epPayload = JSONObject().apply {
                        put("movieId", movieId)
                        put("slug", slug)
                        put("tmdbId", tmdbId)
                        put("imdbId", imdbId)
                        put("type", "tv")
                        put("s", grp.season)
                        put("e", grp.episode)
                        put("title", vnTitle.ifBlank { originTitle })
                        put("originName", originTitle)
                        put("year", year ?: 0)
                        put("epServers", arr)
                    }.toString()

                    newEpisode(epPayload) {
                        this.name = grp.label
                        this.season = grp.season
                        this.episode = grp.episode
                        this.posterUrl = grp.poster ?: poster
                    }
                }

            return newTvSeriesLoadResponse(displayTitle, detailUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.tags = tags
            }
        }
    }

    // =========================================================================
    // TMDB Lookup + Auto-load 02 Vietnamese & 01 English Subtitles
    // (OpenSubtitles + SubDL)
    // =========================================================================

    private data class SubtitleCandidate(
        val source: String,
        val langCode: String,
        val langLabel: String,
        val url: String,
        val releaseHint: String,
        val isHi: Boolean = false
    )

    private suspend fun tmdbGet(path: String): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        for (k in tmdbHosts.indices) {
            val hi = (tmdbPrefer + k) % tmdbHosts.size
            val host = tmdbHosts[hi]
            for (apiKey in tmdbKeys) {
                val res = runCatching {
                    app.get(
                        "$host$path${sep}api_key=$apiKey",
                        headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                        timeout = 8L
                    ).text
                }.getOrNull()
                if (!res.isNullOrBlank()) {
                    val json = runCatching { JSONObject(res) }.getOrNull()
                    if (json != null && !json.has("status_code")) {
                        tmdbPrefer = hi
                        return json
                    }
                }
            }
        }
        return null
    }

    private suspend fun findTmdbIdByTitle(
        originName: String,
        title: String,
        year: Int?,
        isTv: Boolean
    ): Int {
        val queryTitle = originName.ifBlank { title }.trim()
        if (queryTitle.isBlank()) return 0
        val cacheKey = "${if (isTv) "tv" else "movie"}:$queryTitle:${year ?: 0}"
        tmdbSearchCache[cacheKey]?.let { return it }

        val mediaType = if (isTv) "tv" else "movie"
        val enc = URLEncoder.encode(queryTitle, "UTF-8")
        val yearParam = if (year != null && year > 1900) {
            if (isTv) "&first_air_date_year=$year" else "&year=$year"
        } else ""
        val withYear = if (year != null && year > 1900) {
            tmdbGet("/search/$mediaType?query=$enc$yearParam")
        } else null
        val firstWithYear = withYear?.optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0
        val id = if (firstWithYear > 0) {
            firstWithYear
        } else {
            tmdbGet("/search/$mediaType?query=$enc")?.optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0
        }
        if (id > 0) tmdbSearchCache[cacheKey] = id
        return id
    }

    private suspend fun resolveImdbId(tmdbId: Int, isTv: Boolean): String {
        if (tmdbId <= 0) return ""
        imdbCache[tmdbId]?.let { return it }
        val mediaType = if (isTv) "tv" else "movie"
        val details = tmdbGet("/$mediaType/$tmdbId?append_to_response=external_ids") ?: return ""
        val imdbId = details.optString("imdb_id", "").ifBlank {
            details.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
        }.trim()
        if (imdbId.startsWith("tt")) imdbCache[tmdbId] = imdbId
        return imdbId
    }

    private fun appendSubExtFragment(url: String, formatHint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass") || lower.contains(".ssa")) {
            return url
        }
        val cleanExt = when (formatHint.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$cleanExt"
    }

    private object SubdlLoopbackProxy {
        data class Entry(
            val zipUrl: String,
            val isTv: Boolean,
            val season: Int?,
            val episode: Int?,
            val ua: String
        )

        private var serverSocket: ServerSocket? = null
        private var port: Int = -1
        private val seq = AtomicInteger(0)
        private val entries = ConcurrentHashMap<String, Entry>()
        private val memCache = ConcurrentHashMap<String, Pair<String, ByteArray>>()

        @Synchronized
        fun ensureStarted(): Int {
            if (port > 0 && serverSocket?.isClosed == false) return port
            return runCatching {
                val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
                serverSocket = ss
                port = ss.localPort
                Thread {
                    while (!ss.isClosed) {
                        try {
                            val client = ss.accept()
                            Thread { handleClient(client) }.apply { isDaemon = true }.start()
                        } catch (_: Exception) {
                            if (ss.isClosed) break
                        }
                    }
                }.apply { isDaemon = true }.start()
                port
            }.getOrDefault(-1)
        }

        fun register(zipUrl: String, isTv: Boolean, season: Int?, episode: Int?, ua: String): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 200) entries.clear()
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(zipUrl, isTv, season, episode, ua)
            return "http://127.0.0.1:$p/subdl/$token.srt"
        }

        private fun handleClient(socket: Socket) {
            try {
                socket.soTimeout = 15_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = requestLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val token = Regex("""/subdl/(\d+)\.srt""").find(parts.getOrNull(1) ?: "")?.groupValues?.getOrNull(1)
                val entry = token?.let { entries[it] }
                val out = socket.getOutputStream()
                if (token == null || entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val resolved = memCache[token] ?: fetchAndUnzip(entry)?.also {
                    if (memCache.size >= 12) memCache.clear()
                    memCache[token] = it
                }
                if (resolved == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val (mime, bytes) = resolved
                val header = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(bytes)
                out.flush()
            } catch (_: Exception) {
            } finally {
                try { socket.close() } catch (_: Exception) { }
            }
        }

        private fun fetchAndUnzip(entry: Entry): Pair<String, ByteArray>? {
            val zipBytes = downloadBlocking(
                entry.zipUrl,
                mapOf("User-Agent" to entry.ua, "Referer" to "https://subdl.com/", "Accept" to "*/*")
            ) ?: return null
            if (zipBytes.isEmpty()) return null
            if (zipBytes.size >= 4 && zipBytes[0] == 0x50.toByte() && zipBytes[1] == 0x4B.toByte()) {
                val validExts = listOf(".srt", ".vtt", ".ass", ".ssa")
                val collected = mutableListOf<Pair<String, ByteArray>>()
                ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                    var ze = zis.nextEntry
                    while (ze != null) {
                        val name = ze.name ?: ""
                        val lower = name.lowercase()
                        if (!ze.isDirectory && !lower.contains("__macosx/") && validExts.any { lower.endsWith(it) }) {
                            val data = zis.readBytes()
                            if (data.isNotEmpty()) collected.add(name to data)
                        }
                        zis.closeEntry()
                        ze = zis.nextEntry
                    }
                }
                if (collected.isEmpty()) return null
                val best = collected.sortedWith(
                    compareBy<Pair<String, ByteArray>>(
                        { if (entry.isTv && !matchesEpisodeHint(it.first, entry.season, entry.episode)) 1 else 0 },
                        {
                            val l = it.first.lowercase()
                            when {
                                l.endsWith(".srt") -> 0
                                l.endsWith(".vtt") -> 1
                                else -> 2
                            }
                        }
                    )
                ).first()
                val mime = if (best.first.lowercase().endsWith(".vtt")) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
                return mime to best.second
            }
            val head = zipBytes.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<!doctype", true) || head.startsWith("<html", true)) return null
            val mime = if (head.contains("WEBVTT", true)) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
            return mime to zipBytes
        }

        private fun matchesEpisodeHint(fileName: String, season: Int?, episode: Int?): Boolean {
            if (season == null || episode == null) return true
            val lower = fileName.lowercase()
            val s2 = season.toString().padStart(2, '0')
            val e2 = episode.toString().padStart(2, '0')
            return listOf("s${s2}e${e2}", "s${season}e${e2}", "s${s2}e${episode}", "${season}x${e2}", "${s2}x${e2}", "episode.${e2}", "ep${e2}")
                .any { lower.contains(it) }
        }

        private fun downloadBlocking(urlStr: String, headers: Map<String, String>): ByteArray? {
            var current = urlStr
            for (hop in 0..3) {
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(current).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 12_000
                        readTimeout = 12_000
                        requestMethod = "GET"
                        headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim()
                        if (!loc.isNullOrBlank()) {
                            current = if (loc.startsWith("http", true)) loc else URL(URL(current), loc).toString()
                            continue
                        }
                    }
                    if (code in 200..299) return conn.inputStream.use { it.readBytes() }
                    return null
                } catch (_: Exception) {
                    return null
                } finally {
                    conn?.disconnect()
                }
            }
            return null
        }
    }

    private suspend fun queryOpenSubtitlesRest(
        imdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?
    ): List<SubtitleCandidate> {
        if (!imdbId.startsWith("tt")) return emptyList()
        val cleanId = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
        val headers = mapOf("User-Agent" to "trailers.to-UA", "X-User-Agent" to "trailers.to-UA")
        return listOf("vie" to "vi", "eng" to "en").amap { (subLang, code) ->
            val out = mutableListOf<SubtitleCandidate>()
            runCatching {
                val url = if (isTv && season != null && episode != null) {
                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanId/season-$season/sublanguageid-$subLang"
                } else {
                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$subLang"
                }
                val res = app.get(url, headers = headers, timeout = 8L).text.trim()
                if (!res.startsWith("[")) return@runCatching
                val arr = JSONArray(res)
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedWith(
                        compareBy<JSONObject>(
                            { if (it.optString("SubHearingImpaired", "0") == "1") 1 else 0 },
                            { if (it.optString("SubFormat", "").lowercase() in listOf("srt", "vtt")) 0 else 1 }
                        )
                    )
                for (item in items.take(4)) {
                    val rawLink = item.optString("SubDownloadLink", "").trim()
                    if (!rawLink.startsWith("http")) continue
                    val directLink = rawLink
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    out.add(
                        SubtitleCandidate(
                            "OpenSubtitles",
                            code,
                            if (code == "vi") "Vietnamese" else "English",
                            appendSubExtFragment(directLink, item.optString("SubFormat", "srt")),
                            item.optString("MovieReleaseName", "").trim(),
                            item.optString("SubHearingImpaired", "0") == "1"
                        )
                    )
                }
            }
            out
        }.flatten()
    }

    private suspend fun queryOpenSubtitlesStremio(
        imdbId: String,
        isTv: Boolean,
        season: Int?,
        episode: Int?
    ): List<SubtitleCandidate> {
        if (!imdbId.startsWith("tt")) return emptyList()
        val url = if (isTv) {
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:${season ?: 1}:${episode ?: 1}.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }
        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val text = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 8L).text.trim()
            if (!text.startsWith("{")) return@runCatching
            val arr = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subUrl = obj.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val l = obj.optString("lang", "").lowercase()
                val rel = obj.optString("releaseGroup", obj.optString("movieReleaseName", "")).trim()
                when {
                    l == "vie" || l == "vi" -> out.add(
                        SubtitleCandidate("OpenSubtitles-V3", "vi", "Vietnamese", appendSubExtFragment(subUrl, "srt"), rel)
                    )
                    l == "eng" || l == "en" -> out.add(
                        SubtitleCandidate("OpenSubtitles-V3", "en", "English", appendSubExtFragment(subUrl, "srt"), rel)
                    )
                }
            }
        }
        return out
    }

    private suspend fun querySubdl(
        tmdbId: Int,
        imdbId: String,
        title: String,
        year: Int?,
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        apiKey: String
    ): List<SubtitleCandidate> {
        if (apiKey.isBlank()) return emptyList()
        val encKey = URLEncoder.encode(apiKey, "UTF-8")
        val idParam = when {
            imdbId.startsWith("tt") -> "imdb_id=${URLEncoder.encode(imdbId, "UTF-8")}"
            tmdbId > 0 -> "tmdb_id=$tmdbId"
            else -> "film_name=${URLEncoder.encode(title, "UTF-8")}" + if (year != null) "&year=$year" else ""
        }
        val queryUrl = if (isTv) {
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=tv&season_number=${season ?: 1}&episode_number=${episode ?: 1}&languages=VI,EN"
        } else {
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=movie&languages=VI,EN"
        }
        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val resp = app.get(
                queryUrl,
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                timeout = 10L
            )
            if (resp.code !in 200..299) return@runCatching
            val json = JSONObject(resp.text)
            if (!json.optBoolean("status", false)) return@runCatching
            val subs = json.optJSONArray("subtitles") ?: return@runCatching
            val viItems = mutableListOf<JSONObject>()
            val enItems = mutableListOf<JSONObject>()
            for (i in 0 until subs.length()) {
                val obj = subs.optJSONObject(i) ?: continue
                val l = obj.optString("language", "").lowercase()
                if (l.contains("vietnam") || l == "vi" || l == "vie") viItems.add(obj)
                else if (l.contains("english") || l == "en" || l == "eng") enItems.add(obj)
            }
            for ((langInfo, list) in listOf(
                ("vi" to "Vietnamese") to viItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(3),
                ("en" to "English") to enItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(2)
            )) {
                for (item in list) {
                    val rawPath = item.optString("url", "").trim()
                    if (rawPath.isBlank()) continue
                    val fullZipUrl = when {
                        rawPath.startsWith("http", true) -> rawPath
                        rawPath.startsWith("/") -> "https://dl.subdl.com$rawPath"
                        else -> "https://dl.subdl.com/$rawPath"
                    }
                    val proxyUrl = SubdlLoopbackProxy.register(fullZipUrl, isTv, season, episode, ua) ?: continue
                    out.add(
                        SubtitleCandidate(
                            "SubDL",
                            langInfo.first,
                            langInfo.second,
                            proxyUrl,
                            item.optString("release_name", item.optString("name", "")).trim(),
                            item.optBoolean("hi", false)
                        )
                    )
                }
            }
        }
        return out
    }

    /**
     * Tự động nạp đúng 02 phụ đề Tiếng Việt + 01 phụ đề Tiếng Anh từ OpenSubtitles & SubDL
     */
    private suspend fun autoLoadExactSubtitles(
        tmdbIdInput: Int,
        imdbIdInput: String,
        title: String,
        originName: String,
        year: Int?,
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        var tmdbId = tmdbIdInput
        var imdbId = imdbIdInput
        if (imdbId.isBlank() && tmdbId <= 0) {
            tmdbId = findTmdbIdByTitle(originName, title, year, isTv)
        }
        if (imdbId.isBlank() && tmdbId > 0) {
            imdbId = resolveImdbId(tmdbId, isTv)
        }

        val subdlKey = resolveSubdlApiKey()
        ClipboardLogger.logAndCopy(
            "SubLookup",
            "TMDB=$tmdbId IMDb=${imdbId.ifBlank { "none" }} Title='${originName.ifBlank { title }}' SubDL=${if (subdlKey.isNotBlank()) "ON" else "OFF"}"
        )

        val searchTitle = originName.ifBlank { title }
        val rawCandidates = listOf(0, 1, 2).amap { idx ->
            when (idx) {
                0 -> queryOpenSubtitlesRest(imdbId, isTv, season, episode)
                1 -> queryOpenSubtitlesStremio(imdbId, isTv, season, episode)
                else -> querySubdl(tmdbId, imdbId, searchTitle, year, isTv, season, episode, subdlKey)
            }
        }.flatten()

        val seenUrls = HashSet<String>()
        val deduped = rawCandidates.filter { seenUrls.add(it.url) }

        val viAll = deduped.filter { it.langCode == "vi" }.sortedBy { if (it.isHi) 1 else 0 }
        val selectedVi = mutableListOf<SubtitleCandidate>()
        viAll.firstOrNull { it.source == "SubDL" }?.let { selectedVi.add(it) }
        viAll.firstOrNull { it.source.startsWith("OpenSubtitles") }?.let { selectedVi.add(it) }
        for (cand in viAll) {
            if (selectedVi.size >= 2) break
            if (selectedVi.none { it.url == cand.url }) selectedVi.add(cand)
        }

        val selectedEn = deduped.filter { it.langCode == "en" }.sortedBy { if (it.isHi) 1 else 0 }.take(1)

        var count = 0
        for ((idx, cand) in selectedVi.withIndex()) {
            val hint = if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(24)})" else ""
            subtitleCallback.invoke(SubtitleFile("Tiếng Việt #${idx + 1} • ${cand.source}$hint", cand.url))
            count++
        }
        for (cand in selectedEn) {
            val hint = if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(24)})" else ""
            subtitleCallback.invoke(SubtitleFile("English #1 • ${cand.source}$hint", cand.url))
            count++
        }
        ClipboardLogger.logAndCopy("Subtitles", "Đã tự động nạp ${selectedVi.size}/2 VI + ${selectedEn.size}/1 EN")
        return count
    }

    // =========================================================================
    // M3U8 Quality Splitter & Embed Extractor (Strictly Rophim's Servers Only)
    // =========================================================================

    private fun qualityFromHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1440 -> Qualities.P1440.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        height >= 240 -> Qualities.P240.value
        else -> Qualities.Unknown.value
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String =
        if (relative.startsWith("http", true)) relative
        else runCatching { URL(URL(baseUrl), relative).toString() }.getOrDefault(relative)

    private data class HlsVariant(val height: Int, val bandwidth: Long, val label: String, val url: String)

    private suspend fun parseHlsVariants(
        masterUrl: String,
        headers: Map<String, String>
    ): List<HlsVariant> {
        val res = httpGetUrl(masterUrl, headers = headers, timeoutSec = 10L, useRelay = true, useProxy = true)
        if (res.code !in 200..299 || !res.text.contains("#EXT-X-STREAM-INF")) return emptyList()
        val variants = mutableListOf<HlsVariant>()
        val lines = res.text.lines()
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF:")) continue
            val nextLine = lines.drop(i + 1).firstOrNull {
                val t = it.trim()
                t.isNotEmpty() && !t.startsWith("#")
            }?.trim() ?: continue
            val height = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val bandwidth = Regex("""BANDWIDTH=(\d+)""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
            val qLabel = when {
                height >= 2160 -> "4K 2160p"
                height > 0 -> "${height}p"
                bandwidth > 0 -> "${bandwidth / 1000}kbps"
                else -> "Variant"
            }
            variants.add(HlsVariant(height, bandwidth, qLabel, resolveRelativeUrl(masterUrl, nextLine)))
        }
        return variants.sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })
    }

    private suspend fun emitStreamWithQualities(
        serverLabel: String,
        rawUrl: String,
        linkType: ExtractorLinkType,
        refererUrl: String,
        headers: Map<String, String>,
        qualityHint: Int,
        seenUrls: MutableSet<String>,
        linkLock: Any,
        callback: (ExtractorLink) -> Unit
    ): Int {
        if (blockedHostRegex.containsMatchIn(rawUrl)) return 0
        val shouldEmitMaster = synchronized(linkLock) { seenUrls.add(rawUrl) }
        if (!shouldEmitMaster) return 0

        var emitted = 0
        val masterLink = newExtractorLink(
            source = this.name,
            name = "$serverLabel • Auto",
            url = rawUrl,
            type = linkType
        ) {
            this.referer = refererUrl
            this.quality = qualityHint
            this.headers = headers
        }
        synchronized(linkLock) {
            callback.invoke(masterLink)
        }
        emitted++

        if (linkType == ExtractorLinkType.M3U8) {
            val variants = parseHlsVariants(rawUrl, headers)
            for (v in variants) {
                val shouldEmitVariant = synchronized(linkLock) { seenUrls.add(v.url) }
                if (!shouldEmitVariant) continue
                val variantLink = newExtractorLink(
                    source = this.name,
                    name = "$serverLabel • ${v.label}",
                    url = v.url,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = refererUrl
                    this.quality = qualityFromHeight(v.height)
                    this.headers = headers
                }
                synchronized(linkLock) {
                    callback.invoke(variantLink)
                }
                emitted++
            }
        }
        return emitted
    }

    private data class SniffedStream(
        val url: String,
        val linkType: ExtractorLinkType,
        val workingHeaders: Map<String, String>,
        val subs: List<String>
    )

    private fun probeStreamBlocking(rawUrl: String, referer: String): Pair<ExtractorLinkType?, Map<String, String>> {
        val origin = runCatching {
            val u = URL(referer)
            "${u.protocol}://${u.host}"
        }.getOrDefault(EMBED_BASE)

        val hdrCandidates = listOf(
            mapOf("User-Agent" to ua, "Referer" to referer, "Origin" to origin, "Accept" to "*/*"),
            mapOf("User-Agent" to ua, "Referer" to "$mainUrl/", "Origin" to mainUrl, "Accept" to "*/*"),
            mapOf("User-Agent" to ua, "Accept" to "*/*")
        ).distinct()

        val isMp4 = Regex("""\.mp4(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
        val client = getOkHttpClient(resolveProxySpec())

        for (baseHdrs in hdrCandidates) {
            val probeHdrs = if (isMp4) baseHdrs + ("Range" to "bytes=0-1023") else baseHdrs
            try {
                val reqBuilder = Request.Builder().url(rawUrl)
                probeHdrs.forEach { (k, v) -> reqBuilder.header(k, v) }
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    val ct = (resp.header("Content-Type") ?: "").lowercase()
                    if (code in 200..299 || code == 206) {
                        val head = resp.body?.byteStream()?.use { stream ->
                            val buf = ByteArray(1024)
                            val n = stream.read(buf)
                            if (n > 0) String(buf, 0, n, Charsets.UTF_8).trimStart() else ""
                        } ?: ""
                        if (head.startsWith("<!doctype", true) || head.startsWith("<html", true) || head.startsWith("{")) {
                            return@use
                        }
                        val type = when {
                            head.contains("#EXTM3U") || ct.contains("mpegurl") || rawUrl.contains(".m3u8", true) -> ExtractorLinkType.M3U8
                            head.contains("<MPD", true) || ct.contains("dash+xml") || rawUrl.contains(".mpd", true) -> ExtractorLinkType.DASH
                            ct.contains("video/") || isMp4 -> ExtractorLinkType.VIDEO
                            else -> null
                        }
                        if (type != null) return type to baseHdrs
                    }
                }
            } catch (_: Exception) { }
        }
        return null to emptyMap()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffEmbedPage(pageUrl: String, refererUrl: String, timeoutMs: Long = 14_000L): SniffedStream? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity
                val ctx = resolveAppContext()
                if (ctx == null) {
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val capturedSubs = Collections.synchronizedSet(LinkedHashSet<String>())
                    val probed = Collections.synchronizedSet(HashSet<String>())

                    var timeoutRunnable: Runnable? = null
                    var tapRunnable: Runnable? = null

                    fun finish(res: SniffedStream?) {
                        if (!finished.compareAndSet(false, true)) return
                        timeoutRunnable?.let { handler.removeCallbacks(it) }
                        tapRunnable?.let { handler.removeCallbacks(it) }
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) { }
                        cont.resume(res)
                    }

                    val streamRegex = Regex("""\.(m3u8|mpd|mp4)(\?|$|#)|master\.txt|/playlist(\?|$)|/manifest(\?|$)""", RegexOption.IGNORE_CASE)
                    val ignoreRegex = Regex("""\.(ts|m4s|aac|mp3|js|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf)(\?|$)|/blank\.mp4""", RegexOption.IGNORE_CASE)
                    val subRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
                    }

                    val playJs = """
                        (function(){
                            try { window.open = function(){ return {closed:false, focus:function(){}, close:function(){}}; }; } catch(e){}
                            try {
                                var v = document.querySelector('video');
                                if (v && v.paused) { v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function(){}); }
                            } catch(e){}
                        })();
                    """.trimIndent()

                    var taps = 0
                    val scheduleTap = object : Runnable {
                        override fun run() {
                            if (finished.get()) return
                            taps++
                            try {
                                wv.evaluateJavascript(playJs, null)
                                val t = SystemClock.uptimeMillis()
                                val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                                val u = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                                wv.dispatchTouchEvent(d)
                                wv.dispatchTouchEvent(u)
                                d.recycle()
                                u.recycle()
                            } catch (_: Exception) { }
                            if (taps < 6 && !finished.get()) {
                                handler.postDelayed(this, 1800)
                            }
                        }
                    }
                    tapRunnable = scheduleTap

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", true)) return null
                            if (blockedWebViewDomains.any { u.contains(it, true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (subRegex.containsMatchIn(u) && !u.contains("thumbnails.vtt", true)) {
                                capturedSubs.add(u)
                            }
                            if (streamRegex.containsMatchIn(u) && !ignoreRegex.containsMatchIn(u) && probed.add(u)) {
                                Thread {
                                    if (finished.get()) return@Thread
                                    val (linkType, workingHdrs) = probeStreamBlocking(u, pageUrl)
                                    if (finished.get()) return@Thread
                                    if (linkType != null) {
                                        val res = SniffedStream(
                                            u,
                                            linkType,
                                            workingHdrs,
                                            synchronized(capturedSubs) { capturedSubs.toList() }
                                        )
                                        handler.post { finish(res) }
                                    }
                                }.apply { isDaemon = true }.start()
                            }
                            return null
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (finished.get()) return
                            try { wv.evaluateJavascript(playJs, null) } catch (_: Exception) { }
                            handler.postDelayed(scheduleTap, 1400)
                        }
                    }

                    val onTimeout = Runnable { finish(null) }
                    timeoutRunnable = onTimeout

                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try { act?.addContentView(wv, ViewGroup.LayoutParams(w, h)) } catch (_: Exception) { }

                    handler.postDelayed(onTimeout, timeoutMs)
                    wv.loadUrl(pageUrl, mapOf("Referer" to refererUrl))
                } catch (_: Exception) {
                    cont.resume(null)
                }
            }
        }
    }

    private data class DecodedEmbedResult(
        val epId: Int,
        val serverName: String,
        val streamUrl: String,
        val linkType: ExtractorLinkType,
        val otherServerObj: JSONObject?,
        val nativeSubs: List<Pair<String, String>>
    )

    private fun parseNativeConfigSubs(embedHtml: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val mx = Regex("""data-mx=["']([^"']+)["']""").find(embedHtml)?.groupValues?.getOrNull(1) ?: return out
        runCatching {
            val reversed = mx.reversed()
            val decodedBytes = Base64.decode(reversed, Base64.DEFAULT)
            val cfg = JSONObject(String(decodedBytes, Charsets.UTF_8))
            val subsArr = cfg.optJSONArray("subtitles") ?: return out
            for (i in 0 until subsArr.length()) {
                val sub = subsArr.optJSONObject(i) ?: continue
                val rawUrl = sub.optString("vtt_url", sub.optString("file", sub.optString("url", ""))).trim()
                val full = normalizeFullUrl(rawUrl, EMBED_BASE) ?: continue
                val label = sub.optString("label", sub.optString("lang", "Rophim Sub")).trim().ifBlank { "Rophim Sub" }
                out.add(label to appendSubExtFragment(full, "vtt"))
            }
        }
        return out
    }

    private fun parseVarJsonObject(html: String, varName: String): JSONObject? {
        val m = Regex("""var\s+$varName\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(html) ?: return null
        return runCatching { JSONObject(m.groupValues[1]) }.getOrNull()
    }

    private fun resolveEmbedJsonToStream(epObj: JSONObject): Pair<String, ExtractorLinkType> {
        val enc = epObj.optString("encrypted_url", "").trim()
        val direct = epObj.optString("link", "").trim()
        val typeHint = epObj.optString("type", "").lowercase()
        val decrypted = if (enc.isNotBlank()) hexXorDecrypt(enc, XOR_KEY).trim() else ""
        val rawStream = decrypted.ifBlank { direct }
        val normalized = normalizeFullUrl(rawStream, EMBED_BASE) ?: rawStream
        val linkType = when {
            normalized.contains(".mpd", true) -> ExtractorLinkType.DASH
            normalized.contains(".mp4", true) && !normalized.contains(".m3u8", true) -> ExtractorLinkType.VIDEO
            typeHint == "m3u8" || normalized.contains(".m3u8", true) -> ExtractorLinkType.M3U8
            else -> ExtractorLinkType.M3U8
        }
        return normalized to linkType
    }

    // =========================================================================
    // loadLinks: Strictly Rophim's Own Servers + Auto 2 VI / 1 EN Subtitles
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("Start", "Rophim loadLinks (Rophim-Only Servers): $data")

        val meta = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val movieId = meta.optInt("movieId", 0)
        val tmdbId = meta.optInt("tmdbId", 0)
        val imdbId = meta.optString("imdbId", "")
        val type = meta.optString("type", "movie")
        val isTv = type == "tv"
        val s = meta.optInt("s", 1)
        val e = meta.optInt("e", 1)
        val title = meta.optString("title", "")
        val originName = meta.optString("originName", "")
        val year = meta.optInt("year", 0).takeIf { it > 1900 }

        // 1. Tự động load 02 phụ đề Việt + 01 phụ đề Anh từ OpenSubtitles & SubDL
        val subCount = AtomicInteger(
            autoLoadExactSubtitles(tmdbId, imdbId, title, originName, year, isTv, s, e, subtitleCallback)
        )

        val epServersArr = meta.optJSONArray("epServers") ?: JSONArray()
        data class RophimServerItem(val epId: Int, val serverName: String)

        val serverQueue = mutableListOf<RophimServerItem>()
        for (i in 0 until epServersArr.length()) {
            val obj = epServersArr.optJSONObject(i) ?: continue
            val epId = obj.optInt("id", 0)
            if (epId <= 0) continue
            val srvName = obj.optString("server", "Server #${i + 1}").trim().ifBlank { "Server #${i + 1}" }
            serverQueue.add(RophimServerItem(epId, srvName))
        }

        if (serverQueue.isEmpty() && movieId > 0) {
            val epRes = httpGetUrl("$mainUrl/baseapi/api/v1/episodes/by-idMovie/$movieId")
            if (epRes.code in 200..299 && epRes.text.trimStart().startsWith("[")) {
                val arr = runCatching { JSONArray(epRes.text) }.getOrNull() ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val ep = arr.optJSONObject(i) ?: continue
                    val epId = ep.optInt("id", 0)
                    if (epId > 0) {
                        serverQueue.add(RophimServerItem(epId, ep.optString("server", "Rophim")))
                    }
                }
            }
        }

        if (serverQueue.isEmpty()) {
            ClipboardLogger.logAndCopy("Failed", "Không tìm thấy episode/server nào từ Rophim (movieId=$movieId)")
            return false
        }

        ClipboardLogger.logAndCopy("RophimServers", "Phát hiện ${serverQueue.size} server Rophim: ${serverQueue.joinToString { it.serverName }}")

        val linkLock = Any()
        val seenUrls = Collections.synchronizedSet(HashSet<String>())
        val seenSubs = Collections.synchronizedSet(HashSet<String>())
        val seenEpIds = Collections.synchronizedSet(HashSet<Int>())
        val totalLinks = AtomicInteger(0)
        val workingServers = AtomicInteger(0)
        val regionWarningLogged = AtomicBoolean(false)

        serverQueue.forEach { seenEpIds.add(it.epId) }

        val embedResults = serverQueue.amap { item ->
            val embedUrl = "$EMBED_BASE/embed/${item.epId}"
            val res = httpGetUrl(embedUrl, rophimHeaders("$mainUrl/"))
            if (res.code !in 200..299 || res.text.isBlank() || isCloudflareChallengeText(res.text)) {
                ClipboardLogger.logAndCopy("Embed Fallback", "HTTP ${res.code} -> WebView sniff $embedUrl (${item.serverName})")
                val sniffed = sniffEmbedPage(embedUrl, "$mainUrl/", 14_000L)
                return@amap if (sniffed != null) {
                    DecodedEmbedResult(item.epId, item.serverName, sniffed.url, sniffed.linkType, null, emptyList())
                } else null
            }
            val nativeSubs = parseNativeConfigSubs(res.text)
            val epJson = parseVarJsonObject(res.text, "episode")
            val otherJson = parseVarJsonObject(res.text, "otherServer")

            if (epJson != null) {
                val (streamUrl, linkType) = resolveEmbedJsonToStream(epJson)
                if (streamUrl.startsWith("http", true)) {
                    DecodedEmbedResult(item.epId, item.serverName, streamUrl, linkType, otherJson, nativeSubs)
                } else {
                    val sniffed = sniffEmbedPage(embedUrl, "$mainUrl/", 14_000L)
                    if (sniffed != null) {
                        DecodedEmbedResult(item.epId, item.serverName, sniffed.url, sniffed.linkType, otherJson, nativeSubs)
                    } else null
                }
            } else {
                val sniffed = sniffEmbedPage(embedUrl, "$mainUrl/", 14_000L)
                if (sniffed != null) {
                    DecodedEmbedResult(item.epId, item.serverName, sniffed.url, sniffed.linkType, otherJson, nativeSubs)
                } else null
            }
        }.filterNotNull().toMutableList()

        // Include any extra otherServer advertised inside embed HTML if not already queued
        val extraResults = mutableListOf<DecodedEmbedResult>()
        for (res in embedResults) {
            val other = res.otherServerObj ?: continue
            val otherId = other.optInt("id", 0)
            if (otherId > 0 && seenEpIds.add(otherId)) {
                val srv = other.optString("server", "Server Backup").trim().ifBlank { "Server Backup" }
                val (otherUrl, otherType) = resolveEmbedJsonToStream(other)
                if (otherUrl.startsWith("http", true)) {
                    extraResults.add(DecodedEmbedResult(otherId, srv, otherUrl, otherType, null, emptyList()))
                }
            }
        }
        embedResults.addAll(extraResults)

        embedResults.amap { dec ->
            for ((subLabel, subUrl) in dec.nativeSubs) {
                if (seenSubs.add(subUrl)) {
                    synchronized(linkLock) {
                        subtitleCallback.invoke(SubtitleFile("Rophim • $subLabel", subUrl))
                    }
                    subCount.incrementAndGet()
                }
            }

            val streamUrl = dec.streamUrl
            val isDirectMedia = streamUrl.contains(".m3u8", true) ||
                streamUrl.contains(".mpd", true) ||
                streamUrl.contains(".mp4", true)

            if (isDirectMedia) {
                val (probedType, probedHdrs) = probeStreamBlocking(streamUrl, "$EMBED_BASE/")
                val finalType = probedType ?: dec.linkType
                val finalHdrs = if (probedHdrs.isNotEmpty()) {
                    probedHdrs
                } else {
                    if (regionWarningLogged.compareAndSet(false, true)) {
                        ClipboardLogger.logAndCopy(
                            "CDN Hint",
                            "Stream ${streamUrl.take(70)} có thể bị giới hạn vùng (lỗi 232011 / 404 ngoài VN); vẫn giữ link Auto cho ExoPlayer/Proxy."
                        )
                    }
                    mapOf("User-Agent" to ua, "Referer" to "$EMBED_BASE/", "Origin" to EMBED_BASE, "Accept" to "*/*")
                }

                val refHdr = finalHdrs["Referer"] ?: "$EMBED_BASE/"
                val added = emitStreamWithQualities(
                    "Rophim • ${dec.serverName}",
                    streamUrl,
                    finalType,
                    refHdr,
                    finalHdrs,
                    Qualities.P1080.value,
                    seenUrls,
                    linkLock,
                    callback
                )
                if (added > 0) {
                    totalLinks.addAndGet(added)
                    workingServers.incrementAndGet()
                    ClipboardLogger.logAndCopy("Stream OK", "${dec.serverName} -> $added chất lượng ($streamUrl)")
                }
            } else {
                // External iframe embed returned inside Rophim's own episode payload
                val sniffed = sniffEmbedPage(streamUrl, "$EMBED_BASE/", 14_000L)
                if (sniffed != null) {
                    val refHdr = sniffed.workingHeaders["Referer"] ?: streamUrl
                    val added = emitStreamWithQualities(
                        "Rophim • ${dec.serverName}",
                        sniffed.url,
                        sniffed.linkType,
                        refHdr,
                        sniffed.workingHeaders,
                        Qualities.P1080.value,
                        seenUrls,
                        linkLock,
                        callback
                    )
                    if (added > 0) {
                        totalLinks.addAndGet(added)
                        workingServers.incrementAndGet()
                        ClipboardLogger.logAndCopy("Embed OK", "${dec.serverName} -> $added luồng (${sniffed.url})")
                    }
                }
            }
        }

        val finalLinks = totalLinks.get()
        ClipboardLogger.logAndCopy(
            if (finalLinks > 0) "Done" else "Failed",
            "Đã nạp $finalLinks luồng từ ${workingServers.get()} server Rophim & ${subCount.get()} phụ đề."
        )
        return finalLinks > 0
    }
}
