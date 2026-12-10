package com.lagradost.cloudstream3.plugins.vidnext

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private data class WebFetchResult(
    val status: Int,
    val contentType: String,
    val contentRange: String,
    val server: String,
    val bytes: ByteArray,
    val error: String? = null
)

private object WebViewStreamBridge {
    private class PendingFetch(
        val latch: CountDownLatch = CountDownLatch(1),
        val ref: AtomicReference<WebFetchResult?> = AtomicReference(null)
    )

    private val reqCounter = AtomicLong(1L)
    private val pending = ConcurrentHashMap<Long, PendingFetch>()
    private val capturedUrls = Collections.synchronizedList(mutableListOf<String>())
    private val capturedApiHeaders = ConcurrentHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerPool = Executors.newCachedThreadPool()

    @Volatile
    private var activeWebView: WebView? = null

    val lastButtons = mutableListOf<String>()

    fun getCapturedApiHeaders(): Map<String, String> = HashMap(capturedApiHeaders)

    private class JsBridge {
        @JavascriptInterface
        fun onOk(id: Long, status: Int, ct: String?, range: String?, srv: String?, b64: String?) {
            val rawBytes = runCatching {
                if (b64.isNullOrEmpty()) ByteArray(0) else Base64.decode(b64, Base64.DEFAULT)
            }.getOrDefault(ByteArray(0))
            pending.remove(id)?.let { pf ->
                pf.ref.set(
                    WebFetchResult(
                        status = status,
                        contentType = ct.orEmpty(),
                        contentRange = range.orEmpty(),
                        server = srv.orEmpty(),
                        bytes = rawBytes
                    )
                )
                pf.latch.countDown()
            }
        }

