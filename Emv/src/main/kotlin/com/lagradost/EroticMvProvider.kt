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
import com.lagradost.cloudstream3.utils.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Plugin EroticMV (eroticmv.com) cho CloudStream 4.5.2 (18+):
 * - Giải mã chính xác `vidorev_jav_js_object.single_video_url` (Base64 + hậu tố .m3u8) và `og:video`.
 * - Hỗ trợ tách chất lượng HLS nếu có master playlist & phát ổn định playlist `.png`-TS của data.eroticmvs.com.
 * - Tự động vượt HTTP 403/Cloudflare bằng WebView Session + hỗ trợ Proxy / Relay.
 * - Tự động sao chép log đầy đủ vào Clipboard qua EmvLog.
 * - Tự động nạp 02 phụ đề Việt + 01 phụ đề Anh (OpenSubtitles + SubDL) theo IMDb ID trên trang.
 */
class EroticMvProvider : MainAPI() {
    override var mainUrl = "https://eroticmv.com"
    override var name = "EroticMV"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.NSFW)

    private val chromeUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val blockedDomains = listOf(
        "scripts.eroticmv.com/api/spots", "scripts.eroticmv.com/hasa", "exoclick",
        "juicyads", "trafficjunky", "popads.net", "onclickads", "adsterra",
        "doubleclick.net", "googlesyndication.com", "google-analytics.com", "googletagmanager.com"
    )

    @Volatile
    private var cachedProxySpec: String = ""

    @Volatile
    private var cachedClient: OkHttpClient? = null

    @Volatile
    private var webViewUa: String? = null

    @Volatile
    private var preferWebView: Boolean = false

    private val cfBypassLogOnce = AtomicBoolean(false)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "EroticMV • Mới Nhất",
        "$mainUrl/category/genre/asian-erotica/" to "EroticMV • Asian Erotica",
        "$mainUrl/category/genre/classic-erotica/" to "EroticMV • Classic Erotica",
        "$mainUrl/category/genre/newage-erotica/" to "EroticMV • New Age Erotica",
        "$mainUrl/category/country/korea/" to "EroticMV • Korea",
        "$mainUrl/category/country/japan/" to "EroticMV • Japan",
        "$mainUrl/category/country/philippines/" to "EroticMV • Philippines",
        "$mainUrl/category/country/usa/" to "EroticMV • USA",
        "$mainUrl/category/country/france/" to "EroticMV • France",
        "$mainUrl/category/country/italy/" to "EroticMV • Italy",
        "$mainUrl/category/decades/2020s/" to "EroticMV • 2020s",
        "$mainUrl/category/decades/1990s/" to "EroticMV • 1990s",
        "$mainUrl/category/decades/1980s/" to "EroticMV • 1980s",
        "$mainUrl/category/decades/1970s/" to "EroticMV • 1970s"
    )

    // =========================================================================
    // Settings, Proxy/Relay HTTP Client & WebView Anti-403 Cloudflare Session
    // =========================================================================

    private fun resolveAppContext(): Context? {
        EmvPrefs.getAppContext()?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    private fun getSetting(key: String): String {
        val ctx = resolveAppContext() ?: return ""
        return runCatching {
            EmvPrefs.prefs(ctx).getString(key, "")?.trim() ?: ""
        }.getOrDefault("")
    }

    private fun resolveRelayUrl(): String = getSetting(EmvPrefs.KEY_RELAY_URL)
    private fun resolveProxySpec(): String = getSetting(EmvPrefs.KEY_PROXY_ADDR)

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

    private fun effectiveUa(): String {
        webViewUa?.takeIf { it.isNotBlank() }?.let { return it }
        return chromeUa
    }

    private fun emvHeaders(referer: String = "$mainUrl/"): Map<String, String> {
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = effectiveUa()
        hdrs["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        hdrs["Accept-Language"] = "en-US,en;q=0.9"
        hdrs["Referer"] = referer
        val cookie = runCatching { CookieManager.getInstance().getCookie(mainUrl) ?: "" }.getOrDefault("").trim()
        if (cookie.isNotBlank()) {
            hdrs["Cookie"] = cookie
        }
        return hdrs
    }

    private fun isCloudflareChallenge(text: String): Boolean {
        if (text.isBlank()) return false
        val head = text.take(1800)
        return head.contains("Just a moment", ignoreCase = true) ||
            head.contains("cf-challenge", ignoreCase = true) ||
            head.contains("__cf_chl_", ignoreCase = true) ||
            head.contains("challenge-platform", ignoreCase = true) ||
            head.contains("Attention Required", ignoreCase = true)
    }

    private class EmvJsBridge(
        private val onResult: (String, Int, String) -> Unit
    ) {
        @JavascriptInterface
        fun deliver(reqId: String, status: Int, body: String) {
            onResult(reqId, status, body)
        }
    }

    private object EmvWebSession {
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
            provider: EroticMvProvider,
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

                wv.addJavascriptInterface(EmvJsBridge { reqId, status, body ->
                    pendingFetches.remove(reqId)?.invoke(HttpFetchResult(status, body))
                    handler.post {
                        sharedWv?.let { scheduleIdleDetach(handler, it) }
                    }
                }, "__emvBridge")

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
                            var hasSite = h.indexOf('vidorev_jav_js_object') !== -1 || h.indexOf('blog-pic') !== -1;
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
                        if (provider.blockedDomains.any { u.contains(it, true) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (!settled.get()) handler.post(poller)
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
                wv.loadUrl("${provider.mainUrl}/")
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
                            headers: { 'Accept': 'text/html,application/xhtml+xml,*/*;q=0.9' }
                        }).then(function(r){
                            return r.text().then(function(t){
                                window.__emvBridge.deliver(id, r.status || 0, t || '');
                            });
                        }).catch(function(err){
                            window.__emvBridge.deliver(id, 0, 'FETCH_ERR:' + String(err));
                        });
                    } catch(ex) {
                        window.__emvBridge.deliver(id, 0, 'JS_ERR:' + String(ex));
                    }
                })($qId, $qUrl);
            """.trimIndent()
            wv.evaluateJavascript(js, null)
        }

        suspend fun fetchUrl(
            provider: EroticMvProvider,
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
                                if (canRetryOn403 && (res.code == 403 || res.code == 0 || provider.isCloudflareChallenge(res.text))) {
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
        headers: Map<String, String> = emvHeaders(),
        timeoutSec: Long = 15L,
        useRelay: Boolean = true,
        useProxy: Boolean = true
    ): HttpFetchResult {
        val relayUrl = if (useRelay) resolveRelayUrl() else ""
        val proxySpec = if (useProxy) resolveProxySpec() else ""
        val finalUrl = if (relayUrl.isNotBlank()) applyRelayIfConfigured(rawUrl) else rawUrl
        val isEmvSite = rawUrl.startsWith(mainUrl, ignoreCase = true)

        return try {
            if (relayUrl.isBlank() && proxySpec.isBlank()) {
                if (isEmvSite && preferWebView) {
                    val wvRes = EmvWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                    if (wvRes.code in 200..299 && wvRes.text.isNotBlank() && !isCloudflareChallenge(wvRes.text)) {
                        return wvRes
                    }
                }

                val resp = app.get(finalUrl, headers = headers, timeout = timeoutSec)
                if (isEmvSite && (resp.code == 403 || resp.code == 429 || resp.code == 503 || isCloudflareChallenge(resp.text))) {
                    if (cfBypassLogOnce.compareAndSet(false, true)) {
                        EmvLog.logAndCopy("CF Bypass", "HTTP ${resp.code} -> kích hoạt WebView vượt Cloudflare cho $mainUrl...")
                    }
                    val wvRes = EmvWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 20_000L))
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
                            EmvLog.logAndCopy("HTTP Err", "${rawUrl.take(90)} -> ${e.message}")
                            cont.resume(HttpFetchResult(0, ""))
                        }
                    }.apply { isDaemon = true }.start()
                }
            }
        } catch (e: Exception) {
            if (isEmvSite && relayUrl.isBlank() && proxySpec.isBlank()) {
                val wvRes = EmvWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                if (wvRes.code in 200..299) return wvRes
            }
            EmvLog.logAndCopy("HTTP Err", "${rawUrl.take(90)} -> ${e.message}")
            HttpFetchResult(0, "")
        }
    }

    private suspend fun getDoc(url: String, referer: String = "$mainUrl/"): Document? {
        val res = httpGetUrl(url, emvHeaders(referer))
        EmvLog.logAndCopy("HTTP", "GET $url -> HTTP ${res.code} (${res.text.length}b)")
        if (res.code !in 200..299 || res.text.isBlank()) {
            EmvLog.error("HTTP", "Lỗi HTTP ${res.code} cho $url | ${res.text.take(180)}")
            return null
        }
        return runCatching { Jsoup.parse(res.text, url) }.getOrNull()
    }

    // =========================================================================
    // HTML Parsing Helpers (VidoRev WordPress Theme)
    // =========================================================================

    private fun normalizeUrl(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val t = raw.trim()
        return when {
            t.startsWith("https://", true) || t.startsWith("http://", true) -> t
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> "$mainUrl$t"
            else -> "https://$t"
        }
    }

    private fun Element.cardPoster(): String? {
        val img = selectFirst("img") ?: return null
        val candidates = listOf("data-src", "data-lazy-src", "data-original", "data-lazy", "src")
        for (attr in candidates) {
            val v = img.attr(attr).trim()
            if (v.isNotBlank() && !v.startsWith("data:") && !v.contains("placeholder.png", true)) {
                return normalizeUrl(v)
            }
        }
        val srcset = img.attr("data-srcset").ifBlank { img.attr("srcset") }
        val firstUrl = srcset.split(",").firstOrNull()?.trim()?.split(" ")?.firstOrNull()
        return normalizeUrl(firstUrl)
    }

    private val skipPath = Regex(
        """^/(?:category|tag|author|wp-|feed|contact|about|dmca|privacy|terms|login|register|search|page)(?:/|$)""",
        RegexOption.IGNORE_CASE
    )

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val out = mutableListOf<SearchResponse>()

        val articles = doc.select("article.post-item, article, .post-item-wrap")
        for (art in articles) {
            if (art.parents().any { it.tagName() in setOf("header", "footer", "nav") }) continue
            val linkEl = art.selectFirst("a.blog-img[href], h3.entry-title a[href], .post-title a[href], a[href]:has(img)")
                ?: continue
            val href = normalizeUrl(linkEl.attr("href")) ?: continue
            if (!href.startsWith(mainUrl, true) || href.contains("#")) continue
            val path = href.removePrefix(mainUrl)
            if (path.length < 3 || skipPath.containsMatchIn(path)) continue
            if (!seen.add(href)) continue

            val title = (
                art.selectFirst("h3.entry-title a, .post-title a")?.text()
                    ?: linkEl.attr("title").takeIf { it.isNotBlank() }
                    ?: art.selectFirst("img")?.attr("alt")
                    ?: ""
                ).trim()
            if (title.isBlank()) continue

            val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val poster = art.cardPoster()
            out += newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = poster
                this.year = year
            }
        }

        if (out.isNotEmpty()) return out

        for (a in doc.select("a[href]:has(img)")) {
            if (a.parents().any { it.tagName() in setOf("header", "footer", "nav") }) continue
            val href = normalizeUrl(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl, true) || href.contains("#")) continue
            val path = href.removePrefix(mainUrl)
            if (path.length < 3 || skipPath.containsMatchIn(path)) continue
            if (!seen.add(href)) continue
            val title = (a.attr("title").takeIf { it.isNotBlank() }
                ?: a.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.text()).trim()
            if (title.isBlank()) continue
            out += newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = a.cardPoster()
            }
        }
        return out
    }

    private fun cleanTitle(t: String): String =
        t.replace(Regex("""\s*[-–|]\s*[^-–|]*(erotic\s*movies|eroticmv|erotic mv)[^-–|]*$""", RegexOption.IGNORE_CASE), "")
            .trim()

    private fun extractYearFromTitle(t: String): Int? =
        Regex("""\((\d{4})\)""").find(t)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1920..2035 }

    private fun subtitleQueryTitle(t: String): String =
        cleanTitle(t)
            .replace(Regex("""[\[\(].*?[\]\)]"""), " ")
            .replace(Regex("""(?i)\b(4k|2160p|1080p|720p|480p|fhd|uhd|hd|uncensored|full)\b"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    /**
     * Giải mã chuỗi Base64 của VidoRev:
     * eroticmv.com nối thêm hậu tố `.m3u8` hoặc `.mp4` ngay sau chuỗi Base64 (vd: `aHR0cHM6Ly9...==.m3u8`).
     */
    private fun decodeVidoRevUrl(rawValue: String?): String {
        if (rawValue.isNullOrBlank()) return ""
        val cleaned = rawValue
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
            .trim()
        if (cleaned.startsWith("http://", true) || cleaned.startsWith("https://", true)) {
            return cleaned
        }
        if (cleaned.startsWith("//")) {
            return "https:$cleaned"
        }
        val b64Match = Regex("""^(aHR0[A-Za-z0-9+/=_-]+)(?:\.[A-Za-z0-9]{2,6})?$""").find(cleaned)
            ?: Regex("""^([A-Za-z0-9+/]{24,}={0,2})(?:\.[A-Za-z0-9]{2,6})?$""").find(cleaned)
        if (b64Match != null) {
            var token = b64Match.groupValues[1].replace('-', '+').replace('_', '/')
            while (token.length % 4 != 0) token += "="
            val decoded = runCatching { String(Base64.decode(token, Base64.DEFAULT), Charsets.UTF_8).trim() }.getOrNull()
            if (!decoded.isNullOrBlank() && (decoded.startsWith("http", true) || decoded.startsWith("//"))) {
                return if (decoded.startsWith("//")) "https:$decoded" else decoded
            }
        }
        return cleaned
    }

    // =========================================================================
    // Main Page & Search
    // =========================================================================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val url = if (page <= 1) "$base/" else "$base/page/$page/"
        val doc = getDoc(url)
        val list = doc?.let { parseCards(it) }.orEmpty()
        if (list.isEmpty()) {
            EmvLog.error("MainPage", "Không đọc được danh sách phim từ $url")
        }
        val hasNext = doc?.selectFirst("a.next.page-numbers, link[rel=next]") != null || list.size >= 16
        return newHomePageResponse(HomePageList(request.name, list, isHorizontalImages = false), hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = getDoc("$mainUrl/?s=$q") ?: return emptyList()
        val list = parseCards(doc)
        if (list.isEmpty()) {
            EmvLog.logAndCopy("Search", "Không có kết quả cho '$query'")
        }
        return list
    }

    // =========================================================================
    // Load Movie Details
    // =========================================================================

    override suspend fun load(url: String): LoadResponse? {
        val fullUrl = normalizeUrl(url) ?: return null
        val doc = getDoc(fullUrl) ?: throw ErrorLoadingException("Không tải được trang phim EroticMV: $fullUrl")
        val title = cleanTitle(
            doc.selectFirst("h1.entry-title, h1")?.text()?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: doc.title()
        )
        if (title.isBlank()) {
            EmvLog.error("Load", "Không đọc được tiêu đề của $fullUrl")
            return null
        }
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.let { normalizeUrl(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".entry-content p, .post-content p")?.text()
        val year = extractYearFromTitle(title)
        val imdbId = Regex("""tt\d{6,9}""").find(doc.html())?.value ?: ""
        val tags = doc.select("a.category-item, a[rel=tag], .entry-categories a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
        val recs = parseCards(doc).filter { it.url != fullUrl }.take(12)

        val payload = JSONObject().apply {
            put("url", fullUrl)
            put("title", title)
            put("year", year ?: 0)
            put("imdbId", imdbId)
        }.toString()

        return newMovieLoadResponse(title, fullUrl, TvType.NSFW, payload) {
            this.posterUrl = poster
            this.backgroundPosterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.recommendations = recs
        }
    }

    // =========================================================================
    // M3U8 Quality Splitter & Stream Probe + WebView Embed Sniffer Fallback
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

    private fun qualityFromLabel(text: String?): Int {
        val t = text ?: return Qualities.Unknown.value
        Regex("""(\d{3,4})\s*[pP]""").find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { return qualityFromHeight(it) }
        return when {
            Regex("""(?i)4k|uhd|2160""").containsMatchIn(t) -> Qualities.P2160.value
            Regex("""(?i)fhd|full\s*hd""").containsMatchIn(t) -> Qualities.P1080.value
            Regex("""(?i)\bhd\b""").containsMatchIn(t) -> Qualities.P720.value
            Regex("""(?i)\bsd\b""").containsMatchIn(t) -> Qualities.P480.value
            else -> Qualities.Unknown.value
        }
    }

    private object EmvHlsProxy {
        private data class Session(val provider: EroticMvProvider, val headers: Map<String, String>)
        private var serverSocket: ServerSocket? = null
        private var port: Int = -1
        private val seq = AtomicInteger(0)
        private val sessions = ConcurrentHashMap<String, Session>()

        @Synchronized
        fun ensureStarted(): Int {
            if (port > 0 && serverSocket?.isClosed == false) return port
            return runCatching {
                val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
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

        fun register(provider: EroticMvProvider, m3u8Url: String, headers: Map<String, String>): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (sessions.size > 64) sessions.clear()
            val id = seq.incrementAndGet().toString()
            sessions[id] = Session(provider, headers)
            val enc = URLEncoder.encode(m3u8Url, "UTF-8")
            return "http://127.0.0.1:$p/hls/master.m3u8?id=$id&u=$enc"
        }

        private fun parseQuery(query: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            for (pair in query.split("&")) {
                val idx = pair.indexOf('=')
                if (idx <= 0) continue
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault("")
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault("")
                if (k.isNotEmpty()) map[k] = v
            }
            return map
        }

        private fun rewriteUriAttributes(line: String, baseUrl: String, id: String, localPort: Int): String {
            return Regex("""URI="([^"]+)"""").replace(line) { m ->
                val raw = m.groupValues[1]
                val abs = if (raw.startsWith("http", true)) raw else runCatching { URL(URL(baseUrl), raw).toString() }.getOrDefault(raw)
                val enc = URLEncoder.encode(abs, "UTF-8")
                """URI="http://127.0.0.1:$localPort/seg/key.bin?id=$id&u=$enc""""
            }
        }

        private fun handleClient(socket: Socket) {
            try {
                socket.soTimeout = 20_000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                val reqLine = reader.readLine() ?: return
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                val parts = reqLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val rawPath = parts.getOrNull(1) ?: ""
                val qIdx = rawPath.indexOf('?')
                val pathOnly = if (qIdx >= 0) rawPath.substring(0, qIdx) else rawPath
                val query = parseQuery(if (qIdx >= 0) rawPath.substring(qIdx + 1) else "")
                val id = query["id"].orEmpty()
                val targetUrl = query["u"].orEmpty()
                val session = sessions[id]
                val out = socket.getOutputStream()

                if (session == null || !targetUrl.startsWith("http", true)) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val pvd = session.provider
                val client = pvd.getOkHttpClient(pvd.resolveProxySpec())
                val relayTarget = pvd.applyRelayIfConfigured(targetUrl)
                val reqBuilder = Request.Builder().url(relayTarget)
                session.headers.forEach { (k, v) -> reqBuilder.header(k, v) }

                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        out.write("HTTP/1.1 ${resp.code} Upstream Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }

                    if (pathOnly.endsWith(".m3u8", true)) {
                        val bodyText = resp.body?.string().orEmpty()
                        val sb = StringBuilder()
                        for (rawLine in bodyText.lines()) {
                            val trimmed = rawLine.trim()
                            when {
                                trimmed.isEmpty() -> sb.append('\n')
                                trimmed.startsWith("#") -> sb.append(rewriteUriAttributes(trimmed, targetUrl, id, port)).append('\n')
                                else -> {
                                    val abs = if (trimmed.startsWith("http", true)) trimmed else runCatching { URL(URL(targetUrl), trimmed).toString() }.getOrDefault(trimmed)
                                    val enc = URLEncoder.encode(abs, "UTF-8")
                                    val route = if (abs.contains(".m3u8", true)) "/hls/pl.m3u8" else "/seg/chunk.ts"
                                    sb.append("http://127.0.0.1:$port$route?id=$id&u=$enc\n")
                                }
                            }
                        }
                        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        if (method != "HEAD") out.write(bytes)
                        out.flush()
                    } else {
                        val contentType = if (pathOnly.endsWith(".ts", true)) "video/mp2t" else "application/octet-stream"
                        val contentLen = resp.body?.contentLength() ?: -1L
                        val isSeg = pathOnly.endsWith(".ts", true)
                        if (!isSeg || method == "HEAD") {
                            val lenHeader = if (contentLen >= 0) "Content-Length: $contentLen\r\n" else ""
                            val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\n${lenHeader}Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.US_ASCII))
                            if (method != "HEAD") {
                                resp.body?.byteStream()?.use { it.copyTo(out, 16 * 1024) }
                            }
                            out.flush()
                            return
                        }

                        val inStream = resp.body?.byteStream() ?: return
                        val headBuf = ByteArray(1024)
                        var headRead = 0
                        while (headRead < headBuf.size) {
                            val n = inStream.read(headBuf, headRead, headBuf.size - headRead)
                            if (n <= 0) break
                            headRead += n
                        }
                        var skipOffset = 0
                        if (headRead > 0 && headBuf[0] != 0x47.toByte()) {
                            for (idx in 1 until (headRead - 188)) {
                                if (headBuf[idx] == 0x47.toByte() && headBuf[idx + 188] == 0x47.toByte()) {
                                    skipOffset = idx
                                    break
                                }
                            }
                        }
                        val lenHeader = if (contentLen > skipOffset) "Content-Length: ${contentLen - skipOffset}\r\n" else ""
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\n${lenHeader}Access-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        if (headRead > skipOffset) {
                            out.write(headBuf, skipOffset, headRead - skipOffset)
                        }
                        inStream.copyTo(out, 32 * 1024)
                        out.flush()
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { socket.close() }
            }
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String =
        if (relative.startsWith("http", true)) relative
        else runCatching { URL(URL(baseUrl), relative).toString() }.getOrDefault(relative)

    private data class HlsInfo(
        val variants: List<HlsVariant>,
        val hasMaskedImageSegments: Boolean
    )

    private data class HlsVariant(val height: Int, val bandwidth: Long, val label: String, val url: String)

    private suspend fun inspectHls(
        masterUrl: String,
        headers: Map<String, String>
    ): HlsInfo {
        val res = httpGetUrl(masterUrl, headers = headers, timeoutSec = 10L, useRelay = true, useProxy = true)
        if (res.code !in 200..299 || res.text.isBlank()) return HlsInfo(emptyList(), false)
        val hasImageSegs = Regex(
            """\.(?:png|jpe?g|webp|gif|bmp)(?:\?[^\s"'<>]*)?$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        ).containsMatchIn(res.text)
        if (!res.text.contains("#EXT-X-STREAM-INF")) return HlsInfo(emptyList(), hasImageSegs)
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
        val sorted = variants.sortedWith(compareByDescending<HlsVariant> { it.height }.thenByDescending { it.bandwidth })
        return HlsInfo(sorted, hasImageSegs)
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
        val cleanUrl = rawUrl.replace("\\/", "/").replace("&amp;", "&").trim()
        if (!cleanUrl.startsWith("http", true)) return 0
        val addedMaster = synchronized(linkLock) { seenUrls.add(cleanUrl) }
        if (!addedMaster) return 0

        var emitted = 0
        val useProxyOrRelay = resolveProxySpec().isNotBlank() || resolveRelayUrl().isNotBlank()

        if (linkType == ExtractorLinkType.M3U8) {
            val hlsInfo = inspectHls(cleanUrl, headers)
            if (hlsInfo.hasMaskedImageSegments || useProxyOrRelay) {
                val proxyUrl = EmvHlsProxy.register(this, cleanUrl, headers)
                if (!proxyUrl.isNullOrBlank() && synchronized(linkLock) { seenUrls.add(proxyUrl) }) {
                    EmvLog.logAndCopy("HlsProxy", "Kích hoạt TS-Fix Proxy cho .m3u8 chứa segment ảnh (.png -> .ts)")
                    val proxyLink = newExtractorLink(
                        source = this.name,
                        name = "$serverLabel • TS-Fix Proxy",
                        url = proxyUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = refererUrl
                        this.quality = qualityHint
                    }
                    synchronized(linkLock) { callback.invoke(proxyLink) }
                    emitted++
                }
            }

            val masterLink = newExtractorLink(
                source = this.name,
                name = "$serverLabel • HLS Direct",
                url = cleanUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = refererUrl
                this.quality = qualityHint
                this.headers = headers
            }
            synchronized(linkLock) { callback.invoke(masterLink) }
            emitted++

            for (v in hlsInfo.variants) {
                if (!synchronized(linkLock) { seenUrls.add(v.url) }) continue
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
                synchronized(linkLock) { callback.invoke(variantLink) }
                emitted++
            }
        } else {
            val directLink = newExtractorLink(
                source = this.name,
                name = "$serverLabel • Auto",
                url = cleanUrl,
                type = linkType
            ) {
                this.referer = refererUrl
                this.quality = qualityHint
                this.headers = headers
            }
            synchronized(linkLock) { callback.invoke(directLink) }
            emitted++
        }
        return emitted
    }

    private fun probeStreamBlocking(rawUrl: String, referer: String): Pair<ExtractorLinkType?, Map<String, String>> {
        val origin = runCatching {
            val u = URL(referer)
            "${u.protocol}://${u.host}"
        }.getOrDefault(mainUrl)

        val hdrCandidates = listOf(
            mapOf("User-Agent" to effectiveUa(), "Referer" to referer, "Origin" to origin, "Accept" to "*/*"),
            mapOf("User-Agent" to effectiveUa(), "Referer" to "$mainUrl/", "Origin" to mainUrl, "Accept" to "*/*"),
            mapOf("User-Agent" to chromeUa, "Accept" to "*/*")
        ).distinct()

        val isMp4 = Regex("""\.(mp4|mkv|webm)(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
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
                        if (head.startsWith("<!doctype", true) || head.startsWith("<html", true)) {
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

    private data class SniffedStream(val url: String, val linkType: ExtractorLinkType, val headers: Map<String, String>)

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
                    val probed = Collections.synchronizedSet(HashSet<String>())
                    var timeoutRunnable: Runnable? = null
                    var tapRunnable: Runnable? = null

                    fun finish(res: SniffedStream?) {
                        if (!finished.compareAndSet(false, true)) return
                        timeoutRunnable?.let { handler.removeCallbacks(it) }
                        tapRunnable?.let { handler.removeCallbacks(it) }
                        runCatching {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        }
                        cont.resume(res)
                    }

                    val streamRegex = Regex("""\.(m3u8|mpd|mp4|webm)(\?|$|#)|/playlist(\?|$)|/manifest(\?|$)""", RegexOption.IGNORE_CASE)
                    val ignoreRegex = Regex("""\.(ts|m4s|png|jpe?g|webp|gif|svg|woff2?|css|js|vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = effectiveUa()
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }
                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?) = false
                    }

                    val playJs = """
                        (function(){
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
                            runCatching {
                                wv.evaluateJavascript(playJs, null)
                                val t = SystemClock.uptimeMillis()
                                val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                                val u = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                                wv.dispatchTouchEvent(d)
                                wv.dispatchTouchEvent(u)
                                d.recycle()
                                u.recycle()
                            }
                            if (taps < 5 && !finished.get()) handler.postDelayed(this, 1800)
                        }
                    }
                    tapRunnable = scheduleTap

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", true)) return null
                            if (blockedDomains.any { u.contains(it, true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (streamRegex.containsMatchIn(u) && !ignoreRegex.containsMatchIn(u) && probed.add(u)) {
                                Thread {
                                    if (finished.get()) return@Thread
                                    val (linkType, workingHdrs) = probeStreamBlocking(u, pageUrl)
                                    if (finished.get()) return@Thread
                                    if (linkType != null) {
                                        handler.post { finish(SniffedStream(u, linkType, workingHdrs)) }
                                    }
                                }.apply { isDaemon = true }.start()
                            }
                            return null
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (finished.get()) return
                            runCatching { wv.evaluateJavascript(playJs, null) }
                            handler.postDelayed(scheduleTap, 1200)
                        }
                    }

                    timeoutRunnable = Runnable { finish(null) }.also {
                        handler.postDelayed(it, timeoutMs)
                    }
                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    runCatching { act?.addContentView(wv, ViewGroup.LayoutParams(w, h)) }
                    wv.loadUrl(pageUrl, mapOf("Referer" to refererUrl))
                } catch (_: Exception) {
                    cont.resume(null)
                }
            }
        }
    }

    // =========================================================================
    // loadLinks: VidoRev Base64 Decoder + Embed/WebView Fallback + 2 VI / 1 EN Subs
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        EmvLog.reset()

        val meta = runCatching { JSONObject(data) }.getOrNull()
        val pageUrl = meta?.optString("url", "")?.takeIf { it.startsWith("http", true) }
            ?: normalizeUrl(data)
            ?: return false

        EmvLog.logAndCopy("Start", "EroticMV loadLinks: $pageUrl")

        val res = httpGetUrl(pageUrl, emvHeaders("$mainUrl/"))
        if (res.code !in 200..299 || res.text.isBlank()) {
            EmvLog.error("LoadLinks", "HTTP ${res.code} khi mở $pageUrl | ${res.text.take(200)}")
            return false
        }

        val htmlText = res.text
        val doc = Jsoup.parse(htmlText, pageUrl)

        val pageTitle = meta?.optString("title", "")?.takeIf { it.isNotBlank() }
            ?: cleanTitle(
                doc.selectFirst("h1.entry-title, h1")?.text()?.takeIf { it.isNotBlank() }
                    ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
                    ?: doc.title()
            )
        val year = meta?.optInt("year", 0)?.takeIf { it > 1900 } ?: extractYearFromTitle(pageTitle)
        val imdbId = meta?.optString("imdbId", "")?.takeIf { it.startsWith("tt") }
            ?: Regex("""tt\d{6,9}""").find(htmlText)?.value
            ?: ""

        // 1. Tự động nạp 02 phụ đề Việt + 01 phụ đề Anh từ OpenSubtitles & SubDL
        val cleanSubTitle = subtitleQueryTitle(pageTitle)
        val subCount = runCatching {
            EmvSubs.fetchExact(imdbId, cleanSubTitle, year, subtitleCallback)
        }.onFailure {
            EmvLog.logAndCopy("SubErr", it.message ?: "subtitle error")
        }.getOrDefault(0)

        val linkLock = Any()
        val seenUrls = Collections.synchronizedSet(HashSet<String>())
        val seenEmbeds = Collections.synchronizedSet(HashSet<String>())
        val totalLinks = AtomicInteger(0)

        data class CandidateSource(val label: String, val rawUrl: String, val qualityHint: Int = Qualities.P720.value)
        val directCandidates = mutableListOf<CandidateSource>()
        val embedQueue = mutableListOf<Pair<String, String>>() // label -> url

        // 2. Giải mã chính xác `var vidorev_jav_js_object = {...}` (Base64 + hậu tố .m3u8)
        val javMatch = Regex("""var\s+vidorev_jav_js_object\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL).find(htmlText)
        if (javMatch != null) {
            val javObj = runCatching { JSONObject(javMatch.groupValues[1]) }.getOrNull()
            val singleVideoRaw = javObj?.optString("single_video_url", "")?.trim().orEmpty()
            val singleSourceRaw = javObj?.optString("single_video_source", "")?.trim().orEmpty()
            val streamingMode = javObj?.optString("single_video_streaming", "HLS")?.trim().orEmpty()

            if (singleVideoRaw.isNotBlank()) {
                val decoded = decodeVidoRevUrl(singleVideoRaw)
                EmvLog.logAndCopy("VidoRev", "single_video_url (${streamingMode.ifBlank { "HLS" }}) -> $decoded")
                if (decoded.startsWith("http", true)) {
                    directCandidates.add(CandidateSource("EroticMV ($streamingMode)", decoded, Qualities.P1080.value))
                }
            }
            if (singleSourceRaw.isNotBlank()) {
                val decodedSrc = decodeVidoRevUrl(singleSourceRaw)
                if (decodedSrc.startsWith("http", true)) {
                    embedQueue.add("EroticMV Source" to decodedSrc)
                }
            }
        }

        // Regex dự phòng cho `single_video_url` kể cả khi JSONObject chứa comment/định dạng lạ
        for (m in Regex(""""single_video_url"\s*:\s*"([^"]+)"""").findAll(htmlText)) {
            val decoded = decodeVidoRevUrl(m.groupValues[1])
            if (decoded.startsWith("http", true) && directCandidates.none { it.rawUrl == decoded }) {
                EmvLog.logAndCopy("RegexVidoRev", "single_video_url -> $decoded")
                directCandidates.add(CandidateSource("EroticMV Direct", decoded, Qualities.P1080.value))
            }
        }

        // 3. Thẻ `<meta property="og:video">` trên eroticmv.com cũng mang chuỗi Base64 tương tự
        for (metaVid in doc.select("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url]")) {
            val content = metaVid.attr("content").trim()
            if (content.isBlank()) continue
            val decoded = decodeVidoRevUrl(content)
            if (decoded.startsWith("http", true) && directCandidates.none { it.rawUrl == decoded }) {
                EmvLog.logAndCopy("MetaVideo", "og:video -> $decoded")
                directCandidates.add(CandidateSource("EroticMV OG", decoded, Qualities.P720.value))
            }
        }

        // 4. Quét <video>/<source>, JWPlayer/FluidPlayer text và link .m3u8/.mp4 trần
        val unescaped = htmlText.replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=")
        for (el in doc.select("source[src], video[src]")) {
            val u = normalizeUrl(el.attr("abs:src").ifBlank { el.attr("src") }) ?: continue
            val lbl = listOf("size", "label", "res", "title", "data-res").firstNotNullOfOrNull {
                el.attr(it).takeIf { v -> v.isNotBlank() }
            }
            directCandidates.add(CandidateSource("EroticMV HTML5", u, qualityFromLabel(lbl)))
        }
        for (tr in doc.select("track[src]")) {
            val src = normalizeUrl(tr.attr("abs:src").ifBlank { tr.attr("src") }) ?: continue
            val kind = tr.attr("kind").lowercase()
            if ((kind.isBlank() || kind in listOf("subtitles", "captions")) && !src.contains("thumb", true) && !src.contains("sprite", true)) {
                val lbl = tr.attr("label").ifBlank { tr.attr("srclang").ifBlank { "Site Sub" } }
                subtitleCallback.invoke(SubtitleFile("EroticMV • $lbl", src))
            }
        }
        for (m in Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mkv|webm)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).findAll(unescaped)) {
            val found = m.value
            if (!found.contains("placeholder") && directCandidates.none { it.rawUrl == found }) {
                directCandidates.add(CandidateSource("EroticMV Media", found, qualityFromLabel(found)))
            }
        }

        // 5. Quét iframe thật & các nút multi-link VidoRev (bỏ qua quảng cáo spots)
        for ((idx, f) in doc.select("iframe").withIndex()) {
            val src = listOf("src", "data-src", "data-lazy-src", "data-litespeed-src")
                .firstNotNullOfOrNull { f.attr(it).takeIf { v -> v.isNotBlank() } } ?: continue
            val full = normalizeUrl(src) ?: continue
            if (blockedDomains.any { full.contains(it, true) }) continue
            embedQueue.add("Server ${idx + 1}" to full)
        }
        for ((idx, el) in doc.select("a.multi-link, [data-embed], [data-url], [data-link], [data-video], [data-iframe], [data-player]").withIndex()) {
            if (el.tagName() in setOf("iframe", "img")) continue
            val raw = listOf("href", "data-embed", "data-url", "data-link", "data-video", "data-iframe", "data-player")
                .firstNotNullOfOrNull { el.attr(it).takeIf { v -> v.isNotBlank() && v != "#" } } ?: continue
            val decoded = decodeVidoRevUrl(raw)
            val extracted = if (decoded.contains("<iframe", true)) {
                Regex("""src=["']([^"']+)["']""").find(decoded)?.groupValues?.get(1) ?: decoded
            } else decoded
            val full = normalizeUrl(extracted) ?: continue
            if (blockedDomains.any { full.contains(it, true) }) continue
            val lbl = el.text().trim().ifBlank { "Multi ${idx + 1}" }
            if (Regex("""(?i)\.(m3u8|mp4|mkv|webm)(\?|$)""").containsMatchIn(full)) {
                directCandidates.add(CandidateSource(lbl, full, qualityFromLabel(full)))
            } else if (full != pageUrl) {
                embedQueue.add(lbl to full)
            }
        }

        // 6. Phát hành luồng trực tiếp (M3U8 / MP4) với header Referer chuẩn `https://eroticmv.com/`
        val streamHeaders = mapOf(
            "User-Agent" to effectiveUa(),
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl,
            "Accept" to "*/*"
        )
        directCandidates.amap { cand ->
            val u = cand.rawUrl
            val isM3u8 = u.contains(".m3u8", true)
            val isMp4 = Regex("""\.(mp4|mkv|webm)(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(u)
            if (isM3u8 || isMp4) {
                val (probedType, probedHdrs) = probeStreamBlocking(u, pageUrl)
                val finalType = probedType ?: if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                val finalHdrs = if (probedHdrs.isNotEmpty()) probedHdrs else streamHeaders
                val added = emitStreamWithQualities(
                    cand.label,
                    u,
                    finalType,
                    finalHdrs["Referer"] ?: "$mainUrl/",
                    finalHdrs,
                    cand.qualityHint,
                    seenUrls,
                    linkLock,
                    callback
                )
                if (added > 0) {
                    totalLinks.addAndGet(added)
                    EmvLog.logAndCopy("Stream OK", "${cand.label} -> $added luồng ($u)")
                }
            }
        }

        // 7. Thử embed nếu trang có iframe ngoài hoặc chưa bắt được link trực tiếp
        if (totalLinks.get() == 0) {
            if (embedQueue.isEmpty()) {
                EmvLog.logAndCopy("SniffFallback", "Thử mở WebView sniffer cho $pageUrl...")
                val sniffed = sniffEmbedPage(pageUrl, "$mainUrl/", 14_000L)
                if (sniffed != null) {
                    val added = emitStreamWithQualities(
                        "EroticMV WebView",
                        sniffed.url,
                        sniffed.linkType,
                        sniffed.headers["Referer"] ?: pageUrl,
                        sniffed.headers.ifEmpty { streamHeaders },
                        Qualities.P720.value,
                        seenUrls,
                        linkLock,
                        callback
                    )
                    totalLinks.addAndGet(added)
                }
            } else {
                embedQueue.amap { (lbl, embUrl) ->
                    if (!seenEmbeds.add(embUrl)) return@amap
                    EmvLog.logAndCopy("Embed", "$lbl -> $embUrl")
                    val handled = runCatching {
                        loadExtractor(embUrl, pageUrl, subtitleCallback) { link ->
                            synchronized(linkLock) {
                                if (seenUrls.add(link.url)) {
                                    totalLinks.incrementAndGet()
                                    callback.invoke(link)
                                }
                            }
                        }
                    }.getOrDefault(false)
                    if (!handled) {
                        val sniffed = sniffEmbedPage(embUrl, pageUrl, 12_000L)
                        if (sniffed != null) {
                            val added = emitStreamWithQualities(
                                "EroticMV • $lbl",
                                sniffed.url,
                                sniffed.linkType,
                                sniffed.headers["Referer"] ?: embUrl,
                                sniffed.headers.ifEmpty { streamHeaders },
                                Qualities.P720.value,
                                seenUrls,
                                linkLock,
                                callback
                            )
                            totalLinks.addAndGet(added)
                        }
                    }
                }
            }
        }

        val count = totalLinks.get()
        EmvLog.logAndCopy(
            if (count > 0) "Done" else "Failed",
            "Đã nạp $count link video & $subCount phụ đề cho '$pageTitle'."
        )
        return count > 0
    }
}
