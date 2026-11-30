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

class KoddoProvider : MainAPI() {
    override var mainUrl = "https://koddo.to"
    override var name = "Koddo"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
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

    private val blockedHostRegex = Regex(
        "gdflix|katdrive|sendcm|1fichier|fastpic|faststream|gdriveplayer|gdtot|filepress|sharer",
        RegexOption.IGNORE_CASE
    )

    private val blockedWebViewDomains = listOf(
        "aarems.org", "123movieshq.click", "clarity.ms", "googletagmanager.com",
        "google-analytics.com", "doubleclick.net", "googlesyndication.com",
        "googleadservices.com", "popads.net", "onclickads.net", "propellerads.com",
        "popcash.net", "adsterra.com", "adcash.com", "rtmark.net", "histats.com",
        "acscdn.com", "disable-devtool", "/api/track-popup", "/api/site-kit",
        "/ads/open-evasion.js", "/ads/bf/", "/ads/go.php", "/ads/tag.php",
        "benchform.org", "apiguinee.org"
    )

    @Volatile
    private var cachedProxySpec: String = ""

    @Volatile
    private var cachedClient: OkHttpClient? = null

    override val mainPage = mainPageOf(
        "popular" to "Koddo • Popular",
        "recent" to "Koddo • Recent",
        "4k" to "Koddo • 4K UHD",
        "action" to "Koddo • Action",
        "science-fiction" to "Koddo • Sci-Fi",
        "thriller" to "Koddo • Thriller",
        "horror" to "Koddo • Horror",
        "comedy" to "Koddo • Comedy",
        "animation" to "Koddo • Animation",
        "drama" to "Koddo • Drama"
    )

    // =========================================================================
    // Settings, Proxy & Relay Aware HTTP Client
    // =========================================================================