        @JavascriptInterface
        fun onErr(id: Long, err: String?) {
            pending.remove(id)?.let { pf ->
                pf.ref.set(
                    WebFetchResult(
                        status = -1,
                        contentType = "",
                        contentRange = "",
                        server = "",
                        bytes = ByteArray(0),
                        error = err ?: "JS fetch failed"
                    )
                )
                pf.latch.countDown()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun prepare(
        context: Context,
        embedUrl: String,
        trace: StringBuilder,
        blockedHosts: Set<String> = emptySet<String>()
    ): List<String> =
        suspendCoroutine { cont ->
            workerPool.execute {
                runCatching {
                    capturedUrls.clear()
                    capturedApiHeaders.clear()
                    lastButtons.clear()
                    val pageLatch = CountDownLatch(1)

                    mainHandler.post {
                        runCatching {
                            activeWebView?.stopLoading()
                            activeWebView?.destroy()
                        }
                        val wv = WebView(context.applicationContext)
                        wv.settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            mediaPlaybackRequiresUserGesture = false
                        }
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
                        wv.addJavascriptInterface(JsBridge(), "CS4WVBridge")
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val u = request?.url?.toString().orEmpty()
                                val reqHost = request?.url?.host?.lowercase().orEmpty()
                                val cleanU = u.substringBefore('?').substringBefore('#').lowercase()
                                if (u.contains("palledanswer", true) ||
                                    u.contains("doubleclick", true) ||
                                    u.contains("googlesyndication", true) ||
                                    u.contains("cloudflareinsights", true)
                                ) {
                                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                val isBlockedHost = blockedHosts.any { bh ->
                                    reqHost == bh || reqHost.endsWith(".$bh") || u.contains(bh, ignoreCase = true)
                                }
                                val isSub = cleanU.endsWith(".vtt") || cleanU.endsWith(".srt") ||
                                    cleanU.endsWith(".ass") || cleanU.endsWith(".ssa") ||
                                    u.contains("/vtt/", true) || u.contains("/subtitle/", true) || u.contains("/msubt/", true)
                                val isMediaOrApi = !isSub && u.startsWith("http") &&
                                    (u.contains("/api/", true) ||
                                        Regex("\\.(m3u8|mp4|mpd|mkv|webm)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u) ||
                                        u.contains("dash-mpd", true) ||
                                        u.contains("nextclickcdn", true) ||
                                        u.contains("tropascdn", true) ||
                                        u.contains("hakunaymatata", true) ||
                                        u.contains("workers.dev", true) ||
                                        u.contains("playlist", true) ||
                                        u.contains("manifest", true))
                                if (isMediaOrApi) {
                                    synchronized(capturedUrls) {
                                        if (!capturedUrls.contains(u)) capturedUrls.add(u)
                                    }
                                    if (u.contains("/api/", true)) {
                                        request?.requestHeaders?.forEach { (k, v) ->
                                            if (v.isNotBlank() &&
                                                (k.equals("x-player-key", true) ||
                                                    k.startsWith("x-", true) ||
                                                    k.equals("authorization", true))
                                            ) {
                                                capturedApiHeaders[k] = v
                                            }
                                        }
                                    }
                                }
                                if (isBlockedHost) {
                                    return WebResourceResponse(
                                        "text/plain",
                                        "utf-8",
                                        403,
                                        "Forbidden",
                                        mapOf("Access-Control-Allow-Origin" to "*"),
                                        ByteArrayInputStream("Forbidden".toByteArray())
                                    )
                                }
                                if (Regex("\\.(ts|m4s|aac)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                }
                                return null
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                pageLatch.countDown()
                            }
                        }
                        activeWebView = wv
                        wv.loadUrl(embedUrl)
                    }

                    pageLatch.await(6_500L, TimeUnit.MILLISECONDS)

                    // Chờ tối đa ~10.8s (thoát sớm ngay khi bắt được stream không nằm trong danh sách 403)
                    var infoObj: JSONObject? = null
                    for (attempt in 0 until 18) {
                        Thread.sleep(600L)
                        val infoLatch = CountDownLatch(1)
                        val infoRef = AtomicReference("")
                        val shouldClickPlay = attempt == 1
                        mainHandler.post {
                            val wv = activeWebView
                            if (wv == null) {
                                infoLatch.countDown()
                            } else {
                                val clickPart = if (shouldClickPlay) {
                                    "var pb=document.querySelector('video,.play,[class*=play],button');if(pb)pb.click();"
                                } else ""
                                val js = "(function(){try{$clickPart" +
                                    "var vids=Array.from(document.querySelectorAll('video,source')).map(function(v){return v.currentSrc||v.src||'';}).filter(Boolean);" +
                                    "var btns=Array.from(document.querySelectorAll('button,[role=button],select option')).map(function(b){return (b.innerText||b.textContent||'').trim();}).filter(function(s){return s.length>0&&s.length<40;});" +
                                    "var res=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return e.name;}):[];" +
                                    "return JSON.stringify({vids:vids,btns:btns.slice(0,12),res:res.slice(0,30)});}catch(e){return '';}})();"
                                wv.evaluateJavascript(js) { raw ->
                                    infoRef.set(raw.orEmpty())
                                    infoLatch.countDown()
                                }
                            }
                        }
                        infoLatch.await(1_800L, TimeUnit.MILLISECONDS)
                        val rawInfo = infoRef.get().orEmpty()
                        if (rawInfo.isNotBlank() && rawInfo != "null" && rawInfo != "\"\"") {
                            runCatching {
                                val unquoted = if (rawInfo.startsWith("\"")) JSONObject("{\"v\":$rawInfo}").getString("v") else rawInfo
                                val parsed = JSONObject(unquoted)
                                infoObj = parsed
                                val vidsArr = parsed.optJSONArray("vids")
                                if (vidsArr != null) {
                                    synchronized(capturedUrls) {
                                        for (i in 0 until vidsArr.length()) {
                                            val v = vidsArr.optString(i)
                                            if (v.startsWith("http") && !capturedUrls.contains(v)) capturedUrls.add(v)
                                        }
                                    }
                                }
                                val resArr = parsed.optJSONArray("res")
                                if (resArr != null) {
                                    synchronized(capturedUrls) {
                                        for (i in 0 until resArr.length()) {
                                            val r = resArr.optString(i)
                                            if (r.startsWith("http") && !r.contains("palledanswer") && !r.contains("cloudflareinsights")) {
                                                if (!capturedUrls.contains(r)) capturedUrls.add(r)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        val hasNonBlockedVideo = synchronized(capturedUrls) {
                            capturedUrls.any { u ->
                                val cu = u.substringBefore('?').lowercase()
                                val isBlocked = blockedHosts.any { bh -> u.contains(bh, ignoreCase = true) }
                                !isBlocked &&
                                    !u.contains("tropascdn", true) &&
                                    !cu.endsWith(".vtt") && !cu.endsWith(".srt") &&
                                    (cu.endsWith(".m3u8") || cu.endsWith(".mp4") || cu.endsWith(".mpd") ||
                                        u.contains("hakunaymatata", true) || u.contains("dash-mpd", true) || u.contains("nextclickcdn", true))
                            }
                        }
                        if (hasNonBlockedVideo) break
                    }

                    mainHandler.post {
                        runCatching {
                            activeWebView?.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause();});", null)
                        }
                    }

                    infoObj?.optJSONArray("btns")?.let { btns ->
                        for (i in 0 until btns.length()) {
                            val b = btns.optString(i)
                            if (b.isNotBlank() && !lastButtons.contains(b)) lastButtons.add(b)
                        }
                    }
                    if (lastButtons.isNotEmpty()) {
                        trace.appendLine("WebView DOM buttons: ${lastButtons.joinToString()}")
                    }
                    if (capturedApiHeaders.isNotEmpty()) {
                        trace.appendLine("WebView captured API headers: $capturedApiHeaders")
                    }
                    val finalUrls = synchronized(capturedUrls) { capturedUrls.toList() }
                    if (finalUrls.isNotEmpty()) {
                        trace.appendLine("WebView network URLs (${finalUrls.size}): ${finalUrls.take(15).joinToString()}")
                    }
                    cont.resume(finalUrls)
                }.onFailure {
                    cont.resume(emptyList())
                }
            }
        }

    suspend fun fetchAsync(
        url: String,
        rangeHeader: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): WebFetchResult =
        suspendCoroutine { cont ->
            workerPool.execute {
                cont.resume(fetchSync(url, rangeHeader, extraHeaders))
            }
        }

    fun fetchSync(
        url: String,
        rangeHeader: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): WebFetchResult {
        val wv = activeWebView ?: return WebFetchResult(-1, "", "", "", ByteArray(0), "No active WebView")
        val id = reqCounter.getAndIncrement()
        val pf = PendingFetch()
        pending[id] = pf

        val quotedUrl = JSONObject.quote(url)
        val headersScript = buildString {
            extraHeaders.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) {
                    append("hdrs[").append(JSONObject.quote(k)).append("]=").append(JSONObject.quote(v)).append(";")
                }
            }
            if (!rangeHeader.isNullOrBlank()) {
                append("hdrs['Range']=").append(JSONObject.quote(rangeHeader)).append(";")
            }
        }

        val js = "(function(){var rid=$id;var hdrs={};$headersScript" +
            "fetch($quotedUrl,{method:'GET',headers:hdrs,credentials:'same-origin'})" +
            ".then(function(r){var ct=r.headers.get('content-type')||'';var cr=r.headers.get('content-range')||'';var srv=r.headers.get('server')||'';" +
            "return r.arrayBuffer().then(function(buf){var bytes=new Uint8Array(buf);var parts=[];" +
            "for(var i=0;i<bytes.length;i+=4096){parts.push(String.fromCharCode.apply(null,bytes.subarray(i,i+4096)));}" +
            "window.CS4WVBridge.onOk(rid,r.status,ct,cr,srv,btoa(parts.join('')));});})" +
            ".catch(function(e){window.CS4WVBridge.onErr(rid,String(e));});})();"

        mainHandler.post {
            runCatching { wv.evaluateJavascript(js, null) }.onFailure { err ->
                pending.remove(id)?.let {
                    it.ref.set(WebFetchResult(-1, "", "", "", ByteArray(0), err.message ?: "evaluateJavascript failed"))
                    it.latch.countDown()
                }
            }
        }
        val completed = pf.latch.await(18_000L, TimeUnit.MILLISECONDS)
        if (!completed) {
            pending.remove(id)
            return WebFetchResult(-1, "", "", "", ByteArray(0), "WebView fetch timeout")
        }
        return pf.ref.get() ?: WebFetchResult(-1, "", "", "", ByteArray(0), "Empty WebView result")
    }
}

private object LocalHlsProxy {
    private data class DashSession(
        val baseDirUrl: String,
        val manifestUrl: String,
        val headers: Map<String, String>
    )

    private val pool = Executors.newCachedThreadPool()
    private val dashSessions = ConcurrentHashMap<String, DashSession>()
    private val dashCounter = AtomicLong(1L)

    private val proxyClient by lazy {
        app.baseClient.newBuilder()
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var port: Int = -1

    @Synchronized
    fun ensureStarted(): String {
        val existing = serverSocket
        if (existing != null && !existing.isClosed && port > 0) {
            return "http://127.0.0.1:$port"
        }
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        val baseUrl = "http://127.0.0.1:$port"
        pool.execute {
            while (!ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                pool.execute { handleClient(client, baseUrl) }
            }
        }
        return baseUrl
    }

    fun registerDashSession(manifestUrl: String, headers: Map<String, String>): String {
        val base = ensureStarted()
        val id = "d${dashCounter.getAndIncrement()}"
        val baseDir = manifestUrl.substringBeforeLast('/') + "/"
        dashSessions[id] = DashSession(baseDir, manifestUrl, headers)
        val fileName = manifestUrl.substringAfterLast('/').substringBefore('?').ifBlank { "manifest.mpd" }
        return "$base/dash/$id/$fileName"
    }

    private fun resolveRelativeUrl(baseDirUrl: String, relPart: String): String {
        val hostRoot = Regex("https?://[^/]+").find(baseDirUrl)?.value.orEmpty()
        return when {
            relPart.startsWith("http://", true) || relPart.startsWith("https://", true) -> relPart
            relPart.startsWith("//") -> "https:$relPart"
            relPart.startsWith("/") -> "$hostRoot$relPart"
            else -> "${baseDirUrl.trimEnd('/')}/$relPart"
        }
    }

    private fun handleClient(socket: Socket, proxyBase: String) {
        socket.use { sock ->
            sock.soTimeout = 25_000
            val reader = BufferedInputStream(sock.getInputStream()).bufferedReader(Charsets.UTF_8)
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            val method = parts.getOrNull(0) ?: "GET"
            val path = parts.getOrNull(1) ?: "/"
            var rangeHeader: String? = null
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(":").trim()
                }
            }

            var targetUrl = ""
            var extraHeaders: Map<String, String> = emptyMap<String, String>()
            var dashSessionId: String? = null
            var dashSession: DashSession? = null

            if (path.startsWith("/dash/")) {
                val afterDash = path.removePrefix("/dash/")
                val slashIdx = afterDash.indexOf('/')
                if (slashIdx <= 0) {
                    writeHttp(sock, 400, "text/plain", "", ByteArray(0), method)
                    return
                }
                val sid = afterDash.substring(0, slashIdx)
                val relPart = afterDash.substring(slashIdx + 1)
                val sess = dashSessions[sid]
                if (sess == null) {
                    writeHttp(sock, 404, "text/plain", "", ByteArray(0), method)
                    return
                }
                dashSessionId = sid
                dashSession = sess
                extraHeaders = sess.headers
                targetUrl = if (relPart.substringBefore('?').endsWith(".mpd", ignoreCase = true)) {
                    sess.manifestUrl
                } else {
                    resolveRelativeUrl(sess.baseDirUrl, relPart)
                }
            } else {
                val encodedTarget = path.substringAfter("?u=", "").substringBefore("&")
                if (encodedTarget.isBlank()) {
                    writeHttp(sock, 400, "text/plain", "", ByteArray(0), method)
                    return
                }
                targetUrl = URLDecoder.decode(encodedTarget, "UTF-8")
            }

            var status = -1
            var ct = ""
            var cr = ""
            var bytes = ByteArray(0)
            var errMsg: String? = null

            // 1) Thử OkHttp trước (dùng proxyClient tắt CookieJar để giữ nguyên Cookie Edge-Cache)
            runCatching {
                val reqBuilder = okhttp3.Request.Builder().url(targetUrl)
                val hasCustomUa = extraHeaders.keys.any { it.equals("User-Agent", ignoreCase = true) }
                if (!hasCustomUa) {
                    reqBuilder.header("User-Agent", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36")
                }
                extraHeaders.forEach { (k, v) ->
                    if (k.isNotBlank() && v.isNotBlank()) {
                        reqBuilder.header(k, v)
                    }
                }
                if (dashSession == null && extraHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
                    reqBuilder.header("Referer", "https://vidnext.pro/")
                    reqBuilder.header("Origin", "https://vidnext.pro")
                }
                if (!rangeHeader.isNullOrBlank()) {
                    reqBuilder.header("Range", rangeHeader)
                }
                proxyClient.newCall(reqBuilder.build()).execute().use { resp ->
                    status = resp.code
                    ct = resp.header("Content-Type").orEmpty()
                    cr = resp.header("Content-Range").orEmpty()
                    bytes = resp.body?.bytes() ?: ByteArray(0)
                }
            }.onFailure { err ->
                errMsg = err.message
            }

            // 2) Fallback sang WebView fetch() nếu không có Cookie đặc biệt và OkHttp lỗi/403
            if ((status !in 200..299 || bytes.isEmpty()) && !extraHeaders.containsKey("Cookie")) {
                val result = WebViewStreamBridge.fetchSync(targetUrl, rangeHeader, extraHeaders)
                status = result.status
                ct = result.contentType
                cr = result.contentRange
                bytes = result.bytes
                errMsg = result.error
            }

            if (status !in 200..299 || bytes.isEmpty()) {
                val errBody = (errMsg ?: "Proxy HTTP $status").toByteArray(Charsets.UTF_8)
                writeHttp(sock, if (status in 400..599) status else 502, "text/plain", "", errBody, method)
                return
            }

            val headAscii = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1)
            val isM3u8 = targetUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
                ct.contains("mpegurl", ignoreCase = true) ||
                headAscii.trimStart().startsWith("#EXTM3U")
            val isMpd = targetUrl.substringBefore('?').endsWith(".mpd", ignoreCase = true) ||
                ct.contains("dash+xml", ignoreCase = true) ||
                headAscii.contains("<MPD", ignoreCase = true)

            if (isM3u8) {
                val rewritten = rewriteM3u8(String(bytes, Charsets.UTF_8), targetUrl, proxyBase)
                writeHttp(
                    sock = sock,
                    status = 200,
                    contentType = "application/vnd.apple.mpegurl",
                    contentRange = "",
                    body = rewritten.toByteArray(Charsets.UTF_8),
                    method = method
                )
            } else if (isMpd) {
                val rawMpd = String(bytes, Charsets.UTF_8)
                val rewrittenMpd = if (dashSessionId != null && dashSession != null) {
                    rewriteMpd(rawMpd, dashSessionId, dashSession, proxyBase)
                } else {
                    rawMpd
                }
                writeHttp(
                    sock = sock,
                    status = 200,
                    contentType = "application/dash+xml",
                    contentRange = "",
                    body = rewrittenMpd.toByteArray(Charsets.UTF_8),
                    method = method
                )
            } else {
                var outBytes = bytes
                var finalCt = ct.ifBlank { "application/octet-stream" }
                val isFmp4 = headAscii.contains("ftyp") || headAscii.contains("styp") ||
                    headAscii.contains("moof") || headAscii.contains("sidx") || headAscii.contains("emsg")
                if (isFmp4) {
                    finalCt = if (targetUrl.contains("audio", true)) "audio/mp4" else "video/mp4"
                } else if (headAscii.startsWith("WEBVTT")) {
                    finalCt = "text/vtt"
                } else {
                    // Tìm sync byte TS 0x47 (cách nhau 188 byte) để bỏ phần đầu giả PNG nếu có
                    val maxScan = minOf(bytes.size - 377, 4096)
                    for (i in 0..maxScan) {
                        if (bytes[i] == 0x47.toByte() &&
                            bytes[i + 188] == 0x47.toByte() &&
                            bytes[i + 376] == 0x47.toByte()
                        ) {
                            if (i > 0) outBytes = bytes.copyOfRange(i, bytes.size)
                            finalCt = "video/mp2t"
                            break
                        }
                    }
                }
                writeHttp(
                    sock = sock,
                    status = status,
                    contentType = finalCt,
                    contentRange = cr,
                    body = outBytes,
                    method = method
                )
            }
        }
    }

    private fun rewriteMpd(raw: String, sessionId: String, session: DashSession, proxyBase: String): String {
        val baseUrlRegex = Regex("<BaseURL([^>]*)>([^<]+)</BaseURL>", RegexOption.IGNORE_CASE)
        return baseUrlRegex.replace(raw) { m ->
            val attrs = m.groupValues[1]
            val inner = m.groupValues[2].trim()
            val cleanInner = inner.substringBefore('?')
            val rewritten = when {
                inner.contains("nextclickcdn", ignoreCase = true) -> {
                    "$proxyBase/dash/$sessionId/"
                }
                inner.startsWith("http://", true) || inner.startsWith("https://", true) -> {
                    val subId = "d${dashCounter.getAndIncrement()}"
                    if (cleanInner.endsWith(".mp4", true) || cleanInner.endsWith(".m4s", true) ||
                        cleanInner.endsWith(".webm", true) || cleanInner.endsWith(".mkv", true)
                    ) {
                        val baseDir = inner.substringBeforeLast('/') + "/"
                        val fileName = inner.substringAfterLast('/')
                        dashSessions[subId] = DashSession(baseDir, session.manifestUrl, session.headers)
                        "$proxyBase/dash/$subId/$fileName"
                    } else {
                        val normBase = if (inner.endsWith("/")) inner else "$inner/"
                        dashSessions[subId] = DashSession(normBase, session.manifestUrl, session.headers)
                        "$proxyBase/dash/$subId/"
                    }
                }
                else -> inner
            }
            "<BaseURL$attrs>$rewritten</BaseURL>"
        }
    }

    fun rewriteM3u8(raw: String, sourceUrl: String, proxyBase: String): String {
        val baseDir = sourceUrl.substringBeforeLast('/')
        val hostRoot = Regex("https?://[^/]+").find(sourceUrl)?.value.orEmpty()
        fun resolveAbs(u: String): String = when {
            u.startsWith("http://", true) || u.startsWith("https://", true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "$hostRoot$u"
            else -> "$baseDir/$u"
        }
        fun wrap(abs: String): String = "$proxyBase/proxy?u=${URLEncoder.encode(abs, "UTF-8")}"

        return raw.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    Regex("URI=\"([^\"]+)\"").replace(line) { m ->
                        val abs = resolveAbs(m.groupValues[1])
                        "URI=\"${wrap(abs)}\""
                    }
                }
                else -> wrap(resolveAbs(trimmed))
            }
        }
    }

    private fun writeHttp(
        sock: Socket,
        status: Int,
        contentType: String,
        contentRange: String,
        body: ByteArray,
        method: String
    ) {
        val statusText = when (status) {
            200 -> "OK"
            206 -> "Partial Content"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        val headers = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Accept-Ranges: bytes\r\n")
            if (contentRange.isNotBlank()) append("Content-Range: $contentRange\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        val out = sock.getOutputStream()
        out.write(headers.toByteArray(Charsets.UTF_8))
        if (!method.equals("HEAD", ignoreCase = true) && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }
}

data class VidNextData(
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val isSeries: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null
) {
    fun toJsonString(): String = JSONObject().apply {
        tmdbId?.let { put("tmdbId", it) }
        imdbId?.let { put("imdbId", it) }
        put("isSeries", isSeries)
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
    }.toString()

    companion object {
        fun fromJson(raw: String): VidNextData? = runCatching {
            val obj = JSONObject(raw)
            VidNextData(
                tmdbId = obj.optString("tmdbId").takeIf { it.isNotBlank() },
                imdbId = obj.optString("imdbId").takeIf { it.isNotBlank() },
                isSeries = obj.optBoolean("isSeries", false),
                season = if (obj.has("season")) obj.optInt("season") else null,
                episode = if (obj.has("episode")) obj.optInt("episode") else null
            )
        }.getOrNull()
    }
}

class VidNextProProvider : MainAPI() {
    override var mainUrl = "https://vidnext.pro"
    override var name = "VidNextPro"
    override val hasMainPage = true
    override var lang = "vi"
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val cinemetaBase = "https://v3-cinemeta.strem.io"
    private val cfKiller = CloudflareKiller()

    override val mainPage = mainPageOf(
        "$cinemetaBase/catalog/movie/top.json" to "Phim lẻ nổi bật",
        "$cinemetaBase/catalog/series/top.json" to "Phim bộ nổi bật",
        "$cinemetaBase/catalog/movie/year.json" to "Phim mới phát hành",
        "$cinemetaBase/catalog/series/imdbRating.json" to "Series đánh giá cao"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * 20
        val pagedUrl = if (page <= 1) request.data else request.data.replace(".json", "/skip=$skip.json")
        val json = JSONObject(app.get(pagedUrl).text)
        val metas = json.optJSONArray("metas") ?: return newHomePageResponse(request.name, emptyList(), false)
        val items = parseCinemetaList(metas)
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 20
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()

        if (clean.all { it.isDigit() } || clean.startsWith("tt", ignoreCase = true)) {
            return listOf(
                newMovieSearchResponse(
                    name = "VidNext Direct #$clean",
                    url = "direct://movie/$clean",
                    type = TvType.Movie
                )
            )
        }

        val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        val results = mutableListOf<SearchResponse>()
        listOf("movie", "series").forEach { mediaType ->
            runCatching {
                val json = JSONObject(app.get("$cinemetaBase/catalog/$mediaType/top/search=$encoded.json").text)
                json.optJSONArray("metas")?.let { results += parseCinemetaList(it) }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        return try {
            if (url.startsWith("direct://")) {
                val id = url.substringAfterLast("/")
                val payload = VidNextData(
                    tmdbId = id.takeIf { it.all(Char::isDigit) },
                    imdbId = id.takeIf { it.startsWith("tt", true) }
                ).toJsonString()
                return newMovieLoadResponse(
                    name = "VidNext #$id",
                    url = url,
                    type = TvType.Movie,
                    dataUrl = payload
                )
            }

            val isSeries = url.contains("/series/")
            val metaType = if (isSeries) "series" else "movie"
            val id = url.substringAfterLast("/").substringBefore(".json")
            val metaUrl = "$cinemetaBase/meta/$metaType/$id.json"
            val meta = JSONObject(app.get(metaUrl).text).getJSONObject("meta")

            val title = meta.optString("name", "VidNext Title")
            val poster = meta.optString("poster").takeIf { it.isNotBlank() }
            val backdrop = meta.optString("background").takeIf { it.isNotBlank() }
            val plot = meta.optString("description").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(meta.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val tmdbId = meta.optString("moviedb_id").takeIf { it.isNotBlank() && it != "0" }
            val imdbId = meta.optString("imdb_id").ifBlank { id }.takeIf { it.startsWith("tt") }

            if (isSeries) {
                val videos = meta.optJSONArray("videos")
                val episodes = buildList {
                    if (videos != null) {
                        for (i in 0 until videos.length()) {
                            val epObj = videos.getJSONObject(i)
                            val seasonNum = epObj.optInt("season", 1)
                            val epNum = epObj.optInt("episode", i + 1)
                            if (seasonNum <= 0) continue
                            val epData = VidNextData(
                                tmdbId = tmdbId,
                                imdbId = imdbId,
                                isSeries = true,
                                season = seasonNum,
                                episode = epNum
                            ).toJsonString()
                            add(
                                newEpisode(epData) {
                                    this.name = epObj.optString("title", "Episode $epNum")
                                    this.season = seasonNum
                                    this.episode = epNum
                                    this.posterUrl = epObj.optString("thumbnail").takeIf { it.isNotBlank() }
                                    this.description = epObj.optString("overview").takeIf { it.isNotBlank() }
                                }
                            )
                        }
                    }
                }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            } else {
                val movieData = VidNextData(
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    isSeries = false
                ).toJsonString()
                newMovieLoadResponse(title, url, TvType.Movie, movieData) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            }
        } catch (t: Throwable) {
            copyErrorToClipboard("load", t, url)
            throw ErrorLoadingException("CS4 Error (copied): ${t.message}")
        }
    }

    private fun parseCinemetaList(metas: org.json.JSONArray): List<SearchResponse> = buildList {
        for (i in 0 until metas.length()) {
            val item = metas.getJSONObject(i)
            val id = item.optString("id")
            val title = item.optString("name")
            if (id.isBlank() || title.isBlank()) continue
            val typeStr = item.optString("type", "movie")
            val isSeries = typeStr.equals("series", ignoreCase = true)
            val poster = item.optString("poster").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(item.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val detailUrl = "$cinemetaBase/meta/$typeStr/$id.json"
            if (isSeries) {
                add(
                    newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            } else {
                add(
                    newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            }
        }
    }

    private val pageHeaders = mapOf(
        "Referer" to "https://vidnext.pro/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Origin" to "https://vidnext.pro",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private val mediaUserAgent = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val customCookies = mapOf<String, String>(
        // Add non-empty cf_clearance or session cookies here
    )

    private val activeCookies: Map<String, String>
        get() = customCookies.filterValues { it.isNotBlank() }

    private val serverHints = listOf("VidNext Primary (HLS Multi)", "Server Alpha (WebView Sniffer)", "Server Backup (MP4 / Direct)")

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = VidNextData.fromJson(data)
        val id = payload?.tmdbId?.takeIf { it.isNotBlank() }
            ?: payload?.imdbId?.takeIf { it.isNotBlank() }
            ?: Regex("/(?:movie|tv)/([^/?#-]+)").find(data)?.groupValues?.getOrNull(1)
            ?: "404378"
        val season = payload?.season
        val episode = payload?.episode
        val embedUrl = when {
            data.startsWith("http", ignoreCase = true) -> fixUrl(data)
            payload?.isSeries == true && season != null && episode != null -> {
                val s = season
                val e = episode
                "$mainUrl/tv/$id/$s/$e"
            }
            else -> "$mainUrl/movie/$id"
        }
        return extractFromVidNext(
            embedUrl = embedUrl,
            idForSubs = payload?.imdbId?.takeIf { it.isNotBlank() } ?: id,
            season = season,
            episode = episode,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    private suspend fun extractFromVidNext(
        embedUrl: String,
        idForSubs: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val trace = StringBuilder()
        trace.appendLine("EmbedURL: $embedUrl")
        var emittedCount = 0
        var hasHttpFailure = false
        val capturedIframes = mutableListOf<String>()
        val capturedResources = mutableListOf<String>()
        val interceptedHeaders = linkedMapOf<String, String>()

        return try {
            val response = app.get(
                url = embedUrl,
                headers = pageHeaders,
                cookies = activeCookies,
                interceptor = cfKiller
            )
            trace.appendLine("GET embed -> HTTP ${response.code}, finalUrl=${response.url}, len=${response.text.length}")
            val normalizedHtml = response.text.replace("\\/", "/")
            if (normalizedHtml.length <= 2500) {
                trace.appendLine("EmbedHTML: $normalizedHtml")
            }
            val doc = response.document

            fun isSubtitleUrl(url: String): Boolean {
                val clean = url.substringBefore('?').substringBefore('#').lowercase()
                return clean.endsWith(".vtt") || clean.endsWith(".srt") ||
                    clean.endsWith(".ass") || clean.endsWith(".ssa") ||
                    clean.endsWith(".sub") || clean.endsWith(".ttml") ||
                    clean.contains("/vtt/") || clean.contains("/subtitle/") || clean.contains("/msubt/")
            }

            val streamRegex = Regex(
                "https?://[^\\s\"'<>\\\\]+?\\.(?:m3u8|mp4|mpd)(?:\\?[^\\s\"'<>\\\\]*)?",
                RegexOption.IGNORE_CASE
            )
            val discoveredStreams = streamRegex.findAll(normalizedHtml)
                .map { it.value }
                .filter { !isSubtitleUrl(it) }
                .distinct()
                .toMutableList()

            // 1) Soi JS bundle để lấy x-player-key, cơ chế giải mã sources[].link & mã source=
            val bundlePath = Regex("src=\"(/assets/[^\"]+\\.js)\"").find(normalizedHtml)?.groupValues?.getOrNull(1)
            val discoveredSourceIds = linkedSetOf("f3xr")
            var playerKey: String? = null
            if (bundlePath != null) {
                val bundleUrl = fixUrl(bundlePath)
                val cacheKey = "$bundleUrl#v4"
                val cachedClues = cachedBundleClues[cacheKey]
                val cachedKey = cachedBundleKeys[cacheKey]
                if (cachedClues != null && !cachedKey.isNullOrBlank()) {
                    playerKey = cachedKey
                    trace.appendLine("JS playerKey (cached): ${cachedKey.take(12)}... (len=${cachedKey.length})")
                    trace.appendLine("JS bundle clues (cached): $cachedClues")
                    Regex("source=([A-Za-z0-9_-]{2,14})(?:[\"'`&]|\\s|$)").findAll(cachedClues).forEach {
                        val sId = it.groupValues[1]
                        if (sId !in setOf("null", "imdb_id", "tmdb", "true", "false")) {
                            discoveredSourceIds.add(sId)
                        }
                    }
                } else {
                    runCatching {
                        app.get(
                            url = bundleUrl,
                            headers = pageHeaders,
                            cookies = activeCookies,
                            timeout = 6L
                        ).text
                    }.getOrNull()?.let { jsText ->
                        val directKey = Regex("[\"']x-player-key[\"']\\s*:\\s*[\"']([A-Za-z0-9_-]{16,128})[\"']", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        val varName = Regex("[\"']x-player-key[\"']\\s*:\\s*([A-Za-z_\$][A-Za-z0-9_\$]*)", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        val varValue = if (!varName.isNullOrBlank()) {
                            Regex("(?:^|[,;\\s])" + Regex.escape(varName) + "\\s*=\\s*[\"'`]([A-Za-z0-9_-]{16,128})[\"'`]")
                                .find(jsText)?.groupValues?.getOrNull(1)
                        } else null
                        val hex64Fallback = Regex("[\"'`]([a-f0-9]{64})[\"'`]", RegexOption.IGNORE_CASE)
                            .find(jsText)?.groupValues?.getOrNull(1)
                        playerKey = directKey ?: varValue ?: hex64Fallback
                        if (!playerKey.isNullOrBlank()) {
                            cachedBundleKeys[cacheKey] = playerKey!!
                            trace.appendLine("JS playerKey (${varName ?: "hex"}): ${playerKey!!.take(12)}... (len=${playerKey!!.length})")
                        } else {
                            trace.appendLine("JS playerKey NOT found (var=$varName)")
                        }

                        val apiMatches = Regex("[`\"']([^`\"'\\s]{0,60}(?:/api/stream|source=|dash-mpd|nextclickcdn)[^`\"'\\s]{0,80})[`\"']", RegexOption.IGNORE_CASE)
                            .findAll(jsText)
                            .map { it.groupValues[1] }
                            .distinct()
                            .take(10)
                            .toMutableList()
                        Regex("x-player-key|f3xr|/api/stream/v1/|dash-mpd|nextclickcdn|e716f19ab4d25edc", RegexOption.IGNORE_CASE)
                            .findAll(jsText)
                            .take(8)
                            .forEach { m ->
                                val start = maxOf(0, m.range.first - 80)
                                val end = minOf(jsText.length, m.range.last + 260)
                                val snippet = jsText.substring(start, end).replace("\n", " ")
                                apiMatches += "CTX[$snippet]"
                            }
                        val clueSummary = apiMatches.joinToString(" | ")
                        Regex("source=([A-Za-z0-9_-]{2,14})(?:[\"'`&]|\\s|$)").findAll(clueSummary).forEach {
                            val sId = it.groupValues[1]
                            if (sId !in setOf("null", "imdb_id", "tmdb", "true", "false")) {
                                discoveredSourceIds.add(sId)
                            }
                        }
                        cachedBundleClues[cacheKey] = clueSummary
                        trace.appendLine("JS bundle clues (${apiMatches.size}): $clueSummary")
                    }
                }
            }

            // 2) Gọi trực tiếp VidNext Stream API (/api/stream/v1/movie/{id} & ?source=...) kèm x-player-key
            val discoveredSubtitles = linkedMapOf<String, String>()
            val apiBasePath = run {
                val cleanEmbed = embedUrl.substringBefore("?")
                when {
                    cleanEmbed.contains("/tv/") -> {
                        val tvPart = cleanEmbed.substringAfter("/tv/").trim('/')
                        val normalizedTv = tvPart.replace("-", "/")
                        "$mainUrl/api/stream/v1/tv/$normalizedTv"
                    }
                    cleanEmbed.contains("/movie/") -> {
                        val movieId = cleanEmbed.substringAfter("/movie/").trim('/')
                        "$mainUrl/api/stream/v1/movie/$movieId"
                    }
                    else -> ""
                }
            }
            val apiHeaders = linkedMapOf<String, String>().apply {
                putAll(pageHeaders)
                put("Referer", embedUrl)
                put("Origin", mainUrl)
                put("Accept", "application/json, text/plain, */*")
                if (!playerKey.isNullOrBlank()) {
                    put("x-player-key", playerKey!!)
                }
            }
            val apiQueue = mutableListOf<String>()
            val visitedApi = linkedSetOf<String>()

            fun parseApiJsonBody(body: String, targetStreams: MutableList<String>) {
                streamRegex.findAll(body).forEach { m ->
                    if (!isSubtitleUrl(m.value) && !discoveredStreams.contains(m.value) && !targetStreams.contains(m.value)) {
                        targetStreams += m.value
                    }
                }
                runCatching {
                    val obj = JSONObject(body)
                    val sourcesArr = obj.optJSONArray("sources")
                    if (sourcesArr != null) {
                        for (i in 0 until sourcesArr.length()) {
                            val sObj = sourcesArr.optJSONObject(i) ?: continue
                            val tracksArr = sObj.optJSONArray("tracks")
                            if (tracksArr != null) {
                                for (tIdx in 0 until tracksArr.length()) {
                                    val tr = tracksArr.optJSONObject(tIdx) ?: continue
                                    val trFile = tr.optString("file").trim()
                                    val trLabel = tr.optString("label").ifBlank { "Sub #${tIdx + 1}" }
                                    if (trFile.startsWith("http", true)) {
                                        discoveredSubtitles.putIfAbsent(trFile, trLabel)
                                    }
                                }
                            }
                            listOf("url", "file", "src", "stream", "proxy", "link").forEach { key ->
                                val rawVal = sObj.optString(key).trim()
                                if (rawVal.isBlank()) return@forEach
                                val absVal = when {
                                    rawVal.startsWith("http", true) -> rawVal
                                    rawVal.startsWith("/api/stream/") && !rawVal.contains("/subtitles") -> "$mainUrl$rawVal"
                                    else -> ""
                                }
                                if (absVal.isNotBlank() && !isSubtitleUrl(absVal) &&
                                    !discoveredStreams.contains(absVal) && !targetStreams.contains(absVal)
                                ) {
                                    targetStreams += absVal
                                }
                            }
                        }
                    }
                }
                Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                    .findAll(body)
                    .forEach { m -> discoveredSubtitles.putIfAbsent(m.value, "") }
            }

            if (apiBasePath.isNotBlank()) {
                apiQueue.add(apiBasePath)
                discoveredSourceIds.forEach { srcId -> apiQueue.add("$apiBasePath?source=$srcId") }
                var qIdx = 0
                while (qIdx < apiQueue.size && visitedApi.size < 8) {
                    val apiUrl = apiQueue[qIdx++]
                    if (!visitedApi.add(apiUrl)) continue
                    runCatching {
                        val apiRes = app.get(
                            url = apiUrl,
                            headers = apiHeaders,
                            cookies = activeCookies,
                            timeout = 6L
                        )
                        val body = apiRes.text.replace("\\/", "/")
                        val apiPath = apiUrl.removePrefix(mainUrl)
                        trace.appendLine("API [$apiPath] -> HTTP ${apiRes.code}: ${body.take(500).replace("\n", " ")}")
                        parseApiJsonBody(body, discoveredStreams)
                        Regex("\"(?:source|sourceId|id)\"\\s*:\\s*\"([A-Za-z0-9_-]{2,14})\"")
                            .findAll(body)
                            .forEach { m ->
                                val candSrc = m.groupValues[1]
                                if (candSrc !in setOf("null", "true", "false", "movie", "tv", "sub", "auto")) {
                                    discoveredSourceIds.add(candSrc)
                                    val nextUrl = "$apiBasePath?source=$candSrc"
                                    if (!visitedApi.contains(nextUrl) && !apiQueue.contains(nextUrl)) {
                                        apiQueue.add(nextUrl)
                                    }
                                }
                            }
                    }.onFailure { err ->
                        val apiPath = apiUrl.removePrefix(mainUrl)
                        trace.appendLine("API [$apiPath] error: ${err.message}")
                    }
                }
                if (discoveredSubtitles.isEmpty() && apiHeaders.containsKey("x-player-key")) {
                    val subEndpoint = apiBasePath.replace("/api/stream/v1/movie/", "/api/stream/v1/subtitles/")
                        .replace("/api/stream/v1/tv/", "/api/stream/v1/subtitles/")
                    if (subEndpoint != apiBasePath) {
                        runCatching {
                            val subApiRes = app.get(subEndpoint, headers = apiHeaders, cookies = activeCookies, timeout = 4L)
                            val subBody = subApiRes.text.replace("\\/", "/")
                            trace.appendLine("API [${subEndpoint.removePrefix(mainUrl)}] -> HTTP ${subApiRes.code}: ${subBody.take(300).replace("\n", " ")}")
                            Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
                                .findAll(subBody)
                                .forEach { m -> discoveredSubtitles.putIfAbsent(m.value, "") }
                        }
                    }
                }
            }

            if (discoveredStreams.isEmpty()) {
                val iframes = doc.select("iframe[src], iframe[data-src]")
                trace.appendLine("Nested iframes found: ${iframes.size}")
                iframes.forEach { iframe ->
                    val frameSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (frameSrc.isNotBlank() && !frameSrc.startsWith("about:")) {
                        val absFrame = fixUrl(frameSrc)
                        if (!capturedIframes.contains(absFrame)) capturedIframes.add(absFrame)
                        trace.appendLine("Probing iframe: $absFrame")
                        runCatching {
                            val subRes = app.get(
                                url = absFrame,
                                headers = pageHeaders + ("Referer" to embedUrl),
                                cookies = activeCookies,
                                interceptor = cfKiller
                            )
                            trace.appendLine("Iframe HTTP ${subRes.code}, len=${subRes.text.length}")
                            val subHtml = subRes.text.replace("\\/", "/")
                            streamRegex.findAll(subHtml).forEach { m ->
                                if (!discoveredStreams.contains(m.value)) discoveredStreams += m.value
                            }
                        }.onFailure { err ->
                            trace.appendLine("Iframe error: ${err.message}")
                        }
                    }
                }
            }

            if (discoveredStreams.isEmpty()) {
                trace.appendLine("Running WebViewResolver on: $embedUrl")
                val resolver = WebViewResolver(
                    interceptUrl = Regex("(?:\\.(m3u8|mp4|mpd)(\\?.*)?$|dash-mpd)", RegexOption.IGNORE_CASE),
                    additionalUrls = listOf(Regex("vidnext|stream|cdn|hls|manifest|playlist|master|api|dash-mpd|nextclickcdn|hakunaymatata", RegexOption.IGNORE_CASE)),
                    userAgent = null,
                    useOkhttp = false,
                    script = "(function(){setTimeout(function(){var b=document.querySelector('video,.play,[class*=play],button');if(b)b.click();},600);var f=Array.from(document.querySelectorAll('iframe')).map(function(x){return 'IFRAME:'+(x.src||x.getAttribute('data-src')||'');});var r=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return 'RES:'+e.name;}):[];return f.concat(r).join('\\n');})();",
                    scriptCallback = { res ->
                        res.lines().map { it.trim() }.forEach { line ->
                            when {
                                line.startsWith("IFRAME:http") -> {
                                    val u = line.removePrefix("IFRAME:")
                                    if (!capturedIframes.contains(u)) capturedIframes.add(u)
                                }
                                line.startsWith("RES:http") -> {
                                    val u = line.removePrefix("RES:")
                                    if (!capturedResources.contains(u)) capturedResources.add(u)
                                }
                            }
                        }
                    },
                    timeout = 20_000L
                )
                val resolvedDoc = app.get(
                    url = embedUrl,
                    headers = pageHeaders,
                    cookies = activeCookies,
                    interceptor = resolver
                )
                val sniffedUrl = resolvedDoc.url
                val reqHeaders = resolvedDoc.okhttpResponse.request.headers
                for (i in 0 until reqHeaders.size) {
                    interceptedHeaders[reqHeaders.name(i)] = reqHeaders.value(i)
                }
                trace.appendLine("WebViewResolver URL: $sniffedUrl")
                trace.appendLine("WebView captured iframes: ${capturedIframes.joinToString()}")
                trace.appendLine("WebView resources (${capturedResources.size}): ${capturedResources.filter { !it.contains("palledanswer") && !it.contains("cloudflareinsights") }.take(10).joinToString()}")
                trace.appendLine("WebView intercepted req headers: $interceptedHeaders")
                if (sniffedUrl.isNotBlank() &&
                    sniffedUrl != embedUrl &&
                    !sniffedUrl.contains(".vtt", ignoreCase = true) &&
                    !sniffedUrl.contains(".srt", ignoreCase = true)
                ) {
                    discoveredStreams += sniffedUrl
                }
            }

            trace.appendLine("Discovered streams (${discoveredStreams.size}): ${discoveredStreams.joinToString()}")

            val workingDirectCandidates = mutableListOf<Triple<String, String, Pair<String, Map<String, String>>>>()
            val workingProxyCandidates = mutableListOf<Triple<String, String, String>>()
            val failedCandidates = mutableListOf<Triple<String, String, Pair<String, Map<String, String>>>>()
            val detectedHlsUrls = linkedSetOf<String>()
            val capturedMpdBodies = linkedMapOf<String, String>()

            discoveredStreams.distinct().forEachIndexed { idx, streamUrl ->
                val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                probeAndClassifyStream(
                    rawUrl = streamUrl,
                    baseLabel = label,
                    embedUrl = embedUrl,
                    capturedIframes = capturedIframes,
                    interceptedHeaders = interceptedHeaders,
                    effectiveKey = playerKey,
                    detectedHlsUrls = detectedHlsUrls,
                    capturedMpdBodies = capturedMpdBodies,
                    workingDirectCandidates = workingDirectCandidates,
                    failedCandidates = failedCandidates,
                    trace = trace
                )
            }

            // Nếu chưa có stream HTTP 200 nào, dùng WebViewStreamBridge để đọc nội dung /api/stream/v1 và bắt link fallback
            if (workingDirectCandidates.isEmpty()) {
                val ctx = appContext
                if (ctx != null) {
                    val blockedHosts = failedCandidates.mapNotNull { (failedUrl, _, _) ->
                        Regex("https?://([^/:?#]+)", RegexOption.IGNORE_CASE)
                            .find(failedUrl)?.groupValues?.getOrNull(1)?.lowercase()
                    }.toSet()
                    if (blockedHosts.isNotEmpty()) {
                        trace.appendLine("WebView blocked failed hosts: ${blockedHosts.joinToString()}")
                    }
                    val bridgeUrls = runCatching {
                        WebViewStreamBridge.prepare(ctx, embedUrl, trace, blockedHosts)
                    }.getOrDefault(emptyList())

                    val bridgeApiHeaders = linkedMapOf<String, String>().apply {
                        if (!playerKey.isNullOrBlank()) put("x-player-key", playerKey!!)
                        putAll(WebViewStreamBridge.getCapturedApiHeaders())
                    }

                    // Đọc JSON của các endpoint /api/stream/ trên chính VidNext qua same-origin fetch kèm x-player-key
                    val extraStreamsFromBridge = mutableListOf<String>()
                    val allBridgeApiTargets = (bridgeUrls.filter { it.startsWith("$mainUrl/api/", ignoreCase = true) } +
                        apiQueue.filter { !visitedApi.contains(it) && bridgeApiHeaders.isNotEmpty() }).distinct().take(6)
                    allBridgeApiTargets.forEach { apiUrl ->
                        val apiProbe = WebViewStreamBridge.fetchAsync(apiUrl, extraHeaders = bridgeApiHeaders)
                        val apiBody = if (apiProbe.bytes.isNotEmpty()) String(apiProbe.bytes, Charsets.UTF_8).replace("\\/", "/") else ""
                        trace.appendLine("WebView API [${apiUrl.removePrefix(mainUrl)}] -> HTTP ${apiProbe.status}: ${apiBody.take(500).replace("\n", " ")}")
                        if (apiBody.isNotBlank()) {
                            parseApiJsonBody(apiBody, extraStreamsFromBridge)
                        }
                    }

                    bridgeUrls.filter {
                        !isSubtitleUrl(it) &&
                            (Regex("\\.(m3u8|mp4|mpd)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(it) ||
                                it.contains("dash-mpd", true) ||
                                it.contains("hakunaymatata", true) ||
                                it.contains("nextclickcdn", true)) &&
                            !discoveredStreams.contains(it) &&
                            !extraStreamsFromBridge.contains(it)
                    }.forEach { extraUrl ->
                        extraStreamsFromBridge += extraUrl
                    }

                    val effectiveKey = bridgeApiHeaders["x-player-key"] ?: playerKey
                    extraStreamsFromBridge.forEachIndexed { idx, extraUrl ->
                        trace.appendLine("Extra stream from WebView/API: $extraUrl")
                        val label = "$name Mirror #${idx + 1}"
                        probeAndClassifyStream(
                            rawUrl = extraUrl,
                            baseLabel = label,
                            embedUrl = embedUrl,
                            capturedIframes = capturedIframes,
                            interceptedHeaders = interceptedHeaders,
                            effectiveKey = effectiveKey,
                            detectedHlsUrls = detectedHlsUrls,
                            capturedMpdBodies = capturedMpdBodies,
                            workingDirectCandidates = workingDirectCandidates,
                            failedCandidates = failedCandidates,
                            trace = trace
                        )
                    }

                    // Nếu vẫn chưa có direct HTTP 200, thử WebView Proxy trên các stream tìm được
                    if (workingDirectCandidates.isEmpty()) {
                        val proxyCandidates = (extraStreamsFromBridge + discoveredStreams).distinct()
                        for ((idx, candidateUrl) in proxyCandidates.withIndex()) {
                            val isBlocked = blockedHosts.any { bh -> candidateUrl.contains(bh, ignoreCase = true) }
                            if (isBlocked || candidateUrl.contains("tropascdn", true)) continue
                            val hdrsForCand = if (candidateUrl.startsWith(mainUrl, ignoreCase = true)) bridgeApiHeaders else emptyMap<String, String>()
                            val wvProbe = WebViewStreamBridge.fetchAsync(candidateUrl, extraHeaders = hdrsForCand)
                            val wvErrPart = if (!wvProbe.error.isNullOrBlank()) ", err=${wvProbe.error}" else ""
                            trace.appendLine(
                                "WebView fetch(stream) -> HTTP ${wvProbe.status} (srv=${wvProbe.server}, ct=${wvProbe.contentType}, len=${wvProbe.bytes.size}$wvErrPart)"
                            )
                            if (wvProbe.status in 200..299 && wvProbe.bytes.isNotEmpty()) {
                                val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                                val bodyStr = String(wvProbe.bytes, Charsets.UTF_8)
                                workingProxyCandidates += Triple(candidateUrl, label, bodyStr)
                                break
                            }
                        }
                    }
                }
            }

            // Ưu tiên phát các link HTTP 200 thành công; chỉ fallback link lỗi nếu không có link nào sống
            workingDirectCandidates.forEach { (streamUrl, label, refAndHdrs) ->
                val (workingReferer, workingHeaders) = refAndHdrs
                val cleanExtraHeaders = workingHeaders.filterKeys { !it.equals("Referer", ignoreCase = true) }
                val isHls = streamUrl.contains(".m3u8", ignoreCase = true) || detectedHlsUrls.contains(streamUrl)
                val isDash = !isHls && (streamUrl.contains(".mpd", ignoreCase = true) || capturedMpdBodies.containsKey(streamUrl))

                if (isHls) {
                    emittedCount += emitM3u8WithQualities(
                        sourceLabel = label,
                        masterUrl = streamUrl,
                        refererUrl = workingReferer,
                        playbackHeaders = workingHeaders,
                        cleanExtraHeaders = cleanExtraHeaders,
                        callback = callback
                    )
                } else if (isDash) {
                    val mpdBody = capturedMpdBodies[streamUrl].orEmpty()
                    val mpdPointsToDeadCdn = mpdBody.contains("nextclickcdn", ignoreCase = true)
                    val needsCookieProxy = mpdPointsToDeadCdn || cleanExtraHeaders.containsKey("Cookie")
                    if (needsCookieProxy) {
                        // Proxy trước để đảm bảo Cookie: Edge-Cache-Cookie được gửi kèm mọi segment và sửa BaseURL tương đối
                        emitDashProxyLink(label, streamUrl, workingHeaders, callback)
                        emittedCount++
                        if (!mpdPointsToDeadCdn) {
                            emitDashDirectLink(label, streamUrl, workingReferer, cleanExtraHeaders, callback)
                            emittedCount++
                        }
                    } else {
                        emitDashDirectLink(label, streamUrl, workingReferer, cleanExtraHeaders, callback)
                        emittedCount++
                    }
                } else {
                    callback.invoke(
                        newExtractorLink(
                            source = label,
                            name = "$label [Direct]",
                            url = streamUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = workingReferer
                            this.headers = cleanExtraHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    emittedCount++
                }
            }

            if (emittedCount == 0 && workingProxyCandidates.isNotEmpty()) {
                workingProxyCandidates.forEach { (streamUrl, label, playlistText) ->
                    val proxyBase = LocalHlsProxy.ensureStarted()
                    val proxyMasterUrl = "$proxyBase/proxy?u=${URLEncoder.encode(streamUrl, "UTF-8")}"
                    if (streamUrl.contains(".m3u8", ignoreCase = true) || playlistText.startsWith("#EXTM3U")) {
                        emittedCount += emitM3u8FromText(
                            sourceLabel = "$label [WV-Proxy]",
                            masterUrl = streamUrl,
                            proxyMasterUrl = proxyMasterUrl,
                            proxyBase = proxyBase,
                            playlistText = playlistText,
                            callback = callback
                        )
                    } else {
                        callback.invoke(
                            newExtractorLink(
                                source = "$label [WV-Proxy]",
                                name = "$label [WV-Proxy Direct]",
                                url = proxyMasterUrl,
                                type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = ""
                                this.quality = Qualities.Unknown.value
                            }
                        )
                        emittedCount++
                    }
                }
            }

            if (emittedCount == 0 && failedCandidates.isNotEmpty()) {
                hasHttpFailure = true
                val (streamUrl, label, refAndHdrs) = failedCandidates.first()
                val (workingReferer, workingHeaders) = refAndHdrs
                val cleanExtraHeaders = workingHeaders.filterKeys { !it.equals("Referer", ignoreCase = true) }
                if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                    emittedCount += emitM3u8WithQualities(
                        sourceLabel = label,
                        masterUrl = streamUrl,
                        refererUrl = workingReferer,
                        playbackHeaders = workingHeaders,
                        cleanExtraHeaders = cleanExtraHeaders,
                        callback = callback
                    )
                } else {
                    callback.invoke(
                        newExtractorLink(
                            source = label,
                            name = "$label [Direct]",
                            url = streamUrl,
                            type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = workingReferer
                            this.headers = cleanExtraHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    emittedCount++
                }
            }

            discoveredSubtitles.entries.forEachIndexed { idx, (subUrl, subLabel) ->
                val displayLabel = if (subLabel.isNotBlank()) "VidNext [$subLabel]" else "VidNext Sub #${idx + 1}"
                subtitleCallback.invoke(SubtitleFile(displayLabel, subUrl))
            }

            // 1) Web <track> & embedded VTT/SRT subtitle extraction
            doc.select("track[src], track[data-src]").forEach { track ->
                val subUrl = track.attr("src").ifBlank { track.attr("data-src") }
                val lang = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Web Sub" } }
                if (subUrl.isNotBlank()) {
                    subtitleCallback.invoke(SubtitleFile(lang, fixUrl(subUrl)))
                }
            }
            val subRegex = Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
            subRegex.findAll(normalizedHtml).map { it.value }.distinct().forEachIndexed { idx, subUrl ->
                subtitleCallback.invoke(SubtitleFile("Web Track #${idx + 1}", subUrl))
            }

            SubtitleApiBridge.fetchExternalSubtitles(
                tmdbOrImdbId = idForSubs,
                season = season,
                episode = episode,
                subtitleCallback = subtitleCallback,
                onError = { tag, err ->
                    trace.appendLine("Sub error [$tag]: ${err.message}")
                    copyErrorToClipboard(tag, err, embedUrl)
                }
            )

            trace.appendLine("Total emitted links: $emittedCount")
            copyLogToClipboard(
                tag = if (emittedCount == 0 || hasHttpFailure) "loadLinks_ERROR" else "loadLinks_OK",
                content = trace.toString(),
                showToastNotice = (emittedCount == 0 || hasHttpFailure)
            )

            emittedCount > 0
        } catch (t: Throwable) {
            trace.appendLine("Exception: ${t.message}")
            copyErrorToClipboard("loadLinks", t, trace.toString())
            throw ErrorLoadingException("VidNext LoadLinks failed: ${t.message}")
        }
    }

    private suspend fun emitDashDirectLink(
        label: String,
        streamUrl: String,
        workingReferer: String,
        cleanExtraHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(
                source = label,
                name = "$label [DASH Direct]",
                url = streamUrl,
                type = ExtractorLinkType.DASH
            ) {
                this.referer = workingReferer
                this.headers = cleanExtraHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun emitDashProxyLink(
        label: String,
        streamUrl: String,
        workingHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val proxyMpdUrl = LocalHlsProxy.registerDashSession(streamUrl, workingHeaders)
        callback.invoke(
            newExtractorLink(
                source = "$label [Proxy]",
                name = "$label [DASH Proxy]",
                url = proxyMpdUrl,
                type = ExtractorLinkType.DASH
            ) {
                this.referer = ""
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun probeAndClassifyStream(
        rawUrl: String,
        baseLabel: String,
        embedUrl: String,
        capturedIframes: List<String>,
        interceptedHeaders: Map<String, String>,
        effectiveKey: String?,
        detectedHlsUrls: MutableSet<String>,
        capturedMpdBodies: MutableMap<String, String>,
        workingDirectCandidates: MutableList<Triple<String, String, Pair<String, Map<String, String>>>>,
        failedCandidates: MutableList<Triple<String, String, Pair<String, Map<String, String>>>>,
        trace: StringBuilder
    ) {
        val expanded = expandDashBlobCandidate(rawUrl, trace)
        for ((candUrl, tagSuffix, candExtraHdrs) in expanded) {
            val label = if (tagSuffix.isNotBlank()) "$baseLabel ($tagSuffix)" else baseLabel
            val res = resolveWorkingPlaybackHeaders(
                streamUrl = candUrl,
                embedUrl = embedUrl,
                capturedIframes = capturedIframes,
                interceptedHeaders = interceptedHeaders,
                playerKey = effectiveKey,
                extraStreamHeaders = candExtraHdrs,
                detectedHlsUrls = detectedHlsUrls,
                capturedMpdBodies = capturedMpdBodies,
                trace = trace
            )
            if (res.third in 200..299) {
                workingDirectCandidates += Triple(candUrl, label, res.first to res.second)
                break
            } else {
                failedCandidates += Triple(candUrl, label, res.first to res.second)
            }
        }
    }

    private fun getRawQueryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', "").substringBefore('#')
        if (q.isEmpty()) return null
        for (pair in q.split('&')) {
            val eqIdx = pair.indexOf('=')
            val k = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            if (k == key) {
                val v = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
                return runCatching { URLDecoder.decode(v.replace("+", "%2B"), "UTF-8") }.getOrDefault(v)
            }
        }
        return null
    }

    private fun expandDashBlobCandidate(
        rawUrl: String,
        trace: StringBuilder
    ): List<Triple<String, String, Map<String, String>>> {
        if (!rawUrl.contains("blob=", ignoreCase = true)) {
            return listOf(Triple(rawUrl, "", emptyMap<String, String>()))
        }
        val out = mutableListOf<Triple<String, String, Map<String, String>>>()
        runCatching {
            val blobRaw = getRawQueryParam(rawUrl, "blob").orEmpty().trim()
            if (blobRaw.isNotEmpty()) {
                var normB64 = blobRaw.replace('-', '+').replace('_', '/').replace("\\s+".toRegex(), "")
                while (normB64.length % 4 != 0) normB64 += "="
                val decodedJson = String(Base64.decode(normB64, Base64.DEFAULT), Charsets.UTF_8)
                val obj = JSONObject(decodedJson)
                val base = obj.optString("base").trim()
                val cookie = obj.optString("cookie").trim()
                val fileName = getRawQueryParam(rawUrl, "filename")?.trim()?.takeIf { it.isNotBlank() } ?: "index_web.mpd"
                if (base.startsWith("http", ignoreCase = true)) {
                    val normBase = if (base.endsWith("/")) base else "$base/"
                    val directUrl = "$normBase${fileName.trimStart('/')}"
                    val hdrs = if (cookie.isNotBlank()) mapOf("Cookie" to cookie) else emptyMap<String, String>()
                    trace.appendLine("Decoded dash-mpd blob -> $directUrl (cookieLen=${cookie.length})")
                    out += Triple(directUrl, "Direct CDN", hdrs)
                    if (!fileName.equals("index.mpd", ignoreCase = true)) {
                        out += Triple("$normBase" + "index.mpd", "Direct CDN Alt", hdrs)
                    }
                }
            }
        }.onFailure { err ->
            trace.appendLine("Decode dash-mpd blob error: ${err.message}")
        }
        out += Triple(rawUrl, "Proxy CDN", emptyMap<String, String>())
        return out
    }

    private suspend fun resolveWorkingPlaybackHeaders(
        streamUrl: String,
        embedUrl: String,
        capturedIframes: List<String>,
        interceptedHeaders: Map<String, String>,
        playerKey: String?,
        extraStreamHeaders: Map<String, String> = emptyMap<String, String>(),
        detectedHlsUrls: MutableSet<String>,
        capturedMpdBodies: MutableMap<String, String>? = null,
        trace: StringBuilder
    ): Triple<String, Map<String, String>, Int> {
        val candidates = mutableListOf<Pair<String, Map<String, String>>>()

        val interceptedRef = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
        val interceptedOrigin = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value.orEmpty()
        val interceptedUa = interceptedHeaders.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: mediaUserAgent

        if (streamUrl.startsWith(mainUrl, ignoreCase = true)) {
            val sameOriginHdrs = linkedMapOf(
                "User-Agent" to mediaUserAgent,
                "Accept" to "*/*",
                "Referer" to embedUrl,
                "Origin" to mainUrl
            )
            if (!playerKey.isNullOrBlank()) {
                sameOriginHdrs["x-player-key"] = playerKey
            }
            candidates += embedUrl to sameOriginHdrs
        }

        // Nếu có Edge-Cache-Cookie từ blob=, ưu tiên thử không Referer & Referer vidnext.pro trước
        if (extraStreamHeaders.isNotEmpty()) {
            candidates += "" to (mapOf("User-Agent" to interceptedUa, "Accept" to "*/*") + extraStreamHeaders)
            candidates += "$mainUrl/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$mainUrl/"
            ) + extraStreamHeaders)
            candidates += "$mainUrl/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$mainUrl/",
                "Origin" to mainUrl
            ) + extraStreamHeaders)
        }

        // 1) Replay đúng bộ header WebView đã gửi (kể cả sec-ch-ua*, Origin, Referer, User-Agent) + Sec-Fetch-*
        if (interceptedHeaders.isNotEmpty()) {
            val fullMap = linkedMapOf<String, String>()
            interceptedHeaders.forEach { (k, v) ->
                if (v.isNotBlank() && !k.equals("Accept", ignoreCase = true)) {
                    fullMap[k] = v
                }
            }
            fullMap["Accept"] = "*/*"
            fullMap["Sec-Fetch-Site"] = "cross-site"
            fullMap["Sec-Fetch-Mode"] = "cors"
            fullMap["Sec-Fetch-Dest"] = "empty"
            fullMap.putAll(extraStreamHeaders)
            candidates += interceptedRef to fullMap
        }
        if (interceptedRef.isNotBlank() || interceptedOrigin.isNotBlank()) {
            val map = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
            if (interceptedRef.isNotBlank()) map["Referer"] = interceptedRef
            if (interceptedOrigin.isNotBlank()) map["Origin"] = interceptedOrigin
            map.putAll(extraStreamHeaders)
            candidates += interceptedRef to map
        }

        // 2) Thử từng iframe con mà VidNext đã nhúng
        capturedIframes.forEach { iframeUrl ->
            val iframeOrigin = Regex("https?://[^/]+").find(iframeUrl)?.value
            if (!iframeOrigin.isNullOrBlank()) {
                candidates += "$iframeOrigin/" to (mapOf(
                    "User-Agent" to interceptedUa,
                    "Accept" to "*/*",
                    "Referer" to "$iframeOrigin/",
                    "Origin" to iframeOrigin
                ) + extraStreamHeaders)
            }
        }

        // 3) Thử VidNext referer & tự refer CDN host & không Referer
        candidates += "$mainUrl/" to (mapOf(
            "User-Agent" to interceptedUa,
            "Accept" to "*/*",
            "Referer" to "$mainUrl/",
            "Origin" to mainUrl
        ) + extraStreamHeaders)
        val streamOrigin = Regex("https?://[^/]+").find(streamUrl)?.value
        if (!streamOrigin.isNullOrBlank()) {
            candidates += "$streamOrigin/" to (mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$streamOrigin/",
                "Origin" to streamOrigin
            ) + extraStreamHeaders)
        }
        candidates += "" to (mapOf("User-Agent" to interceptedUa, "Accept" to "*/*") + extraStreamHeaders)

        val wvCookie = runCatching { CookieManager.getInstance().getCookie(streamUrl) }.getOrNull().orEmpty()
        if (wvCookie.isNotBlank()) {
            trace.appendLine("WebView Cookie for stream host: ${wvCookie.take(80)}")
        }

        val isMp4 = streamUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true)
        val preflightTimeout = if (streamUrl.contains(".mpd", true) ||
            streamUrl.contains("nextclickcdn", true) ||
            streamUrl.contains("dash-mpd", true)
        ) 10L else 5L
        var lastCode = -1
        for ((ref, hdrs) in candidates.distinctBy {
            it.first + "|" + it.second["Origin"].orEmpty() + "|" + it.second.containsKey("Sec-Fetch-Site") + "|" + it.second["Cookie"].orEmpty()
        }) {
            val reqHdrs = linkedMapOf<String, String>()
            reqHdrs.putAll(hdrs)
            if (isMp4) reqHdrs["Range"] = "bytes=0-511"
            val mergedCookie = listOfNotNull(
                extraStreamHeaders["Cookie"]?.takeIf { it.isNotBlank() },
                wvCookie.takeIf { it.isNotBlank() }
            ).distinct().joinToString("; ")
            if (mergedCookie.isNotBlank()) reqHdrs["Cookie"] = mergedCookie
            var errMsg = ""
            val res = try {
                // Không dùng cfKiller trong preflight để tránh treo 30s x 4 = 120s timeout toàn bộ loadLinks
                // Nếu đã có Cookie thủ công (Edge-Cache-Cookie), truyền activeCookies rỗng để tránh ghi đè Cookie
                app.get(
                    url = streamUrl,
                    headers = reqHdrs,
                    cookies = if (reqHdrs.containsKey("Cookie")) emptyMap<String, String>() else activeCookies,
                    timeout = preflightTimeout
                )
            } catch (t: Throwable) {
                errMsg = "${t.javaClass.simpleName}: ${t.message}"
                null
            }
            val code = res?.code ?: -1
            lastCode = code
            val srv = res?.headers?.get("server") ?: res?.headers?.get("Server") ?: ""
            val ct = res?.headers?.get("content-type") ?: res?.headers?.get("Content-Type") ?: ""
            val errPart = if (errMsg.isNotBlank()) ", err=$errMsg" else ""
            trace.appendLine(
                "Preflight [ref=${ref.ifBlank { "none" }} | org=${hdrs["Origin"].orEmpty()} | sec=${hdrs.containsKey("Sec-Fetch-Site")} | ck=${reqHdrs.containsKey("Cookie")}] -> HTTP $code (srv=$srv, ct=$ct$errPart)"
            )
            if (code in 200..299) {
                val bodyText = res?.text.orEmpty()
                if (ct.contains("mpegurl", ignoreCase = true) || bodyText.trimStart().startsWith("#EXTM3U")) {
                    detectedHlsUrls.add(streamUrl)
                } else if (streamUrl.contains(".mpd", true) ||
                    ct.contains("dash", true) ||
                    bodyText.contains("<MPD", ignoreCase = true)
                ) {
                    capturedMpdBodies?.put(streamUrl, bodyText)
                    trace.appendLine("  MPD head (${bodyText.length}B): ${bodyText.take(450).replace("\n", " ")}")
                }
                val finalHdrs = if (mergedCookie.isNotBlank()) hdrs + ("Cookie" to mergedCookie) else hdrs
                return Triple(ref, finalHdrs, code)
            } else if (res != null && res.text.isNotBlank()) {
                trace.appendLine("  Err body: ${res.text.take(200).replace("\n", " ")}")
            }
        }
        val fallbackHeaders = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
        fallbackHeaders.putAll(extraStreamHeaders)
        if (interceptedOrigin.isNotBlank()) fallbackHeaders["Origin"] = interceptedOrigin
        val fallbackRef = interceptedRef.ifBlank {
            capturedIframes.firstOrNull()?.let { Regex("https?://[^/]+").find(it)?.value?.plus("/") } ?: "$mainUrl/"
        }
        return Triple(fallbackRef, fallbackHeaders, lastCode)
    }

    private suspend fun emitM3u8FromText(
        sourceLabel: String,
        masterUrl: String,
        proxyMasterUrl: String,
        proxyBase: String,
        playlistText: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = proxyMasterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = ""
                this.quality = Qualities.Unknown.value
            }
        )
        count++

        var pendingResHeight: Int? = null
        val baseDir = masterUrl.substringBeforeLast('/')
        val hostRoot = Regex("https?://[^/]+").find(masterUrl)?.value ?: ""
        playlistText.lines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pendingResHeight = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            } else if (line.isNotEmpty() && !line.startsWith("#") && pendingResHeight != null) {
                val absVariant = when {
                    line.startsWith("http") -> line
                    line.startsWith("/") -> "$hostRoot$line"
                    else -> "$baseDir/$line"
                }
                val proxyVariantUrl = "$proxyBase/proxy?u=${URLEncoder.encode(absVariant, "UTF-8")}"
                val height = pendingResHeight!!
                val qualityVal = when {
                    height >= 2160 -> Qualities.P2160.value
                    height >= 1440 -> Qualities.P1440.value
                    height >= 1080 -> Qualities.P1080.value
                    height >= 720 -> Qualities.P720.value
                    height >= 480 -> Qualities.P480.value
                    height >= 360 -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback.invoke(
                    newExtractorLink(
                        source = sourceLabel,
                        name = "$sourceLabel ${height}p",
                        url = proxyVariantUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = qualityVal
                    }
                )
                count++
                pendingResHeight = null
            }
        }
        return count
    }

    private suspend fun emitM3u8WithQualities(
        sourceLabel: String,
        masterUrl: String,
        refererUrl: String,
        playbackHeaders: Map<String, String>,
        cleanExtraHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = refererUrl
                this.headers = cleanExtraHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        count++

        runCatching {
            val playlist = app.get(masterUrl, headers = playbackHeaders, cookies = activeCookies).text
            val lines = playlist.lines()
            var pendingResHeight: Int? = null
            val baseDir = masterUrl.substringBeforeLast('/')
            val hostRoot = Regex("https?://[^/]+").find(masterUrl)?.value ?: ""
            lines.forEach { rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val res = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    pendingResHeight = res
                } else if (line.isNotEmpty() && !line.startsWith("#") && pendingResHeight != null) {
                    val variantUrl = when {
                        line.startsWith("http") -> line
                        line.startsWith("/") -> "$hostRoot$line"
                        else -> "$baseDir/$line"
                    }
                    val height = pendingResHeight!!
                    val qualityVal = when {
                        height >= 2160 -> Qualities.P2160.value
                        height >= 1440 -> Qualities.P1440.value
                        height >= 1080 -> Qualities.P1080.value
                        height >= 720 -> Qualities.P720.value
                        height >= 480 -> Qualities.P480.value
                        height >= 360 -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = sourceLabel,
                            name = "$sourceLabel ${height}p",
                            url = variantUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = refererUrl
                            this.headers = cleanExtraHeaders
                            this.quality = qualityVal
                        }
                    )
                    count++
                    pendingResHeight = null
                }
            }
        }
        return count
    }

    companion object {
        private const val LOG_TAG = "VidNextPro"

        @Volatile
        var appContext: Context? = null

        private val cachedBundleClues = ConcurrentHashMap<String, String>()
        private val cachedBundleKeys = ConcurrentHashMap<String, String>()
    }

    private fun copyLogToClipboard(tag: String, content: String, showToastNotice: Boolean = false) {
        val report = "[CS4 VidNextPro] [$tag]\n$content"
        Log.d(LOG_TAG, report)
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("CS4_Log", report))
                if (showToastNotice) {
                    Toast.makeText(ctx, "CS4: Đã copy log [$tag] vào Clipboard", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                Log.e(LOG_TAG, "Clipboard copy failed", err)
            }
        }
    }

    private fun copyErrorToClipboard(tag: String, error: Throwable, extra: String = "") {
        val report = buildString {
            appendLine("${error.message ?: "Unknown error"}")
            if (extra.isNotBlank()) appendLine("Context: $extra")
            appendLine(error.stackTraceToString())
        }
        Log.e(LOG_TAG, "[$tag] $report")
        copyLogToClipboard(tag, report, showToastNotice = true)
    }
}