    private fun resolveAppContext(): Context? {
        KoddoSettingsStore.getAppContext()?.let { return it }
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
            ctx.getSharedPreferences(KoddoSettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, "")?.trim() ?: ""
        }.getOrDefault("")
    }

    private fun resolveRelayUrl(): String = getSetting(KoddoSettingsStore.KEY_RELAY_URL)
    private fun resolveProxySpec(): String = getSetting(KoddoSettingsStore.KEY_PROXY_ADDR)
    private fun resolveSubdlApiKey(): String =
        getSetting(KoddoSettingsStore.KEY_SUBDL_API).ifBlank { DEFAULT_SUBDL_API_KEY.trim() }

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

    private fun koddoHeaders(referer: String = "$mainUrl/en"): Map<String, String> {
        val hdrs = LinkedHashMap<String, String>()
        hdrs["User-Agent"] = effectiveUa()
        hdrs["Accept"] = "application/json, text/plain, */*"
        hdrs["Accept-Language"] = "en-US,en;q=0.9"
        hdrs["Referer"] = referer
        val cookie = runCatching { CookieManager.getInstance().getCookie(mainUrl) ?: "" }.getOrDefault("").trim()
        if (cookie.isNotBlank()) {
            hdrs["Cookie"] = cookie
        }
        return hdrs
    }

    private fun isCloudflareChallengeText(text: String): Boolean {
        if (text.isBlank()) return false
        val head = text.take(1600)
        return head.contains("Just a moment", ignoreCase = true) ||
            head.contains("cf-challenge", ignoreCase = true) ||
            head.contains("__cf_chl_", ignoreCase = true) ||
            head.contains("challenge-platform", ignoreCase = true) ||
            head.contains("Attention Required", ignoreCase = true)
    }

    private class KoddoJsBridge(
        private val onResult: (String, Int, String) -> Unit
    ) {
        @JavascriptInterface
        fun deliver(reqId: String, status: Int, body: String) {
            onResult(reqId, status, body)
        }
    }

    private object KoddoWebSession {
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
            provider: KoddoProvider,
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

                wv.addJavascriptInterface(KoddoJsBridge { reqId, status, body ->
                    pendingFetches.remove(reqId)?.invoke(HttpFetchResult(status, body))
                    handler.post {
                        sharedWv?.let { scheduleIdleDetach(handler, it) }
                    }
                }, "__koddoBridge")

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
                            var hasSite = (document.documentElement && document.documentElement.getAttribute('data-site') === 'koddo') ||
                                h.indexOf('data-site="koddo"') !== -1 ||
                                h.indexOf('__next_f') !== -1;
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
                wv.loadUrl("${provider.mainUrl}/en")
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
                            headers: { 'Accept': 'application/json, text/plain, */*' }
                        }).then(function(r){
                            return r.text().then(function(t){
                                window.__koddoBridge.deliver(id, r.status || 0, t || '');
                            });
                        }).catch(function(err){
                            window.__koddoBridge.deliver(id, 0, 'FETCH_ERR:' + String(err));
                        });
                    } catch(ex) {
                        window.__koddoBridge.deliver(id, 0, 'JS_ERR:' + String(ex));
                    }
                })($qId, $qUrl);
            """.trimIndent()
            wv.evaluateJavascript(js, null)
        }

        suspend fun fetchUrl(
            provider: KoddoProvider,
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
        headers: Map<String, String> = koddoHeaders(),
        timeoutSec: Long = 15L,
        useRelay: Boolean = true,
        useProxy: Boolean = true
    ): HttpFetchResult {
        val relayUrl = if (useRelay) resolveRelayUrl() else ""
        val proxySpec = if (useProxy) resolveProxySpec() else ""
        val finalUrl = if (relayUrl.isNotBlank()) applyRelayIfConfigured(rawUrl) else rawUrl
        val isKoddoApi = rawUrl.startsWith(mainUrl, ignoreCase = true)

        return try {
            if (relayUrl.isBlank() && proxySpec.isBlank()) {
                if (isKoddoApi && preferWebView) {
                    val wvRes = KoddoWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                    if (wvRes.code in 200..299 && wvRes.text.trimStart().let { it.startsWith("{") || it.startsWith("[") }) {
                        return wvRes
                    }
                }

                val resp = app.get(finalUrl, headers = headers, timeout = timeoutSec)
                if (isKoddoApi && (resp.code == 403 || resp.code == 429 || resp.code == 503 || isCloudflareChallengeText(resp.text))) {
                    if (cfBypassLogOnce.compareAndSet(false, true)) {
                        ClipboardLogger.logAndCopy(
                            "CF Bypass",
                            "Direct HTTP ${resp.code} -> kích hoạt WebView Session vượt Cloudflare cho koddo.to..."
                        )
                    }
                    val wvRes = KoddoWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 20_000L))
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
            if (isKoddoApi && relayUrl.isBlank() && proxySpec.isBlank()) {
                val wvRes = KoddoWebSession.fetchUrl(this, rawUrl, maxOf(timeoutSec * 1000L, 18_000L))
                if (wvRes.code in 200..299) return wvRes
            }
            ClipboardLogger.logAndCopy("HTTP Err", "${rawUrl.take(90)} -> ${e.message}")
            HttpFetchResult(0, "")
        }
    }

    // =========================================================================
    // Helpers, Image Proxy & Koddo embed_ref -> TMDB ID Decoder
    // =========================================================================

    private fun proxyTmdbImage(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank() || rawUrl == "null") return null
        val normalized = when {
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("http") -> rawUrl
            rawUrl.startsWith("/") -> "$mainUrl$rawUrl"
            else -> "https://$rawUrl"
        }
        return if (normalized.contains("image.tmdb.org", ignoreCase = true)) {
            "https://wsrv.nl/?url=${URLEncoder.encode(normalized, "UTF-8")}&output=webp"
        } else {
            normalized
        }
    }

    private fun decodeEmbedRef(embedRef: JSONArray?, koddoId: String): Int {
        if (embedRef == null || embedRef.length() == 0 || koddoId.isBlank()) return 0
        val key = intArrayOf(17, 43, 91, 7)
        val sb = StringBuilder()
        for (i in 0 until embedRef.length()) {
            val v = embedRef.optInt(i, -1)
            if (v < 0) return 0
            val ch = (v xor key[i % key.size] xor koddoId[i % koddoId.length].code).toChar()
            sb.append(ch)
        }
        val m = Regex("""^([1-9]\d*):([a-z0-9]{8})$""").find(sb.toString()) ?: return 0
        if (m.groupValues[2] != koddoId) return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun buildKoddoUrl(kind: String, id: String): String {
        val path = if (kind == "series" || kind == "tv") "watch-tv" else "watch-movie"
        return "$mainUrl/en/$path/$id"
    }

    private fun jsonItemToSearchResponse(obj: JSONObject): SearchResponse? {
        val id = obj.optString("id", "").trim()
        if (id.isBlank()) return null
        val kind = obj.optString("kind", "movie").lowercase()
        val title = obj.optString("name", obj.optString("title", "")).trim()
        if (title.isBlank()) return null
        val year = obj.optInt("year", 0).takeIf { it > 1900 }
        val poster = proxyTmdbImage(obj.optString("poster", obj.optString("backdrop", "")))
        val url = buildKoddoUrl(kind, id)

        return if (kind == "series" || kind == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    // =========================================================================
    // Main Page & Search (/v1/browse & /v1/search)
    // =========================================================================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val tab = request.data
        val apiUrl = "$mainUrl/v1/browse/$tab/$page?lang=en"
        val res = httpGetUrl(apiUrl)

        if (res.code !in 200..299 || !res.text.trimStart().startsWith("{")) {
            val hint = res.text.replace(Regex("""\s+"""), " ").trim().take(90)
            ClipboardLogger.logAndCopy("Browse Err", "HTTP ${res.code} -> $apiUrl${if (hint.isNotBlank()) " | $hint" else ""}")
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val json = runCatching { JSONObject(res.text) }.getOrNull()
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val arr = json.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            jsonItemToSearchResponse(obj)?.let { items.add(it) }
        }
        val hasMore = json.optBoolean("has_more", items.size >= 24)
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = hasMore
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8").replace("+", "%20")
        val apiUrl = "$mainUrl/v1/search/$encoded?lang=en"
        val res = httpGetUrl(apiUrl)

        if (res.code !in 200..299 || !res.text.trimStart().startsWith("{")) {
            val hint = res.text.replace(Regex("""\s+"""), " ").trim().take(90)
            ClipboardLogger.logAndCopy("Search Err", "HTTP ${res.code} -> $apiUrl${if (hint.isNotBlank()) " | $hint" else ""}")
            return emptyList()
        }

        val json = runCatching { JSONObject(res.text) }.getOrNull() ?: return emptyList()
        val arr = json.optJSONArray("results") ?: json.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            jsonItemToSearchResponse(obj)?.let { items.add(it) }
        }
        return items
    }

    // =========================================================================
    // Load Details (Movie / TV Series) + Decode TMDB ID
    // =========================================================================

    private data class KoddoRef(
        val kind: String, // "movie" or "series"
        val id: String
    )

    private fun parseKoddoUrl(url: String): KoddoRef? {
        Regex("""/watch-(movie|tv)/([a-z0-9]+)""", RegexOption.IGNORE_CASE).find(url)?.let { m ->
            val kind = if (m.groupValues[1].equals("tv", true)) "series" else "movie"
            return KoddoRef(kind, m.groupValues[2].lowercase())
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseKoddoUrl(url) ?: run {
            ClipboardLogger.logAndCopy("Load Err", "URL không hợp lệ: $url")
            return null
        }

        val detailEndpoint = if (ref.kind == "series") {
            "$mainUrl/v1/series/${ref.id}?lang=en"
        } else {
            "$mainUrl/v1/movies/${ref.id}?lang=en"
        }
        val res = httpGetUrl(detailEndpoint)
        if (res.code !in 200..299 || !res.text.trimStart().startsWith("{")) {
            val hint = res.text.replace(Regex("""\s+"""), " ").trim().take(90)
            ClipboardLogger.logAndCopy("Load Err", "HTTP ${res.code} -> $detailEndpoint${if (hint.isNotBlank()) " | $hint" else ""}")
            throw ErrorLoadingException("Không tải được chi tiết phim từ Koddo (HTTP ${res.code}).")
        }

        val json = JSONObject(res.text)
        val koddoId = json.optString("id", ref.id)
        val kind = json.optString("kind", ref.kind).lowercase()
        val isSeries = kind == "series"
        val title = json.optString("name", "Koddo #$koddoId").trim()
        val plot = json.optString("description", "")
        val year = json.optInt("year", 0).takeIf { it > 1900 }
        val runtimeMin = json.optInt("runtime_min", 0).takeIf { it > 0 }
        val poster = proxyTmdbImage(json.optString("poster", ""))
        val backdrop = proxyTmdbImage(json.optString("backdrop", "")) ?: poster
        val tmdbId = decodeEmbedRef(json.optJSONArray("embed_ref"), koddoId)

        val tags = mutableListOf<String>()
        val tagArr = json.optJSONArray("tags")
        if (tagArr != null) {
            for (i in 0 until tagArr.length()) {
                tagArr.optString(i, "").trim().takeIf { it.isNotBlank() }?.let { tags.add(it) }
            }
        }

        val canonicalUrl = buildKoddoUrl(kind, koddoId)

        if (!isSeries) {
            val payload = JSONObject().apply {
                put("koddoId", koddoId)
                put("tmdbId", tmdbId)
                put("type", "movie")
                put("title", title)
                put("year", year ?: 0)
            }.toString()

            return newMovieLoadResponse(title, canonicalUrl, TvType.Movie, payload) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.duration = runtimeMin
                this.tags = tags
            }
        } else {
            val seasonsArr = json.optJSONArray("seasons") ?: JSONArray()
            val seasonNums = mutableListOf<Int>()
            for (i in 0 until seasonsArr.length()) {
                val sObj = seasonsArr.optJSONObject(i) ?: continue
                val sNum = sObj.optInt("season", -1)
                if (sNum > 0) seasonNums.add(sNum)
            }
            seasonNums.sort()

            val episodes = seasonNums.amap { sNum ->
                val list = mutableListOf<Episode>()
                val sRes = httpGetUrl("$mainUrl/v1/series/$koddoId/season/$sNum?lang=en")
                if (sRes.code in 200..299 && sRes.text.trimStart().startsWith("{")) {
                    runCatching {
                        val sJson = JSONObject(sRes.text)
                        val epArr = sJson.optJSONArray("episodes") ?: JSONArray()
                        for (ei in 0 until epArr.length()) {
                            val ep = epArr.optJSONObject(ei) ?: continue
                            val epNum = ep.optInt("episode", ei + 1)
                            val epName = ep.optString("name", "Episode $epNum").trim()
                            val still = proxyTmdbImage(ep.optString("still", ""))
                            val epDesc = ep.optString("description", "")

                            val epPayload = JSONObject().apply {
                                put("koddoId", koddoId)
                                put("tmdbId", tmdbId)
                                put("type", "tv")
                                put("s", sNum)
                                put("e", epNum)
                                put("title", title)
                                put("year", year ?: 0)
                            }.toString()

                            list.add(
                                newEpisode(epPayload) {
                                    this.name = epName
                                    this.season = sNum
                                    this.episode = epNum
                                    this.posterUrl = still
                                    this.description = epDesc
                                }
                            )
                        }
                    }
                }
                list
            }.flatten()

            return newTvSeriesLoadResponse(title, canonicalUrl, TvType.TvSeries, episodes) {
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
        tmdbId: Int,
        title: String,
        year: Int?,
        isTv: Boolean,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        val imdbId = resolveImdbId(tmdbId, isTv)
        val subdlKey = resolveSubdlApiKey()
        ClipboardLogger.logAndCopy(
            "SubLookup",
            "TMDB=$tmdbId IMDb=${imdbId.ifBlank { "none" }} SubDL=${if (subdlKey.isNotBlank()) "ON" else "OFF"}"
        )

        val rawCandidates = listOf(0, 1, 2).amap { idx ->
            when (idx) {
                0 -> queryOpenSubtitlesRest(imdbId, isTv, season, episode)
                1 -> queryOpenSubtitlesStremio(imdbId, isTv, season, episode)
                else -> querySubdl(tmdbId, imdbId, title, year, isTv, season, episode, subdlKey)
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
    // M3U8 Quality Splitter (Koddo Streams Only)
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
        val res = httpGetUrl(masterUrl, headers = headers, timeoutSec = 8L, useRelay = false, useProxy = true)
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

    // =========================================================================
    // WebView Sniffer chuyên biệt cho 14 server chính thức trên koddo.to
    // =========================================================================

    private data class KoddoServerSpec(
        val id: String,
        val label: String,
        val embedUrl: String,
        val referer: String,
        val timeoutMs: Long = 14_000L
    )

    private data class SniffedStream(
        val url: String,
        val linkType: ExtractorLinkType,
        val workingHeaders: Map<String, String>,
        val subs: List<String>
    )

    private fun buildKoddoServerSpecs(
        koddoId: String,
        tmdbId: Int,
        isTv: Boolean,
        s: Int,
        e: Int
    ): List<KoddoServerSpec> {
        val list = mutableListOf<KoddoServerSpec>()

        // Server 1: Glendale (Player gốc trên koddo.to)
        if (koddoId.isNotBlank()) {
            val watchUrl = if (isTv) {
                "$mainUrl/en/watch-tv/$koddoId?season=$s&episode=$e"
            } else {
                "$mainUrl/en/watch-movie/$koddoId"
            }
            list.add(KoddoServerSpec("glendale", "Server 1 • Glendale", watchUrl, "$mainUrl/", 16_000L))
        }

        if (tmdbId <= 0) return list

        // Server 2 -> Server 14 chính thức từ mã nguồn player của koddo.to (không lấy nguồn ngoài Koddo)
        val suffixVol = "muted=0&mute=0&volume=100"
        if (isTv) {
            list.add(KoddoServerSpec("vidnest", "Server 2 • Vidnest", "https://vidnest.fun/tv/$tmdbId/$s/$e?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidcore", "Server 4 • Vidcore", "https://vidcore.net/tv/$tmdbId/$s/$e?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidlink", "Server 13 • Vidlink", "https://vidlink.pro/tv/$tmdbId/$s/$e?icons=vid&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidfast", "Server 14 • Vidfast", "https://vidfast.pro/tv/$tmdbId/$s/$e?nextButton=true&autoNext=true&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidzee", "Server 7 • Vidzee", "https://player.vidzee.wtf/embed/tv/$tmdbId/$s/$e?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidrock", "Server 9 • Vidrock", "https://vidrock.ru/tv/$tmdbId/$s/$e?autonext=1&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidsrc", "Server 3 • Vidsrc", "https://vidsrc.sh/embed/tv/$tmdbId/$s/$e", "$mainUrl/"))
            list.add(KoddoServerSpec("moviesapi", "Server 5 • MoviesAPI", "https://moviesapi.to/tv/$tmdbId-$s-$e?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("peach", "Server 6 • Peach", "https://peachify.top/embed/tv/$tmdbId/$s/$e?accent=ED4C97&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vsembed", "Server 8 • VSEmbed", "https://vidsrc-embed.ru/embed/tv?tmdb=$tmdbId&season=$s&episode=$e&autoplay=1&autonext=1&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidsync", "Server 10 • Vidsync", "https://vidsync.live/embed/tv/$tmdbId/$s/$e?autoPlay=true&nextButton=true&autoNext=true&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidlux", "Server 11 • Vidlux", "https://vidlux.xyz/embed/tv/$tmdbId/$s/$e?autoplay=true&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidapi", "Server 12 • VidAPI", "https://vaplayer.ru/embed/tv/$tmdbId/$s/$e?$suffixVol", "$mainUrl/"))
        } else {
            list.add(KoddoServerSpec("vidnest", "Server 2 • Vidnest", "https://vidnest.fun/movie/$tmdbId?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidcore", "Server 4 • Vidcore", "https://vidcore.net/movie/$tmdbId?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidlink", "Server 13 • Vidlink", "https://vidlink.pro/movie/$tmdbId?icons=vid&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidfast", "Server 14 • Vidfast", "https://vidfast.pro/movie/$tmdbId?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidzee", "Server 7 • Vidzee", "https://player.vidzee.wtf/embed/movie/$tmdbId?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidrock", "Server 9 • Vidrock", "https://vidrock.ru/movie/$tmdbId?autonext=1&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidsrc", "Server 3 • Vidsrc", "https://vidsrc.sh/embed/movie/$tmdbId", "$mainUrl/"))
            list.add(KoddoServerSpec("moviesapi", "Server 5 • MoviesAPI", "https://moviesapi.to/movie/$tmdbId?$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("peach", "Server 6 • Peach", "https://peachify.top/embed/movie/$tmdbId?accent=ED4C97&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vsembed", "Server 8 • VSEmbed", "https://vidsrc-embed.ru/embed/movie?tmdb=$tmdbId&autoplay=1&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidsync", "Server 10 • Vidsync", "https://vidsync.live/embed/movie/$tmdbId?autoPlay=true&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidlux", "Server 11 • Vidlux", "https://vidlux.xyz/embed/movie/$tmdbId?autoplay=true&$suffixVol", "$mainUrl/"))
            list.add(KoddoServerSpec("vidapi", "Server 12 • VidAPI", "https://vaplayer.ru/embed/movie/$tmdbId?$suffixVol", "$mainUrl/"))
        }
        return list
    }

    private fun probeStreamBlocking(rawUrl: String, referer: String): Pair<ExtractorLinkType?, Map<String, String>> {
        val origin = runCatching {
            val u = URL(referer)
            "${u.protocol}://${u.host}"
        }.getOrDefault(mainUrl)

        val browserUa = effectiveUa()
        val koddoCookie = if (rawUrl.startsWith(mainUrl, true) || referer.startsWith(mainUrl, true)) {
            runCatching { CookieManager.getInstance().getCookie(mainUrl) ?: "" }.getOrDefault("")
        } else ""

        val hdrCandidates = mutableListOf<Map<String, String>>().apply {
            val h1 = linkedMapOf("User-Agent" to browserUa, "Referer" to referer, "Origin" to origin, "Accept" to "*/*")
            if (koddoCookie.isNotBlank()) h1["Cookie"] = koddoCookie
            add(h1)
            add(mapOf("User-Agent" to ua, "Referer" to referer, "Origin" to origin, "Accept" to "*/*"))
            add(mapOf("User-Agent" to browserUa, "Referer" to "$mainUrl/", "Origin" to mainUrl, "Accept" to "*/*"))
            add(mapOf("User-Agent" to browserUa, "Accept" to "*/*"))
        }.distinct()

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

                    val streamRegex = Regex("""\.(m3u8|mpd|mp4)(\?|$|#)|master\.txt|/playlist(\?|$)|/manifest(\?|$)|/dash-mpd(\?|$)""", RegexOption.IGNORE_CASE)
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
                        if (!pageUrl.startsWith(mainUrl, true)) {
                            userAgentString = ua
                        }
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

    // =========================================================================
    // loadLinks: Strictly Koddo's 14 Official Servers + 2 VI / 1 EN Subtitles
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("Start", "Koddo loadLinks (Koddo-Only Servers): $data")

        val meta = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val koddoId = meta.optString("koddoId", "")
        var tmdbId = meta.optInt("tmdbId", 0)
        val type = meta.optString("type", "movie")
        val isTv = type == "tv"
        val s = meta.optInt("s", 1)
        val e = meta.optInt("e", 1)
        val title = meta.optString("title", "")
        val year = meta.optInt("year", 0).takeIf { it > 1900 }

        if (tmdbId <= 0 && koddoId.isNotBlank()) {
            val detailUrl = if (isTv) "$mainUrl/v1/series/$koddoId?lang=en" else "$mainUrl/v1/movies/$koddoId?lang=en"
            val dRes = httpGetUrl(detailUrl)
            if (dRes.code in 200..299 && dRes.text.trimStart().startsWith("{")) {
                tmdbId = decodeEmbedRef(JSONObject(dRes.text).optJSONArray("embed_ref"), koddoId)
            }
        }

        // 1. Tự động load 02 phụ đề Việt + 01 phụ đề Anh từ OpenSubtitles & SubDL
        val subCount = AtomicInteger(autoLoadExactSubtitles(tmdbId, title, year, isTv, s, e, subtitleCallback))

        val linkLock = Any()
        val seenUrls = Collections.synchronizedSet(HashSet<String>())
        val seenSubs = Collections.synchronizedSet(HashSet<String>())
        val totalLinks = AtomicInteger(0)
        val workingServers = AtomicInteger(0)

        // 2. Chỉ sử dụng danh sách 14 server chính thức từ koddo.to (không lấy server backup bên ngoài)
        val koddoServers = buildKoddoServerSpecs(koddoId, tmdbId, isTv, s, e)
        ClipboardLogger.logAndCopy("KoddoServers", "Tổng ${koddoServers.size} server từ koddo.to (TMDB=$tmdbId)")

        val batches = koddoServers.chunked(4)
        for ((batchIdx, batch) in batches.withIndex()) {
            if (batchIdx >= 1 && workingServers.get() >= 4) break
            if (batchIdx >= 2 && workingServers.get() >= 3) break

            batch.amap { spec ->
                ClipboardLogger.logAndCopy("WebView", "${spec.label} -> ${spec.embedUrl}")
                val sniffed = sniffEmbedPage(spec.embedUrl, spec.referer, spec.timeoutMs)
                if (sniffed != null) {
                    for (sub in sniffed.subs) {
                        if (seenSubs.add(sub)) {
                            synchronized(linkLock) {
                                subtitleCallback.invoke(SubtitleFile("${spec.label} • WebVTT", sub))
                            }
                            subCount.incrementAndGet()
                        }
                    }
                    val refHdr = sniffed.workingHeaders["Referer"] ?: spec.embedUrl
                    val added = emitStreamWithQualities(
                        "Koddo • ${spec.label}",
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
                        ClipboardLogger.logAndCopy(spec.id, "Đã lấy $added luồng (${spec.label})")
                    }
                } else {
                    ClipboardLogger.logAndCopy(spec.id, "Không bắt được luồng từ ${spec.label}")
                }
            }
        }

        val finalLinks = totalLinks.get()
        ClipboardLogger.logAndCopy(
            if (finalLinks > 0) "Done" else "Failed",
            "Đã nạp $finalLinks luồng từ ${workingServers.get()} server Koddo & ${subCount.get()} phụ đề (TMDB=$tmdbId)."
        )
        return finalLinks > 0
    }
}
