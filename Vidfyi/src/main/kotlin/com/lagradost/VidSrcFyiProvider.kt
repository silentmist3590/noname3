package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho VidSrc.fyi (Android 7 TV Box):
 * - Tránh kẹt IPv6 hoặc DNS nhà mạng chặn vidsrc.fyi / vidsrc.sh / OpenSubtitles / SubDL / TMDB.
 */
private object VidSrcFyiDns {
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private const val TTL_MS = 300_000L

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    val ipv4SystemFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = false) }
    val dohFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = true) }

    private fun isIpLiteral(host: String): Boolean =
        host.all { it.isDigit() || it == '.' } || host.contains(':')

    private fun isUsableIpv4(addr: InetAddress): Boolean =
        addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress

    private fun lookup(hostname: String, preferDohFirst: Boolean): List<InetAddress> {
        if (isIpLiteral(hostname)) return Dns.SYSTEM.lookup(hostname)
        val now = System.currentTimeMillis()
        if (!preferDohFirst) {
            cache[hostname]?.let { (ts, list) ->
                if (now - ts < TTL_MS && list.isNotEmpty()) return list
            }
        }
        if (preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        val sysAll = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull().orEmpty()
        val sysV4 = sysAll.filter { isUsableIpv4(it) }
        if (sysV4.isNotEmpty() && !preferDohFirst) {
            cache[hostname] = now to sysV4
            return sysV4
        }
        if (!preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        if (sysV4.isNotEmpty()) return sysV4
        if (sysAll.isNotEmpty()) return sysAll
        throw UnknownHostException("DNS failed: $hostname")
    }

    private fun queryDoh(hostname: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A"
        )
        for (ep in endpoints) {
            val addrs = runCatching {
                val req = Request.Builder().url(ep).header("Accept", "application/dns-json").build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val ans = json.optJSONArray("Answer") ?: return@use emptyList()
                    val out = ArrayList<InetAddress>(ans.length())
                    for (i in 0 until ans.length()) {
                        val item = ans.optJSONObject(i) ?: continue
                        if (item.optInt("type", 0) != 1) continue
                        val ip = item.optString("data").trim()
                        if (ip.isEmpty()) continue
                        val addr = InetAddress.getByName(ip)
                        if (isUsableIpv4(addr)) out.add(addr)
                    }
                    out
                }
            }.getOrNull().orEmpty()
            if (addrs.isNotEmpty()) return addrs
        }
        return emptyList()
    }
}

/**
 * Proxy HTTP nội bộ 127.0.0.1 cho ExoPlayer VidSrc.fyi (FixedThreadPool(4), cache header tối đa 32 mục):
 * - Chuyển mọi request HTTPS từ ExoPlayer Android 7 (dễ lỗi 2001 TLS/DNS & 2004 thiếu header) qua OkHttp + VidSrcFyiDns (IPv4 + DoH 1.1.1.1) + TLS Android 7.
 * - Tự phát hiện payload #EXTM3U động kể cả URL không có đuôi .m3u8 (ví dụ saffronandsky.space/pl/...) và viết lại mọi link variant/audio/key/segment về 127.0.0.1.
 * - Hỗ trợ RANGE 206 streaming cho MP4 lớn & tự tước byte ảnh giả (.png/.jpg/.css) trước gói MPEG-TS 0x47 (giữ nguyên #EXT-X-KEY / #EXT-X-MAP / fMP4).
 */
private object VidSrcFyiLocalProxy {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile var clients: List<OkHttpClient> = emptyList()
    @Volatile var ua: String = ""
    @Volatile var desktopUa: String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    @Volatile var defaultReferer: String = "https://stellarconductornexus.com/"

    private const val MAX_STREAM_IN_MEMORY = 8 * 1024 * 1024L
    private const val PLAYLIST_CACHE_TTL_MS = 15_000L
    private const val VOD_PLAYLIST_CACHE_TTL_MS = 300_000L
    private val headerCounter = AtomicInteger(0)
    private val headerStore = object : LinkedHashMap<String, Map<String, String>>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > 32
    }
    private data class CachedPlaylist(val ts: Long, val ttlMs: Long, val finalUrl: String, val bytes: ByteArray)
    private val playlistCache = object : LinkedHashMap<String, CachedPlaylist>(36, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaylist>?): Boolean =
            size > 28
    }
    private val loggedErrKeys = Collections.synchronizedSet(LinkedHashSet<String>())
    private val originTokens = ConcurrentHashMap<String, Pair<String, String>>()
    @Volatile private var lastTokenEntry: Pair<String, String>? = null

    fun clearRuntimeLogs() {
        loggedErrKeys.clear()
        originTokens.clear()
        lastTokenEntry = null
    }

    private fun originOf(url: String): String =
        Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.getOrNull(1)?.lowercase() ?: ""

    fun registerToken(origin: String, name: String, value: String) {
        val o = originOf(origin)
        val n = name.trim().ifBlank { "token" }
        val v = value.trim()
        if (o.isBlank() || v.isBlank()) return
        val pair = n to v
        originTokens[o] = pair
        lastTokenEntry = pair
    }

    fun extractAndRegisterToken(url: String) {
        val o = originOf(url)
        if (o.isBlank()) return
        val q = url.substringAfter('?', "").substringBefore('#')
        if (q.isBlank()) return
        for (kv in q.split('&')) {
            val k = kv.substringBefore('=')
            if (k == "token" || k == "cast_token") {
                val v = runCatching { URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
                if (v.isNotBlank()) registerToken(o, k, v)
            }
        }
    }

    fun stampToken(url: String, forceFallback: Boolean = false): String {
        val fragIdx = url.indexOf('#')
        val baseUrl = if (fragIdx >= 0) url.substring(0, fragIdx) else url
        val frag = if (fragIdx >= 0) url.substring(fragIdx) else ""
        if (!baseUrl.startsWith("http", ignoreCase = true)) return url
        if (Regex("""(?:^|[?&])(?:token|cast_token)=[^&]+""").containsMatchIn(baseUrl)) return url
        val o = originOf(baseUrl)
        val tok = (originTokens[o] ?: if (forceFallback) lastTokenEntry else null) ?: return url
        val sep = if (baseUrl.contains('?')) "&" else "?"
        return baseUrl + sep + tok.first + "=" + URLEncoder.encode(tok.second, "UTF-8") + frag
    }

    fun seedPlaylist(requestUrl: String, finalUrl: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > 524_288) return
        val txt = stripBomAndLeading(String(bytes, Charsets.UTF_8))
        if (!txt.startsWith("#EXTM3U")) return
        val isStaticOrVod = txt.contains("#EXT-X-STREAM-INF", true) || txt.contains("#EXT-X-ENDLIST", true)
        val ttl = if (isStaticOrVod) VOD_PLAYLIST_CACHE_TTL_MS else PLAYLIST_CACHE_TTL_MS
        val stampedReq = stampToken(requestUrl)
        val stampedFinal = if (finalUrl.isNotBlank()) stampToken(finalUrl) else ""
        val entry = CachedPlaylist(System.currentTimeMillis(), ttl, finalUrl.ifBlank { requestUrl }, bytes)
        synchronized(playlistCache) {
            playlistCache[requestUrl] = entry
            if (stampedReq != requestUrl) playlistCache[stampedReq] = entry
            if (finalUrl.isNotBlank() && finalUrl != requestUrl) {
                playlistCache[finalUrl] = entry
            }
            if (stampedFinal.isNotBlank() && stampedFinal != finalUrl && stampedFinal != requestUrl) {
                playlistCache[stampedFinal] = entry
            }
        }
    }

    private fun logProxyFail(tag: String, code: Int, url: String) {
        val key = "$tag:$code:${url.take(96)}"
        if (loggedErrKeys.size < 10 && loggedErrKeys.add(key)) {
            ClipboardLogger.logAndCopy("PROXY/ERR", "$tag HTTP $code -> ${url.take(120)}")
            ClipboardLogger.flushNow()
        }
    }

    fun port(): Int = synchronized(this) {
        server?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "VidSrcFyi-LocalProxy").apply { isDaemon = true }
        }
        server = s
        pool = exec
        Thread {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    exec.execute { handle(c) }
                } catch (_: Throwable) {
                }
            }
        }.apply {
            name = "VidSrcFyi-ProxyAccept"
            isDaemon = true
            start()
        }
        s.localPort
    }

    fun registerHeaders(headers: Map<String, String>): String {
        val key = "h${headerCounter.incrementAndGet()}"
        synchronized(headerStore) {
            headerStore[key] = headers.toMap()
        }
        return key
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun isPlaylistUrl(u: String): Boolean =
        u.contains(".m3u8", true) ||
            u.contains("master.txt", true) ||
            u.contains("playlist.txt", true) ||
            u.contains("chunklist", true) ||
            u.contains("/pl/", true)

    fun wrap(
        url: String,
        playlist: Boolean = isPlaylistUrl(url),
        ref: String = defaultReferer,
        hk: String = "",
        raw: Boolean = false
    ): String {
        val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
        val rawPart = if (raw) "&raw=1" else ""
        return "http://127.0.0.1:${port()}/" + (if (playlist) "p.m3u8" else "seg") + "?u=" + enc(url) + "&r=" + enc(ref) + hkPart + rawPart
    }

    private fun abs(base: String, u: String): String {
        val clean = u.trim().replace("\\/", "/").replace(" ", "%20")
        if (clean.startsWith("http", ignoreCase = true)) return clean
        if (clean.startsWith("//")) return "https:$clean"
        val resolved = runCatching { URI(base).resolve(clean).toString() }.getOrNull()
        if (!resolved.isNullOrBlank() && resolved.startsWith("http", ignoreCase = true)) return resolved
        val origin = Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.getOrNull(1) ?: return clean
        return if (clean.startsWith("/")) origin + clean else base.substringBeforeLast('/') + "/" + clean
    }

    private fun stripBomAndLeading(s: String): String =
        s.removePrefix("\uFEFF").trimStart()

    private fun rewrite(text: String, base: String, ref: String, hk: String): String {
        val lines = text.removePrefix("\uFEFF").replace("\r\n", "\n").lines()
        val out = ArrayList<String>(lines.size)
        var nextIsPlaylist = false
        var nextIsSegment = false
        for (l in lines) {
            if (l.isBlank()) {
                out.add(l)
                continue
            }
            if (l.startsWith("#")) {
                val isMediaPl = l.startsWith("#EXT-X-MEDIA", true) || l.startsWith("#EXT-X-I-FRAME-STREAM-INF", true)
                val isRawBin = l.startsWith("#EXT-X-KEY", true) || l.startsWith("#EXT-X-MAP", true)
                val rewrittenLine = Regex("URI=[\"']([^\"']+)[\"']").replace(l) { m ->
                    val target = stampToken(abs(base, m.groupValues[1]))
                    val pl = if (isRawBin) false else (isMediaPl || isPlaylistUrl(target))
                    "URI=\"" + wrap(target, pl, ref, hk, raw = isRawBin) + "\""
                }
                out.add(rewrittenLine)
                if (l.startsWith("#EXT-X-STREAM-INF", true)) {
                    nextIsPlaylist = true
                    nextIsSegment = false
                } else if (l.startsWith("#EXTINF", true)) {
                    nextIsSegment = true
                    nextIsPlaylist = false
                }
            } else {
                val target = stampToken(abs(base, l.trim()))
                val pl = if (nextIsSegment) target.contains(".m3u8", true) else (nextIsPlaylist || isPlaylistUrl(target))
                nextIsPlaylist = false
                nextIsSegment = false
                out.add(wrap(target, pl, ref, hk))
            }
        }
        return out.joinToString("\n")
    }

    private fun params(raw: String): Map<String, String> =
        raw.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        }

    private fun isMp4Box(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val box = String(b, 4, 4, Charsets.ISO_8859_1)
        return box == "ftyp" || box == "moof" || box == "styp" || box == "sidx" || box == "free"
    }

    /** Tước header ảnh giả (.png/.jpg/.css) trước đồng bộ MPEG-TS 0x47 (lặp mỗi 188 byte). */
    private fun tsOffset(b: ByteArray): Int {
        if (b.size < 188 || isMp4Box(b)) return -1
        if (b[0] == 0x47.toByte() && (b.size % 188 == 0 || (b.size > 188 && b[188] == 0x47.toByte()))) return 0
        if (b.size < 377) return -1
        val lim = minOf(b.size - 376, 8192)
        for (i in 0 until lim) {
            if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return i
        }
        return -1
    }

    private fun buildSanitizedHeaders(stored: Map<String, String>?, ref: String, rangeHeader: String?): Map<String, String> {
        val reqHeaders = LinkedHashMap<String, String>()
        reqHeaders["User-Agent"] = ua.ifBlank { desktopUa }
        reqHeaders["Referer"] = ref
        stored?.forEach { (k, v) ->
            if (v.isBlank()) return@forEach
            val low = k.lowercase()
            if (low == "accept-encoding" || low == "host" || low == "connection" ||
                low == "content-length" || low == "range" || low == "if-modified-since" ||
                low == "if-none-match" || low == "x-requested-with"
            ) return@forEach
            reqHeaders[k] = v
        }
        if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
            reqHeaders["Range"] = rangeHeader
        }
        return reqHeaders
    }

    private fun executeUpstream(url: String, headers: Map<String, String>, method: String = "GET"): okhttp3.Response? {
        val activeClients = clients.ifEmpty { listOf(app.baseClient) }
        val targetOrigin = Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.getOrNull(1)?.let { "$it/" }
        val effUa = headers["User-Agent"]?.takeIf { it.isNotBlank() } ?: ua.ifBlank { desktopUa }
        val effRef = headers["Referer"]?.takeIf { it.startsWith("http") }
        val refOrigin = effRef?.let { Regex("""^(https?://[^/]+)""").find(it)?.groupValues?.getOrNull(1) }

        val headerSets = ArrayList<Map<String, String>>(7).apply {
            add(headers)
            if (refOrigin != null) {
                val originOnlyRef = "$refOrigin/"
                if (originOnlyRef != effRef) {
                    add(mapOf("User-Agent" to effUa, "Referer" to originOnlyRef, "Origin" to refOrigin))
                }
            }
            val noOrigin = LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                if (effRef != null) put("Referer", effRef)
            }
            if (noOrigin != headers) add(noOrigin)
            if (targetOrigin != null && targetOrigin != effRef) {
                add(mapOf("User-Agent" to effUa, "Referer" to targetOrigin))
            }
            add(mapOf("User-Agent" to effUa))
            if (desktopUa.isNotBlank() && desktopUa != effUa) {
                if (targetOrigin != null) add(mapOf("User-Agent" to desktopUa, "Referer" to targetOrigin))
                add(mapOf("User-Agent" to desktopUa))
            }
        }

        val candidateUrls = ArrayList<String>(2).apply {
            val stamped = stampToken(url)
            add(stamped)
            val fallbackStamped = stampToken(stamped, forceFallback = true)
            if (fallbackStamped != stamped) add(fallbackStamped)
        }

        var lastResp: okhttp3.Response? = null
        val retryableCodes = setOf(400, 401, 403, 406)
        for (reqUrl in candidateUrls) {
            for (hdrSet in headerSets) {
                for (client in activeClients) {
                    lastResp?.close()
                    lastResp = null
                    val resp = runCatching {
                        val rb = Request.Builder().url(reqUrl)
                        if (method == "HEAD") rb.head() else rb.get()
                        hdrSet.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                        client.newCall(rb.build()).execute()
                    }.getOrNull()
                    if (resp != null) {
                        if (resp.code in 200..399) return resp
                        lastResp = resp
                        if (resp.code !in retryableCodes) break
                    }
                }
                if (lastResp != null && lastResp.code !in retryableCodes) break
            }
            if (lastResp != null && lastResp.code !in retryableCodes) break
        }
        return lastResp
    }

    private fun handle(c: Socket) {
        var upstream: okhttp3.Response? = null
        try {
            c.soTimeout = 30_000
            val inp = BufferedReader(InputStreamReader(c.getInputStream()))
            val first = inp.readLine() ?: return
            var reqRange: String? = null
            var hLines = 0
            while (hLines < 64) {
                val l = inp.readLine() ?: break
                if (l.isEmpty()) break
                if (l.startsWith("Range:", ignoreCase = true)) {
                    reqRange = l.substringAfter(':').trim().takeIf { it.isNotBlank() }
                }
                hLines++
            }
            val reqParts = first.split(" ")
            val method = reqParts.getOrNull(0)?.uppercase() ?: "GET"
            val raw = reqParts.getOrNull(1) ?: return
            val out = c.getOutputStream()
            if (raw.startsWith("/ping")) {
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            val p = params(raw)
            val ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
            val hk = p["hk"].orEmpty()
            val isRawBin = p["raw"] == "1"
            val stored = if (hk.isNotBlank()) synchronized(headerStore) { headerStore[hk] } else null
            val rawTarget = p["u"]?.takeIf { it.startsWith("http") } ?: run {
                logProxyFail("BAD_URL", 400, raw)
                out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            val target = stampToken(rawTarget)

            val isLikelyPlaylist = raw.startsWith("/p.m3u8")
            if (isLikelyPlaylist) {
                val cached = synchronized(playlistCache) { playlistCache[target] ?: playlistCache[rawTarget] }
                if (cached != null && System.currentTimeMillis() - cached.ts < cached.ttlMs) {
                    val txt = String(cached.bytes, Charsets.UTF_8)
                    val body = rewrite(txt, cached.finalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                    return
                }
            }

            val reqHeaders = buildSanitizedHeaders(stored, ref, if (isLikelyPlaylist) null else reqRange)
            upstream = executeUpstream(target, reqHeaders, if (method == "HEAD" && !isLikelyPlaylist) "HEAD" else "GET")
            if (upstream == null) {
                logProxyFail("NET", 502, target)
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            val rCode = upstream.code
            val rCt = upstream.header("Content-Type") ?: "application/octet-stream"
            val rFinalUrl = upstream.request.url.toString()
            val rContentLen = upstream.header("Content-Length")?.toLongOrNull() ?: -1L
            val rContentRange = upstream.header("Content-Range")
            val rAcceptRanges = upstream.header("Accept-Ranges")

            if (rCode >= 400) {
                logProxyFail("UPSTREAM", rCode, rFinalUrl)
                out.write("HTTP/1.1 $rCode Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            // Streaming trực tiếp cho file video MP4 lớn hoặc response 206 Partial Content (tránh OOM trên TV 1GB)
            val isTextOrPlaylistCt = rCt.contains("mpegurl", true) || rCt.startsWith("text/", true)
            val shouldStreamDirect = !isLikelyPlaylist && !isTextOrPlaylistCt &&
                (rCode == 206 || rContentLen > MAX_STREAM_IN_MEMORY || method == "HEAD")
            if (shouldStreamDirect) {
                val statusLine = if (rCode == 206) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                val hdr = StringBuilder()
                hdr.append(statusLine).append("\r\n")
                hdr.append("Content-Type: ").append(rCt).append("\r\n")
                hdr.append("Access-Control-Allow-Origin: *\r\n")
                if (!rAcceptRanges.isNullOrBlank()) hdr.append("Accept-Ranges: ").append(rAcceptRanges).append("\r\n")
                if (!rContentRange.isNullOrBlank()) hdr.append("Content-Range: ").append(rContentRange).append("\r\n")
                if (rContentLen >= 0) hdr.append("Content-Length: ").append(rContentLen).append("\r\n")
                hdr.append("Connection: close\r\n\r\n")
                out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    upstream.body?.byteStream()?.use { bs ->
                        val buf = ByteArray(16_384)
                        while (true) {
                            val n = bs.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                out.flush()
                return
            }

            val bytes = upstream.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) {
                logProxyFail("EMPTY", 502, rFinalUrl)
                out.write("HTTP/1.1 502 Empty Body\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            val textHead = stripBomAndLeading(String(bytes, 0, minOf(bytes.size, 96), Charsets.UTF_8))
            val isM3u8Payload = !isRawBin && textHead.startsWith("#EXTM3U")
            if (isM3u8Payload) {
                val txt = String(bytes, Charsets.UTF_8)
                seedPlaylist(target, rFinalUrl, bytes)
                val body = rewrite(txt, rFinalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(body)
                out.flush()
                return
            }

            val off = if (isRawBin) -1 else tsOffset(bytes)
            val data = if (off > 0) bytes.copyOfRange(off, bytes.size) else bytes
            val type = if (off >= 0 && !isMp4Box(bytes)) "video/mp2t" else rCt
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            if (method != "HEAD") out.write(data)
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { upstream?.close() } catch (_: Throwable) {}
            try { c.close() } catch (_: Throwable) {}
        }
    }
}

/**
 * Server HTTP nội bộ 127.0.0.1 (LRU 16 mục ~2MB) giải nén .zip (SubDL) & .gz (OpenSubtitles) về UTF-8 thuần cho ExoPlayer.
 */
private object VidSrcFyiSubServer {
    private const val MAX_CACHE_ITEMS = 16
    private val lock = Any()
    private val counter = AtomicInteger(0)
    private val cache = object : LinkedHashMap<String, Pair<String, ByteArray>>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, ByteArray>>?): Boolean {
            return size > MAX_CACHE_ITEMS
        }
    }

    @Volatile
    private var boundPort: Int = -1

    private fun ensureStarted(): Int {
        if (boundPort > 0) return boundPort
        synchronized(lock) {
            if (boundPort > 0) return boundPort
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            boundPort = server.localPort
            val worker = Thread {
                while (true) {
                    val sock = try { server.accept() } catch (_: Throwable) { break }
                    handleSocket(sock)
                }
            }
            worker.name = "VidSrcFyi-SubServer"
            worker.isDaemon = true
            worker.start()
            return boundPort
        }
    }

    private fun handleSocket(sock: Socket) {
        try {
            sock.soTimeout = 3000
            val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
            val reqLine = reader.readLine() ?: return
            var headerLines = 0
            while (headerLines < 32) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                headerLines++
            }
            val parts = reqLine.split(' ')
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore('?') ?: ""
            val key = path.substringAfterLast('/')
            val entry = synchronized(lock) { cache[key] }

            val out = sock.getOutputStream()
            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            } else {
                val (mime, bytes) = entry
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(bytes)
            }
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    fun hostSubtitle(ext: String, utf8Bytes: ByteArray): String? {
        return try {
            val port = ensureStarted()
            val cleanExt = ext.lowercase().let { if (it in listOf("srt", "vtt", "ass", "ssa")) it else "srt" }
            val mime = when (cleanExt) {
                "vtt" -> "text/vtt; charset=utf-8"
                "ass", "ssa" -> "text/x-ssa; charset=utf-8"
                else -> "application/x-subrip; charset=utf-8"
            }
            val key = "sub_${counter.incrementAndGet()}.$cleanExt"
            synchronized(lock) { cache[key] = mime to utf8Bytes }
            "http://127.0.0.1:$port/sub/$key"
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Bộ tìm & giải nén phụ đề song song cho VidSrc.fyi (thuần OkHttp + ExecutorService):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio v3 fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (hỗ trợ keyless qua subdl.com + giải nén ZIP).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object VidSrcFyiSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val TMDB_BASE = "https://tmdb-proxy.silentmist3590.workers.dev/3"
    private const val TMDB_KEY = "c3d997893bf55c01f39f821b53781547"
    private const val TMDB_TOKEN =
        "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJiYmYxODFkOTRiMzk2MTg1ZDBhYmQ5NzA5M2ZkNDhlMCIsIm5iZiI6MTY5MjUzNzk2MS45MTgwMDAyLCJzdWIiOiI2NGUyMTQ2OTM3MTA5NzAxMWM1NDk3YjgiLCJzY29wZXMiOlsiYXBpX3JlYWQiXSwidmVyc2lvbiI6MX0.t4GsujVl9LceOrnPmx-WDdncTSAx60QBLAoaiuTCvXI"

    data class SubCandidate(
        val langCode: String,
        val label: String,
        val url: String,
        val source: String,
        val score: Int
    )

    fun isVietnameseLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet")
    }

    fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s == "vie" || s.contains("viet") -> "vi"
            s == "en" || s == "eng" || s.contains("english") -> "en"
            else -> s
        }
    }

    fun submitAll(
        pool: ExecutorService,
        clients: List<OkHttpClient>,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<Future<List<SubCandidate>>> {
        ClipboardLogger.logAndCopy("SUBS", "Tìm song song 2 VI + 1 EN (OpenSubs & SubDL) | imdb=${imdbId ?: "-"} tmdb=${tmdbId ?: "-"} title=${title ?: "-"}")
        return listOf(
            pool.submit(Callable { fromOpenSubtitlesQuota(clients, imdbId, tmdbId, title, season, episode, isTv, "vie", TARGET_OS_VI) }),
            pool.submit(Callable { fromOpenSubtitlesQuota(clients, imdbId, tmdbId, title, season, episode, isTv, "eng", TARGET_OS_EN) }),
            pool.submit(Callable { fromSubDLQuota(clients, imdbId, tmdbId, title, year, season, episode, isTv) })
        )
    }

    fun collectAndSort(futures: List<Future<List<SubCandidate>>>): List<SubCandidate> {
        val merged = ArrayList<SubCandidate>(8)
        val deadline = System.currentTimeMillis() + 9_000L
        for (f in futures) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(350L)
            val list = runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()
            merged.addAll(list)
        }
        val sorted = merged
            .distinctBy { it.url }
            .sortedWith(compareBy<SubCandidate> { if (it.langCode == "vi") 0 else 1 }.thenByDescending { it.score })

        val osVi = sorted.count { it.source == "OpenSubs" && it.langCode == "vi" }
        val osEn = sorted.count { it.source == "OpenSubs" && it.langCode == "en" }
        val sdVi = sorted.count { it.source == "SubDL" && it.langCode == "vi" }
        val sdEn = sorted.count { it.source == "SubDL" && it.langCode == "en" }
        ClipboardLogger.logAndCopy("SUBS/RESULT", "Tổng ${sorted.size} phụ đề | OpenSubs: VI=$osVi EN=$osEn | SubDL: VI=$sdVi EN=$sdEn")
        return sorted
    }

    private fun httpGetBytes(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        for (client in clients) {
            val res = runCatching {
                val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body ?: return@use null
                    readBoundedBytes(body.byteStream(), MAX_ARCHIVE_BYTES)
                }
            }.getOrNull()
            if (res != null && res.isNotEmpty()) return res
        }
        return null
    }

    private fun httpGetText(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetBytes(clients, url, headers)?.toString(Charsets.UTF_8)

    private fun readBoundedBytes(stream: InputStream, limit: Int): ByteArray {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            runCatching { String(bytes, Charset.forName("windows-1258")) }.getOrElse { String(bytes, Charsets.UTF_8) }
        }
    }

    private fun looksLikeSubtitle(text: String): Boolean {
        val sample = text.trimStart().take(4096)
        if (sample.length < 16) return false
        val low = sample.lowercase()
        if (low.startsWith("<!doctype") || low.startsWith("<html") || low.startsWith("{")) return false
        return sample.contains("-->") || low.startsWith("webvtt") || low.contains("[events]") || low.contains("dialogue:")
    }

    private fun detectExt(text: String, fileName: String = ""): String {
        val lower = fileName.lowercase()
        val head = text.trimStart()
        return when {
            head.startsWith("WEBVTT", true) || lower.endsWith(".vtt") -> "vtt"
            head.contains("[Script Info]", true) || lower.endsWith(".ass") -> "ass"
            lower.endsWith(".ssa") -> "ssa"
            else -> "srt"
        }
    }

    private fun extractAndHostSubtitle(
        clients: List<OkHttpClient>,
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String? {
        val raw = httpGetBytes(clients, url, headers) ?: return null
        if (raw.size < 16) return null

        // 1. Giải nén ZIP (SubDL)
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
            var bestScore = -1
            var bestExt = "srt"
            var bestText: String? = null
            try {
                ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name.lowercase()
                        if (name.contains("__macosx") || name.contains("sample")) continue
                        if (!name.endsWith(".srt") && !name.endsWith(".vtt") && !name.endsWith(".ass") && !name.endsWith(".ssa")) continue
                        val entryBytes = readBoundedBytes(zis, MAX_ARCHIVE_BYTES)
                        val text = decodeTextBytes(entryBytes)
                        if (!looksLikeSubtitle(text)) continue
                        var score = when {
                            name.endsWith(".srt") -> 40
                            name.endsWith(".vtt") -> 35
                            else -> 25
                        }
                        if (episode != null) {
                            val ep2 = episode.toString().padStart(2, '0')
                            val s2 = (season ?: 1).toString().padStart(2, '0')
                            if (Regex("(s0?$s2.?e0?$ep2|\\b${season ?: 1}x0?$ep2\\b|\\be$ep2\\b)").containsMatchIn(name)) {
                                score += 200
                            }
                        }
                        score += minOf(entryBytes.size / 1024, 150)
                        if (score > bestScore) {
                            bestScore = score
                            bestExt = detectExt(text, name)
                            bestText = text
                        }
                    }
                }
            } catch (_: Throwable) {
                return null
            }
            val finalSub = bestText ?: return null
            return VidSrcFyiSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                VidSrcFyiSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản khác
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            ClipboardLogger.logAndCopy("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. Văn bản phụ đề thuần
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return VidSrcFyiSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    fun resolveMetaFromTmdb(
        clients: List<OkHttpClient>,
        tmdbId: String?,
        title: String?,
        isTv: Boolean
    ): Triple<String?, String?, Int?> {
        val kind = if (isTv) "tv" else "movie"
        if (!tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() }) {
            val urls = listOf(
                "$TMDB_BASE/$kind/$tmdbId?api_key=$TMDB_KEY&append_to_response=external_ids",
                "https://api.themoviedb.org/3/$kind/$tmdbId?append_to_response=external_ids&language=en-US",
                "https://api.tmdb.org/3/$kind/$tmdbId?append_to_response=external_ids&language=en-US"
            )
            for (u in urls) {
                val hdrs = if (u.contains("api_key=")) emptyMap() else mapOf("Authorization" to "Bearer $TMDB_TOKEN", "Accept" to "application/json")
                val txt = httpGetText(clients, u, hdrs) ?: continue
                val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                val imdb = obj.optString("imdb_id").ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                    .takeIf { it.startsWith("tt") }
                val resolvedTitle = obj.optString("title").ifBlank { obj.optString("name") }.takeIf { it.isNotBlank() }
                val resolvedYear = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
                if (imdb != null || resolvedTitle != null) {
                    return Triple(imdb, resolvedTitle, resolvedYear)
                }
            }
        }
        return Triple(null, title, null)
    }

    private fun fromOpenSubtitlesQuota(
        clients: List<OkHttpClient>,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        season: Int?,
        episode: Int?,
        isTv: Boolean,
        osLang: String,
        quota: Int
    ): List<SubCandidate> {
        val norm = if (osLang == "vie") "vi" else "en"
        val labelBase = if (norm == "vi") "Tiếng Việt" else "English"
        val effImdb = imdbId ?: resolveMetaFromTmdb(clients, tmdbId, title, isTv).first
        val out = ArrayList<SubCandidate>(quota)

        val imdbDigits = effImdb?.removePrefix("tt")?.trim()?.takeIf { it.all { ch -> ch.isDigit() } }
        if (!imdbDigits.isNullOrBlank()) {
            val restUrls = if (season != null && episode != null) {
                listOf(
                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$imdbDigits/season-$season/sublanguageid-$osLang",
                    "https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang"
                )
            } else {
                listOf("https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang")
            }
            for (restUrl in restUrls) {
                if (out.size >= quota) break
                val jsonText = httpGetText(clients, restUrl, mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent"))
                    ?: continue
                if (!jsonText.trimStart().startsWith("[")) continue
                val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: continue
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedWith(
                        compareBy<JSONObject> {
                            when (it.optString("SubFormat", "").lowercase()) {
                                "srt", "vtt" -> 0
                                else -> 1
                            }
                        }.thenByDescending { it.optString("SubDownloadsCnt").toIntOrNull() ?: 0 }
                    )
                for (item in items) {
                    if (out.size >= quota) break
                    val fmt = item.optString("SubFormat").lowercase()
                    if (fmt.isNotBlank() && fmt !in listOf("srt", "vtt", "ass", "ssa")) continue
                    val idFile = item.optString("IDSubtitleFile")
                    val gzLink = item.optString("SubDownloadLink")
                    val stremioUtf8 = if (idFile.isNotBlank()) {
                        "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                    } else ""
                    val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(clients, stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(clients, gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 150 - idx))
                }
            }
        }

        if (out.size < quota && !effImdb.isNullOrBlank()) {
            val mediaKey = if (season != null && episode != null) "series/$effImdb:$season:$episode" else "movie/$effImdb"
            val jsonText = httpGetText(clients, "https://opensubtitles-v3.strem.io/subtitles/$mediaKey.json")
            if (!jsonText.isNullOrBlank()) {
                val arr = runCatching { JSONObject(jsonText).optJSONArray("subtitles") }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        if (out.size >= quota) break
                        val o = arr.optJSONObject(i) ?: continue
                        val code = normalizeLang(o.optString("lang"))
                        if (code != norm) continue
                        val url = o.optString("url")
                        if (!url.startsWith("http")) continue
                        val hosted = extractAndHostSubtitle(clients, url, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                        val idx = out.size + 1
                        out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 130 - idx))
                    }
                }
            }
        }

        return out
    }

    private fun fromSubDLQuota(
        clients: List<OkHttpClient>,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> {
        val out = ArrayList<SubCandidate>(TARGET_SD_VI + TARGET_SD_EN)
        val resolved = if (imdbId.isNullOrBlank() || title.isNullOrBlank()) resolveMetaFromTmdb(clients, tmdbId, title, isTv) else Triple(imdbId, title, year)
        val effImdb = imdbId ?: resolved.first
        val effTitle = title ?: resolved.second
        val effYear = year ?: resolved.third

        if (SUBDL_API_KEY.isNotBlank()) {
            val params = ArrayList<String>()
            params.add("api_key=${URLEncoder.encode(SUBDL_API_KEY, "UTF-8")}")
            when {
                !effImdb.isNullOrBlank() -> params.add("imdb_id=$effImdb")
                !tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() } -> params.add("tmdb_id=$tmdbId")
                !effTitle.isNullOrBlank() -> params.add("film_name=${URLEncoder.encode(effTitle, "UTF-8")}")
            }
            if (isTv) {
                params.add("type=tv")
                if (season != null) params.add("season_number=$season")
                if (episode != null) params.add("episode_number=$episode")
            } else {
                params.add("type=movie")
            }
            params.add("languages=VI,EN")
            params.add("subs_per_page=20")
            val jsonText = httpGetText(clients, "https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}")
            if (!jsonText.isNullOrBlank()) {
                val arr = runCatching { JSONObject(jsonText).optJSONArray("subtitles") }.getOrNull()
                if (arr != null) {
                    var viCount = 0
                    var enCount = 0
                    for (i in 0 until arr.length()) {
                        if (viCount >= TARGET_SD_VI && enCount >= TARGET_SD_EN) break
                        val o = arr.optJSONObject(i) ?: continue
                        val code = normalizeLang(o.optString("lang").ifBlank { o.optString("language") })
                        if (code == "vi" && viCount >= TARGET_SD_VI) continue
                        if (code == "en" && enCount >= TARGET_SD_EN) continue
                        if (code != "vi" && code != "en") continue
                        val rawUrl = o.optString("url").ifBlank { o.optString("download_url") }
                        if (rawUrl.isBlank()) continue
                        val full = when {
                            rawUrl.startsWith("http") -> rawUrl
                            rawUrl.startsWith("/") -> "https://dl.subdl.com$rawUrl"
                            else -> "https://dl.subdl.com/$rawUrl"
                        }
                        val hosted = extractAndHostSubtitle(clients, full, mapOf("Referer" to "https://subdl.com/"), season, episode, "SubDL") ?: continue
                        if (code == "vi") {
                            viCount++
                            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 145 - viCount))
                        } else {
                            enCount++
                            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 95 - enCount))
                        }
                    }
                    if (out.isNotEmpty()) return out
                }
            }
        }

        val pageBase = resolveSubDLPageUrl(clients, effImdb, effTitle, effYear, isTv) ?: return out
        val cleanBase = pageBase.trimEnd('/')
        var viCount = 0
        for (dl in scrapeSubDLLangLinks(clients, "$cleanBase/vietnamese", episode)) {
            if (viCount >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(clients, dl, mapOf("Referer" to "$cleanBase/vietnamese"), season, episode, "SubDL") ?: continue
            viCount++
            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 140 - viCount))
        }
        var enCount = 0
        for (dl in scrapeSubDLLangLinks(clients, "$cleanBase/english", episode)) {
            if (enCount >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(clients, dl, mapOf("Referer" to "$cleanBase/english"), season, episode, "SubDL") ?: continue
            enCount++
            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 90 - enCount))
        }
        return out
    }

    private fun resolveSubDLPageUrl(
        clients: List<OkHttpClient>,
        imdbId: String?,
        title: String?,
        year: Int?,
        isTv: Boolean
    ): String? {
        val queries = ArrayList<String>(3)
        if (!imdbId.isNullOrBlank()) queries.add(imdbId)
        if (!title.isNullOrBlank()) {
            val clean = title.replace(Regex("\\s*\\((?:19|20)\\d{2}\\)\\s*$"), "").trim()
            if (year != null && year > 1900) queries.add("$clean $year")
            queries.add(clean)
        }
        val kindPath = if (isTv) "tv" else "movie"
        for (q in queries.distinct()) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val html = httpGetText(clients, "https://subdl.com/search/$encoded") ?: continue
            val candidates = Regex("href=\"(https://subdl\\.com/subtitle/sd[^\"'\\s]+|/subtitle/sd[^\"'\\s]+)\"")
                .findAll(html)
                .map { m ->
                    val u = m.groupValues[1]
                    if (u.startsWith("http")) u else "https://subdl.com$u"
                }
                .distinct()
                .toList()
            if (candidates.isEmpty()) continue
            return candidates.firstOrNull { isTv && it.contains("/tv/") }
                ?: candidates.firstOrNull { !isTv && !it.contains("/tv/") }
                ?: candidates.firstOrNull { it.contains("/$kindPath/") }
                ?: candidates.first()
        }
        return null
    }

    private fun scrapeSubDLLangLinks(clients: List<OkHttpClient>, pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(clients, pageUrl) ?: return emptyList()
        val matches = Regex("href=\"(https://dl\\.subdl\\.com/subtitle/[^\"'\\s]+)\"").findAll(html).toList()
        val scored = ArrayList<Pair<Int, String>>(matches.size)
        val epTag = episode?.let { "e" + it.toString().padStart(2, '0') }
        for (m in matches) {
            val dl = m.groupValues[1]
            val ctx = html.substring((m.range.first - 500).coerceAtLeast(0), m.range.first).lowercase()
            var score = 10
            if (epTag != null && (ctx.contains(epTag) || ctx.contains("complete"))) score += 50
            if (ctx.contains("hearing impaired") || ctx.contains("sdh")) score -= 5
            scored.add(score to dl)
        }
        return scored.sortedByDescending { it.first }.map { it.second }
    }
}

class VidSrcFyiProvider : MainAPI() {
    override var mainUrl = "https://vidsrc.fyi"
    override var name = "VidSrc.fyi"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val fallbackUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"

    @Volatile
    private var lastSolvedWebUa: String? = null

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

    private val tmdbBearerToken =
        "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJiYmYxODFkOTRiMzk2MTg1ZDBhYmQ5NzA5M2ZkNDhlMCIsIm5iZiI6MTY5MjUzNzk2MS45MTgwMDAyLCJzdWIiOiI2NGUyMTQ2OTM3MTA5NzAxMWM1NDk3YjgiLCJzY29wZXMiOlsiYXBpX3JlYWQiXSwidmVyc2lvbiI6MX0.t4GsujVl9LceOrnPmx-WDdncTSAx60QBLAoaiuTCvXI"

    private val imdbCache = ConcurrentHashMap<Int, String>()

    // Domain quảng cáo & anti-devtool cần chặn SAU KHI vượt Turnstile (không chặn Cloudflare / WASM / stream API)
    private val blockedWebViewDomains = listOf(
        "createlouisville.org", "tagivi.com", "histats.com", "acscdn.com",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
        "adsterra.com", "adcash.com", "rtmark.net"
    )

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(VidSrcFyiDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(VidSrcFyiDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .apply {
                runCatching {
                    val tm = object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                    val sc = SSLContext.getInstance("TLS")
                    sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
                    sslSocketFactory(sc.socketFactory, tm)
                    hostnameVerifier(HostnameVerifier { _, _ -> true })
                }
            }
            .build()
        val pureDoh = OkHttpClient.Builder()
            .dns(VidSrcFyiDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .apply {
                runCatching {
                    val tm = object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                    val sc = SSLContext.getInstance("TLS")
                    sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
                    sslSocketFactory(sc.socketFactory, tm)
                    hostnameVerifier(HostnameVerifier { _, _ -> true })
                }
            }
            .build()
        listOf(primary, fallback, pureDoh)
    }

    override val mainPage = mainPageOf(
        "/trending/movie/week" to "Trending Movies",
        "/trending/tv/week" to "Trending TV Shows",
        "/movie/now_playing" to "Now Playing",
        "/movie/popular" to "Popular Movies",
        "/movie/top_rated" to "Top Rated Movies",
        "/tv/popular" to "Popular TV Shows",
        "/tv/top_rated" to "Top Rated TV Shows"
    )

    private fun httpSync(url: String, headers: Map<String, String> = emptyMap()): Triple<Int, String, String>? {
        for (client in httpClients) {
            for (altUa in listOf<String?>(null, fallbackUa)) {
                val res = runCatching {
                    val rb = Request.Builder().url(url)
                    headers.forEach { (k, v) ->
                        if (altUa != null && k.equals("User-Agent", true)) rb.header(k, altUa) else rb.header(k, v)
                    }
                    if (headers.keys.none { it.equals("User-Agent", true) }) {
                        rb.header("User-Agent", altUa ?: ua)
                    }
                    client.newCall(rb.build()).execute().use { resp ->
                        val body = runCatching { resp.peekBody(512_000).string() }.getOrDefault("")
                        Triple(resp.code, resp.request.url.toString(), body)
                    }
                }.getOrNull()
                if (res != null && res.first in 200..399) return res
                if (res == null || (res.first != 403 && res.first != 406)) break
            }
        }
        return null
    }

    // =========================================================================
    // TMDB Catalog & Metadata
    // =========================================================================

    private fun proxyImage(path: String?, size: String = "w500"): String {
        if (path.isNullOrBlank() || path == "null") return ""
        val clean = if (path.startsWith("/")) path else "/$path"
        val tmdbImg = "https://image.tmdb.org/t/p/$size$clean"
        return "https://wsrv.nl/?url=${URLEncoder.encode(tmdbImg, "UTF-8")}&w=${size.removePrefix("w")}&output=webp"
    }

    private fun parseYear(date: String?): Int? {
        if (date.isNullOrBlank()) return null
        return Regex("^(\\d{4})").find(date)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun safeToken(s: String): String = s.replace("|", " ").trim()

    private fun tmdbGet(path: String): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        for (k in tmdbHosts.indices) {
            val hi = (tmdbPrefer + k) % tmdbHosts.size
            val host = tmdbHosts[hi]

            for (apiKey in tmdbKeys) {
                val url = "$host$path${sep}api_key=$apiKey"
                val res = httpSync(url, mapOf("User-Agent" to ua, "Accept" to "application/json"))?.third
                if (!res.isNullOrBlank()) {
                    val json = runCatching { JSONObject(res) }.getOrNull()
                    if (json != null && !json.has("status_code")) {
                        tmdbPrefer = hi
                        return json
                    }
                    if (json?.optInt("status_code") == 34) return null
                }
            }

            val bearerRes = httpSync(
                "$host$path",
                mapOf(
                    "User-Agent" to ua,
                    "Authorization" to "Bearer $tmdbBearerToken",
                    "Accept" to "application/json"
                )
            )?.third
            if (!bearerRes.isNullOrBlank()) {
                val json = runCatching { JSONObject(bearerRes) }.getOrNull()
                if (json != null && !json.has("status_code")) {
                    tmdbPrefer = hi
                    return json
                }
            }
        }
        return null
    }

    private fun toSearchResponse(obj: JSONObject, defaultTv: Boolean = false): SearchResponse? {
        val id = obj.optInt("id", 0)
        if (id <= 0) return null

        val mediaType = obj.optString("media_type")
        if (mediaType.isNotBlank() && mediaType != "movie" && mediaType != "tv") return null
        val isTv = when {
            mediaType.isNotBlank() -> mediaType == "tv"
            obj.has("first_air_date") || obj.has("name") -> true
            else -> defaultTv
        }

        val type = if (isTv) "tv" else "movie"
        val title = obj.optString(if (isTv) "name" else "title", "").trim()
        if (title.isBlank()) return null

        val poster = proxyImage(obj.optString("poster_path", ""), "w500").ifBlank { null }
        val year = parseYear(obj.optString(if (isTv) "first_air_date" else "release_date", ""))
        val dataUrl = "vidsrcfyi:$type:$id"

        return if (isTv) {
            newTvSeriesSearchResponse(title, dataUrl, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, dataUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val json = tmdbGet("${request.data}${sep}page=$page")
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)

        val defaultTv = request.data.contains("/tv")
        val results = json.optJSONArray("results") ?: JSONArray()
        val items = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            toSearchResponse(obj, defaultTv)?.let { items.add(it) }
        }

        val hasNext = page < json.optInt("total_pages", 1)
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        val json = tmdbGet("/search/multi?query=$encoded&include_adult=false&page=1")
            ?: return emptyList()

        val results = json.optJSONArray("results") ?: JSONArray()
        val items = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            toSearchResponse(obj)?.let { items.add(it) }
        }
        return items
    }

    // =========================================================================
    // Load Details (Movie / TV Series)
    // =========================================================================

    private data class MediaRef(
        val type: String,
        val tmdbId: Int,
        val season: Int?,
        val episode: Int?,
        val imdbId: String? = null,
        val year: Int? = null,
        val title: String? = null
    )

    private fun parseRef(input: String): MediaRef? {
        val parts = input.split("|")
        val base = parts[0]
        val extraImdb = parts.getOrNull(1)?.trim()?.takeIf { it.startsWith("tt") }
        val extraYear = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 1900 }
        val extraTitle = parts.getOrNull(3)?.trim()?.takeIf { it.isNotBlank() }

        Regex("""vidsrcfyi:(movie|tv):(\d+)(?::(\d+):(\d+))?""").find(base)?.let { m ->
            val id = m.groupValues[2].toIntOrNull() ?: return null
            return MediaRef(
                type = m.groupValues[1],
                tmdbId = id,
                season = m.groupValues[3].toIntOrNull(),
                episode = m.groupValues[4].toIntOrNull(),
                imdbId = extraImdb,
                year = extraYear,
                title = extraTitle
            )
        }

        Regex("""/(?:embed/)?(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""").find(base)?.let { m ->
            val id = m.groupValues[2].toIntOrNull() ?: return null
            return MediaRef(
                type = m.groupValues[1],
                tmdbId = id,
                season = m.groupValues[3].toIntOrNull(),
                episode = m.groupValues[4].toIntOrNull(),
                imdbId = extraImdb,
                year = extraYear,
                title = extraTitle
            )
        }

        if (input.trim().startsWith("{")) {
            return runCatching {
                val j = JSONObject(input)
                val id = j.optInt("id", j.optString("tmdbid", "").toIntOrNull() ?: 0)
                if (id <= 0) null
                else MediaRef(
                    type = if (j.optString("type") == "tv") "tv" else "movie",
                    tmdbId = id,
                    season = j.optInt("s", 0).takeIf { it > 0 },
                    episode = j.optInt("e", 0).takeIf { it > 0 },
                    imdbId = j.optString("imdb_id").takeIf { it.startsWith("tt") }
                )
            }.getOrNull()
        }
        return null
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseRef(url) ?: return null
        val tmdbId = ref.tmdbId
        val isTv = ref.type == "tv"

        val json = tmdbGet("/${ref.type}/$tmdbId?append_to_response=external_ids")
            ?: throw ErrorLoadingException("Không tải được thông tin phim TMDB ID: $tmdbId")

        val title = json.optString(if (isTv) "name" else "title", "Unknown").trim()
        val poster = proxyImage(json.optString("poster_path", ""), "w500").ifBlank { null }
        val backdrop = proxyImage(json.optString("backdrop_path", ""), "w780").ifBlank { null }
        val plot = json.optString("overview", "")
        val year = parseYear(json.optString(if (isTv) "first_air_date" else "release_date", ""))

        val genres = ArrayList<String>()
        val gArr = json.optJSONArray("genres")
        if (gArr != null) {
            for (i in 0 until gArr.length()) {
                gArr.optJSONObject(i)?.optString("name")?.takeIf { it.isNotBlank() }?.let { genres.add(it) }
            }
        }

        val imdbId = json.optString("imdb_id", "").ifBlank {
            json.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
        }
        if (imdbId.startsWith("tt")) {
            imdbCache[tmdbId] = imdbId
        }

        val canonical = "vidsrcfyi:${ref.type}:$tmdbId"
        val cleanTitle = safeToken(title)

        if (!isTv) {
            val runtime = json.optInt("runtime", 0).takeIf { it > 0 }
            val movieData = "$canonical|$imdbId|${year ?: 0}|$cleanTitle"
            return newMovieLoadResponse(title, canonical, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.duration = runtime
                this.tags = genres
            }
        } else {
            val showStatus = if (json.optString("status").equals("Ended", ignoreCase = true)) {
                ShowStatus.Completed
            } else {
                ShowStatus.Ongoing
            }

            val seasonsJson = json.optJSONArray("seasons") ?: JSONArray()
            val seasonNums = ArrayList<Int>()
            for (i in 0 until seasonsJson.length()) {
                val s = seasonsJson.optJSONObject(i) ?: continue
                val sn = s.optInt("season_number", -1)
                val ec = s.optInt("episode_count", 0)
                if (sn > 0 && ec > 0) seasonNums.add(sn)
            }
            seasonNums.sort()

            val pool = Executors.newFixedThreadPool(3)
            val episodes = ArrayList<Episode>()
            try {
                val futures = seasonNums.map { sNum ->
                    sNum to pool.submit(Callable<JSONArray?> {
                        tmdbGet("/tv/$tmdbId/season/$sNum")?.optJSONArray("episodes")
                    })
                }
                for ((sNum, future) in futures) {
                    val epArray = runCatching { future.get(15, TimeUnit.SECONDS) }.getOrNull() ?: continue
                    for (ei in 0 until epArray.length()) {
                        val ep = epArray.optJSONObject(ei) ?: continue
                        val epNum = ep.optInt("episode_number", ei + 1)
                        val epName = ep.optString("name", "Episode $epNum")
                        val still = proxyImage(ep.optString("still_path", ""), "w300").ifBlank { null }
                        val epPlot = ep.optString("overview", "")
                        val epData = "vidsrcfyi:tv:$tmdbId:$sNum:$epNum|$imdbId|${year ?: 0}|$cleanTitle"
                        episodes.add(
                            newEpisode(epData) {
                                this.name = epName
                                this.season = sNum
                                this.episode = epNum
                                this.posterUrl = still
                                this.description = epPlot
                            }
                        )
                    }
                }
            } finally {
                pool.shutdownNow()
            }

            return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = plot
                this.showStatus = showStatus
                this.tags = genres
            }
        }
    }

    // =========================================================================
    // Turnstile-Safe WebView Sniffer (Native UA + Responsive DP Box + Hook After DOM)
    // =========================================================================

    private data class SniffResult(
        val url: String,
        val reqHeaders: Map<String, String>,
        val userAgent: String,
        val subs: List<String>,
        val tokens: Map<String, Pair<String, String>> = emptyMap()
    )

    private fun resolveAppContext(): Context? {
        CommonActivity.activity?.let { return it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val method = at.getMethod("currentApplication")
            method.invoke(null) as? Context
        }.getOrNull()
    }

    private fun buildCookieFor(url: String, referer: String): String {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return ""
        val parts = LinkedHashSet<String>()
        for (u in listOf(url, referer)) {
            if (!u.startsWith("http")) continue
            val c = runCatching { cm.getCookie(u) }.getOrNull().orEmpty()
            if (c.isNotBlank()) c.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { parts.add(it) }
        }
        return parts.joinToString("; ")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        referer: String,
        seenRequests: MutableList<String>
    ): SniffResult? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity
                val ctx = resolveAppContext()
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(null)
                    return@post
                }

                try {
                    val dm = ctx.resources.displayMetrics
                    val w = maxOf(640, (420 * dm.density).toInt()).coerceAtMost((dm.widthPixels * 0.92f).toInt())
                    val h = maxOf(360, (280 * dm.density).toInt()).coerceAtMost((dm.heightPixels * 0.78f).toInt())

                    val origOrientation = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    if (act != null && dm.heightPixels > dm.widthPixels) {
                        runCatching { act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
                    }

                    val container = FrameLayout(ctx).apply {
                        setBackgroundColor(Color.argb(190, 0, 0, 0))
                        isClickable = true
                        isFocusable = true
                    }
                    val wvBox = FrameLayout(ctx).apply {
                        setBackgroundColor(Color.BLACK)
                    }
                    val topBar = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val statusBanner = TextView(ctx).apply {
                        text = "VidSrc.fyi · Đang tải trình phát..."
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.argb(220, 15, 23, 42))
                        setPadding(18, 10, 18, 10)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    }

                    val wv = WebView(ctx)
                    val nativeWebUa = wv.settings.userAgentString
                    val finished = AtomicBoolean(false)
                    val turnstilePassed = AtomicBoolean(false)
                    var hooksInjected = false
                    var cfLogged = false
                    var cfFailRetried = false
                    var retryCount = 0
                    var autoTapCount = 0
                    var lastAutoTapAt = 0L
                    var currentPageUrl = pageUrl
                    val capturedSubs = Collections.synchronizedSet(LinkedHashSet<String>())
                    val capturedTokens = Collections.synchronizedMap(LinkedHashMap<String, Pair<String, String>>())
                    val candidateReqs = Collections.synchronizedMap(LinkedHashMap<String, Map<String, String>>())
                    val popups = Collections.synchronizedList(ArrayList<WebView>())
                    val pageHost = Regex("""^https?://([^/]+)""").find(pageUrl)?.groupValues?.getOrNull(1) ?: ""

                    var cursorX = w / 2f
                    var cursorY = h * 0.56f
                    val tvCursor = TextView(ctx).apply {
                        text = "➕"
                        setTextColor(Color.RED)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        visibility = View.GONE
                        isClickable = false
                        isFocusable = false
                    }

                    fun updateCursorPos() {
                        cursorX = cursorX.coerceIn(12f, (w - 36).toFloat())
                        cursorY = cursorY.coerceIn(12f, (h - 36).toFloat())
                        tvCursor.x = cursorX - 18f
                        tvCursor.y = cursorY - 18f
                    }

                    fun finish(res: SniffResult?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        runCatching { CookieManager.getInstance().flush() }
                        synchronized(popups) {
                            for (p in popups) {
                                runCatching { p.stopLoading(); p.loadUrl("about:blank"); p.removeAllViews(); p.destroy() }
                            }
                            popups.clear()
                        }
                        runCatching {
                            wv.stopLoading()
                            wv.onPause()
                            wv.loadUrl("about:blank")
                            (container.parent as? ViewGroup)?.removeView(container)
                            wv.removeAllViews()
                            wv.destroy()
                        }
                        if (act != null) {
                            runCatching { act.requestedOrientation = origOrientation }
                        }
                        cont.resume(res)
                    }

                    val reloadBtn = TextView(ctx).apply {
                        text = "↻ Tải lại"
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.argb(230, 37, 99, 235))
                        setPadding(16, 10, 16, 10)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            turnstilePassed.set(false)
                            hooksInjected = false
                            autoTapCount = 0
                            wv.settings.blockNetworkImage = false
                            wv.settings.loadsImagesAutomatically = true
                            wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                        }
                    }
                    val closeBtn = TextView(ctx).apply {
                        text = "✕ Đóng"
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.argb(230, 185, 28, 28))
                        setPadding(16, 10, 16, 10)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { finish(null) }
                    }
                    topBar.addView(statusBanner)
                    topBar.addView(reloadBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = 8 })
                    topBar.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = 8 })

                    val streamRegex = Regex(
                        """\.(?:m3u8|mpd)(?:[?#]|$)|\.mp4(?:[?#]|$)|(?:master|playlist|index|manifest|chunklist)\.(?:txt|m3u8?|mpd)(?:[?#]|$)|/hls/.*\.(?:m3u8?|txt|png|jpg|webp|bin)(?:[?#]|$)|/pl/[A-Za-z0-9_-]{40,160}.*(?:token|cast_token)=|mime=(?:application/vnd\.apple\.mpegurl|video/)""",
                        RegexOption.IGNORE_CASE
                    )
                    val subRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)
                    val staticNoiseRegex = Regex("""\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf|js)(\?|$)""", RegexOption.IGNORE_CASE)

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    fun injectPlayerHooks(view: WebView?) {
                        if (finished.get()) return
                        hooksInjected = true
                        val hookJs = "(function(){" +
                            "var re=/(\\.m3u8|\\.mpd|\\.mp4(\\?|$)|(?:master|playlist|index|manifest|chunklist)\\.(?:txt|m3u8?|mpd))/i;" +
                            "var urlInBody=/https?:\\/\\/[^\\x22'\\s<>\\\\]+?(?:\\.m3u8|\\.mpd|master\\.txt|playlist\\.txt|index\\.txt)(?:[^\\x22'\\s<>\\\\]*)?/i;" +
                            "function parseTok(t){if(!t)return '';var s=String(t).trim();if(s.charAt(0)==='{'||s.charAt(0)==='['){try{var j=JSON.parse(s);if(typeof j==='string')return j;if(j&&typeof j==='object')return j.token||j.data||j.string||j.result||'';}catch(e){}}return s;}" +
                            "function scanText(u,t){if(!t)return;if(u&&/\\/generate(?:_cast)?\\.php/i.test(u)){var tk=parseTok(t);if(tk&&tk.length>=8&&tk.indexOf('<')<0){var mo=/^(https?:\\/\\/[^\\/]+)/i.exec(u);if(mo)console.log('HOOK_STREAM_TOKEN:'+mo[1]+'|'+(u.indexOf('generate_cast')>-1?'cast_token':'token')+'|'+tk);}}var tr=String(t).trimStart();if(tr.indexOf('#EXTM3U')===0||tr.indexOf('<MPD')===0){if(u&&u.indexOf('http')===0)console.log('HOOK_VIDEO_URL:'+u);return;}var m=urlInBody.exec(t);if(m&&m[0]){console.log('HOOK_VIDEO_URL:'+m[0].split('\\/').join('/'));}}" +
                            "function hookWin(w){if(!w||w.__csVidFyiHooked)return;w.__csVidFyiHooked=true;" +
                            "try{w.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}" +
                            "try{var of=w.fetch;if(of){w.fetch=function(u,o){var s=(typeof u==='string')?u:(u&&u.url||'');try{if(re.test(s))console.log('HOOK_VIDEO_URL:'+s);}catch(e){}return of.apply(this,arguments).then(function(r){try{if(r&&r.clone){var ru=r.url||s;r.clone().text().then(function(txt){scanText(ru,txt.slice(0,16384));}).catch(function(){});}}catch(e){}return r;});};}}catch(e){}" +
                            "try{var xo=w.XMLHttpRequest.prototype.open;w.XMLHttpRequest.prototype.open=function(m,u){this.__csUrl=u;try{if(typeof u==='string'&&re.test(u))console.log('HOOK_VIDEO_URL:'+u);}catch(e){}return xo.apply(this,arguments);};" +
                            "var xs=w.XMLHttpRequest.prototype.send;w.XMLHttpRequest.prototype.send=function(){try{this.addEventListener('load',function(){try{scanText(this.responseURL||this.__csUrl||'',(this.responseText||'').slice(0,16384));}catch(e){}});}catch(e){}return xs.apply(this,arguments);};}catch(e){}" +
                            "try{var d=w.document;if(d){var ifs=d.querySelectorAll('iframe');for(var i=0;i<ifs.length;i++){try{if(ifs[i].contentWindow)hookWin(ifs[i].contentWindow);}catch(e){}}}}catch(e){}" +
                            "}" +
                            "hookWin(window);" +
                            "})();"
                        runCatching { view?.evaluateJavascript(hookJs, null) }
                    }

                    fun reportCapture(streamUrl: String, reqHdrs: Map<String, String>) {
                        if (finished.get()) return
                        val clean = streamUrl.trim()
                        if (!clean.startsWith("http")) return
                        if (clean.contains("/embed/iframe_player/")) return
                        lastSolvedWebUa = nativeWebUa
                        val hit = SniffResult(
                            clean,
                            reqHdrs,
                            nativeWebUa,
                            synchronized(capturedSubs) { capturedSubs.toList() },
                            synchronized(capturedTokens) { capturedTokens.toMap() }
                        )
                        finish(hit)
                    }

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = true
                        setSupportMultipleWindows(true)
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        cacheMode = WebSettings.LOAD_DEFAULT
                        // Giữ bật ảnh & tài nguyên trình phát để Turnstile và nút Play hoạt động trọn vẹn
                        blockNetworkImage = false
                        loadsImagesAutomatically = true
                    }
                    wv.setInitialScale(0)

                    wv.setOnKeyListener { _, keyCode, event ->
                        if (event?.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                        if (keyCode == KeyEvent.KEYCODE_BACK) {
                            finish(null)
                            return@setOnKeyListener true
                        }
                        if (tvCursor.visibility != View.VISIBLE) return@setOnKeyListener false
                        val step = 28f
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> { cursorX -= step; updateCursorPos(); true }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> { cursorX += step; updateCursorPos(); true }
                            KeyEvent.KEYCODE_DPAD_UP -> { cursorY -= step; updateCursorPos(); true }
                            KeyEvent.KEYCODE_DPAD_DOWN -> { cursorY += step; updateCursorPos(); true }
                            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                                val now = SystemClock.uptimeMillis()
                                wv.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cursorX, cursorY, 0))
                                wv.dispatchTouchEvent(MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, cursorX, cursorY, 0))
                                true
                            }
                            else -> false
                        }
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.confirm()
                            return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                            if (!turnstilePassed.get() || finished.get() || popups.size >= 2) return false
                            val popup = WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.blockNetworkImage = true
                                settings.loadsImagesAutomatically = false
                                layoutParams = FrameLayout.LayoutParams(320, 240)
                            }
                            popups.add(popup)
                            popup.webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? =
                                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            val transport = resultMsg?.obj as? WebView.WebViewTransport
                            transport?.webView = popup
                            resultMsg?.sendToTarget()
                            handler.postDelayed({
                                popups.remove(popup)
                                runCatching { popup.stopLoading(); popup.loadUrl("about:blank"); popup.destroy() }
                            }, 1500L)
                            return true
                        }

                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            val msg = consoleMessage?.message() ?: return true
                            when {
                                msg.startsWith("HOOK_STREAM_TOKEN:") -> {
                                    val parts = msg.removePrefix("HOOK_STREAM_TOKEN:").split("|", limit = 3)
                                    val tokOrig = parts.getOrNull(0)?.trim().orEmpty()
                                    val tokName = parts.getOrNull(1)?.trim().orEmpty().ifBlank { "token" }
                                    val tokVal = parts.getOrNull(2)?.trim().orEmpty()
                                    if (tokOrig.startsWith("http") && tokVal.isNotBlank()) {
                                        capturedTokens[tokOrig.lowercase()] = tokName to tokVal
                                    }
                                }
                                msg.startsWith("HOOK_VIDEO_URL:") -> {
                                    val u = msg.removePrefix("HOOK_VIDEO_URL:").trim()
                                    val pageOrig = Regex("""^(https?://[^/]+)""").find(currentPageUrl)?.groupValues?.getOrNull(1)
                                    val bestHdrs = synchronized(candidateReqs) { candidateReqs[u] }
                                        ?: mapOf("Referer" to (pageOrig?.let { "$it/" } ?: currentPageUrl))
                                    handler.post { reportCapture(u, bestHdrs) }
                                }
                                msg.startsWith("HOOK_SUB_URL:") -> {
                                    val u = msg.removePrefix("HOOK_SUB_URL:").trim()
                                    if (u.startsWith("http") && !u.contains("thumbnails.vtt", true)) capturedSubs.add(u)
                                }
                                msg.startsWith("AUTO_TAP:") -> {
                                    val coords = msg.removePrefix("AUTO_TAP:").split(",")
                                    val tx = coords.getOrNull(0)?.toFloatOrNull()
                                    val ty = coords.getOrNull(1)?.toFloatOrNull()
                                    handler.post {
                                        val now = SystemClock.uptimeMillis()
                                        if (turnstilePassed.get() && !finished.get() && autoTapCount < 5 && now - lastAutoTapAt > 3000L && tx != null && ty != null) {
                                            lastAutoTapAt = now
                                            autoTapCount++
                                            val cx = tx.coerceIn(16f, (w - 16).toFloat())
                                            val cy = ty.coerceIn(16f, (h - 16).toFloat())
                                            wv.dispatchTouchEvent(MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0))
                                            wv.dispatchTouchEvent(MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, cx, cy, 0))
                                        }
                                    }
                                }
                                msg == "TURNSTILE_DETECTED" -> {
                                    handler.post {
                                        if (turnstilePassed.compareAndSet(true, false)) {
                                            wv.settings.blockNetworkImage = false
                                            wv.settings.loadsImagesAutomatically = true
                                        }
                                        if (!cfLogged) {
                                            cfLogged = true
                                            ClipboardLogger.logAndCopy("WEBVIEW/CF", "Đang hiện Cloudflare Turnstile — chạm ô kiểm hoặc dùng D-pad")
                                        }
                                        statusBanner.text = "Cloudflare · Chạm vào ô kiểm hoặc dùng D-pad"
                                        if (tvCursor.visibility != View.VISIBLE) {
                                            tvCursor.visibility = View.VISIBLE
                                            updateCursorPos()
                                            wv.requestFocus()
                                        }
                                    }
                                }
                                msg == "TURNSTILE_FAILED" -> {
                                    handler.post {
                                        turnstilePassed.set(false)
                                        hooksInjected = false
                                        wv.settings.blockNetworkImage = false
                                        wv.settings.loadsImagesAutomatically = true
                                        ClipboardLogger.logAndCopy("WEBVIEW/CF_FAIL", "Turnstile báo Failure -> tải lại trang sạch")
                                        if (!cfFailRetried && !finished.get()) {
                                            cfFailRetried = true
                                            statusBanner.text = "Turnstile báo lỗi — đang thử tải lại 1 lần..."
                                            handler.postDelayed({
                                                if (!finished.get()) {
                                                    runCatching { wv.clearCache(false) }
                                                    wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                                                }
                                            }, 2000L)
                                        }
                                    }
                                }
                                msg == "TURNSTILE_CLEARED" -> {
                                    handler.post {
                                        if (turnstilePassed.compareAndSet(false, true)) {
                                            lastSolvedWebUa = nativeWebUa
                                            runCatching { CookieManager.getInstance().flush() }
                                            injectPlayerHooks(wv)
                                            ClipboardLogger.logAndCopy("WEBVIEW/CF_OK", "Đã vào player VidSrc.fyi! Đang bắt luồng phát...")
                                        } else {
                                            injectPlayerHooks(wv)
                                        }
                                        statusBanner.text = "Đã qua Cloudflare — đang bấm phát & dò luồng..."
                                        if (tvCursor.visibility != View.GONE) tvCursor.visibility = View.GONE
                                    }
                                }
                            }
                            return true
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            if (url != null) currentPageUrl = url
                            if (url != null && !url.contains("challenges.cloudflare.com", true)) {
                                injectPlayerHooks(view)
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (url != null) currentPageUrl = url
                            if (url != null && url.contains("challenges.cloudflare.com", true)) return
                            injectPlayerHooks(view)
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null

                            if (u.contains("challenges.cloudflare.com", true) ||
                                u.contains("/cdn-cgi/", true) ||
                                u.contains("cloudflareinsights.com", true)
                            ) {
                                if (u.contains("challenges.cloudflare.com", true)) {
                                    handler.post {
                                        if (tvCursor.visibility != View.VISIBLE && !turnstilePassed.get()) {
                                            tvCursor.visibility = View.VISIBLE
                                            updateCursorPos()
                                            wv.requestFocus()
                                        }
                                    }
                                }
                                return null
                            }

                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return if (turnstilePassed.get()) {
                                    WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                } else null
                            }

                            if (!staticNoiseRegex.containsMatchIn(u) && seenRequests.size < 100) {
                                seenRequests.add(u.take(220))
                            }

                            if (subRegex.containsMatchIn(u) && !u.contains("thumbnails.vtt", ignoreCase = true)) {
                                capturedSubs.add(u)
                            }

                            if (streamRegex.containsMatchIn(u) && !u.contains("/embed/iframe_player/")) {
                                val hdrs = request.requestHeaders ?: emptyMap()
                                handler.post { reportCapture(u, hdrs) }
                                return null
                            }

                            if (u.startsWith("http") &&
                                !staticNoiseRegex.containsMatchIn(u) &&
                                !u.contains("/embed/iframe_player/") &&
                                candidateReqs.size < 40
                            ) {
                                val reqHdrs = request.requestHeaders ?: emptyMap()
                                candidateReqs[u] = reqHdrs
                            }

                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (!u.startsWith("http", ignoreCase = true)) return true
                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) return true
                            if (request?.isForMainFrame != true) return false
                            val allow = (pageHost.isNotBlank() && u.contains(pageHost)) ||
                                u.contains("vidsrc.sh") ||
                                u.contains("vidsrc.fyi") ||
                                u.contains("challenges.cloudflare.com")
                            if (!allow && seenRequests.size < 100) {
                                seenRequests.add("BLOCKED NAV: ${u.take(150)}")
                            }
                            return !allow
                        }

                        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                            if (request?.isForMainFrame == true && retryCount < 2) {
                                retryCount++
                                handler.postDelayed({
                                    if (!finished.get()) wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                                }, 1200L)
                            }
                        }
                    }

                    wvBox.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    wvBox.addView(tvCursor, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    container.addView(wvBox, FrameLayout.LayoutParams(w, h, Gravity.CENTER))
                    container.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                        topMargin = 20
                    })

                    act?.addContentView(container, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    wv.requestFocus()

                    val autoStep = object : Runnable {
                        override fun run() {
                            if (finished.get()) return
                            runCatching {
                                wv.evaluateJavascript(
                                    "(function(){" +
                                    "var u=location.href||'';" +
                                    "var ready=document.readyState||'';" +
                                    "var title=(document.title||'');" +
                                    "var bodyTxt=(document.body&&document.body.innerText)?document.body.innerText.slice(0,1500):'';" +
                                    "var htmlHead=document.documentElement?document.documentElement.innerHTML.slice(0,4000):'';" +
                                    "var txt=title+' '+bodyTxt;" +
                                    "var hasCfFrame=!!document.querySelector('iframe[src*=\"challenges.cloudflare.com\"],#challenge-form,#challenge-stage,.cf-turnstile,[name=\"cf-turnstile-response\"],script[src*=\"challenges.cloudflare.com\"]');" +
                                    "var hasCfText=/Just a moment|Checking your browser|Verify you are human|that you are not a robot|not a robot|Enable JavaScript and cookies|cf-browser-verification|__cf_chl/i.test(txt+' '+htmlHead);" +
                                    "if(hasCfFrame||hasCfText){" +
                                    "  if(/Verification failed|Failure!|thất bại/i.test(txt)){console.log('TURNSTILE_FAILED');}else{console.log('TURNSTILE_DETECTED');}" +
                                    "  return;" +
                                    "}" +
                                    "var hasPlayerDom=!!document.querySelector('#bigPlay,video,.jw-video,.jw-icon-display,.plyr,.vjs-tech,button[class*=\"play\"],iframe:not([src*=\"challenges.cloudflare.com\"])');" +
                                    "if(u.indexOf('http')!==0||ready!=='complete'||!hasPlayerDom){return;}" +
                                    "console.log('TURNSTILE_CLEARED');" +
                                    "var dpr=window.devicePixelRatio||1;" +
                                    "var tapSent=false;" +
                                    "function scanDoc(d,ox,oy){" +
                                    "  if(!d)return;" +
                                    "  var btn=d.getElementById('bigPlay')||d.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,[aria-label=Play],.plyr__control--overlaid,.vjs-big-play-button,button[class*=\"play\"]');" +
                                    "  if(btn){try{btn.click();}catch(e){} if(!tapSent){var r=btn.getBoundingClientRect();if(r&&r.width>0&&r.height>0){tapSent=true;console.log('AUTO_TAP:'+Math.round((ox+r.left+r.width/2)*dpr)+','+Math.round((oy+r.top+r.height/2)*dpr));}}}" +
                                    "  var trs=d.querySelectorAll('track');for(var i=0;i<trs.length;i++){var ts=trs[i].src||'';if(ts.indexOf('http')===0)console.log('HOOK_SUB_URL:'+ts);}" +
                                    "  var vs=d.querySelectorAll('video,source');for(var k=0;k<vs.length;k++){var v=vs[k];try{if(v.tagName==='VIDEO'){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}}catch(e){}var src=v.currentSrc||v.src||'';if(src&&src.indexOf('http')===0&&src.indexOf('blob:')!==0)console.log('HOOK_VIDEO_URL:'+src);}" +
                                    "  var ifs=d.querySelectorAll('iframe');for(var j=0;j<ifs.length;j++){var fr=ifs[j];var r2=fr.getBoundingClientRect();try{if(fr.contentDocument)scanDoc(fr.contentDocument,ox+r2.left,oy+r2.top);}catch(e){}if(!tapSent&&r2&&r2.width>40&&r2.height>40){tapSent=true;console.log('AUTO_TAP:'+Math.round((ox+r2.left+r2.width/2)*dpr)+','+Math.round((oy+r2.top+r2.height/2)*dpr));}}" +
                                    "}" +
                                    "scanDoc(document,0,0);" +
                                    "})()",
                                    null
                                )
                            }
                            handler.postDelayed(this, 1800L)
                        }
                    }

                    handler.postDelayed(autoStep, 1800L)
                    handler.postDelayed({
                        val best = synchronized(candidateReqs) { candidateReqs.entries.toList() }
                            .firstOrNull { (cu, _) ->
                                cu.contains("hls", true) || cu.contains("m3u8", true) ||
                                    cu.contains("manifest", true) || cu.contains("master", true) ||
                                    cu.contains("playlist", true) || cu.contains("mpd", true)
                            }
                        if (best != null) {
                            reportCapture(best.key, best.value)
                        } else {
                            finish(null)
                        }
                    }, 45_000L)
                    wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(null)
                }
            }
        }
    }

    // =========================================================================
    // Link Extraction + Bounded Pre-Flight Probe + Multi-Quality M3u8Helper
    // =========================================================================

    private fun cleanJsUrl(s: String): String =
        s.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    private fun absUrl(base: String, u: String): String {
        val clean = u.trim()
        if (clean.startsWith("http", ignoreCase = true)) return clean
        if (clean.startsWith("//")) return "https:$clean"
        val resolved = runCatching { URI(base).resolve(clean.replace(" ", "%20")).toString() }.getOrNull()
        if (!resolved.isNullOrBlank() && resolved.startsWith("http", ignoreCase = true)) return resolved
        val host = Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.getOrNull(1) ?: return clean
        return if (clean.startsWith("/")) host + clean else base.substringBeforeLast('/') + "/" + clean
    }

    private fun qualityFromHeight(h: Int?): Int = when {
        h == null -> Qualities.P1080.value
        h >= 2160 -> Qualities.P2160.value
        h >= 1440 -> Qualities.P1440.value
        h >= 1080 -> Qualities.P1080.value
        h >= 720 -> Qualities.P720.value
        h >= 480 -> Qualities.P480.value
        h >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private data class ProbeInfo(
        val type: ExtractorLinkType?,
        val code: Int,
        val finalUrl: String,
        val snippet: String,
        val rawBytes: ByteArray
    )

    private fun readBoundedPrefix(stream: InputStream, limit: Int): ByteArray {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun probeStreamTypeBounded(
        rawUrl: String,
        headers: Map<String, String>
    ): ProbeInfo {
        for (client in httpClients) {
            val res = runCatching {
                val rb = Request.Builder().url(rawUrl)
                headers.forEach { (k, v) ->
                    val low = k.lowercase()
                    if (v.isNotBlank() && low != "accept-encoding" && low != "host" && low != "connection") {
                        rb.header(k, v)
                    }
                }
                client.newCall(rb.build()).execute().use { resp ->
                    val code = resp.code
                    val ct = (resp.header("Content-Type") ?: "").lowercase()
                    val fUrl = resp.request.url.toString()
                    if (code !in 200..299) return@use ProbeInfo(null, code, fUrl, "", ByteArray(0))
                    val rawBytes = if (ct.contains("video/") || rawUrl.contains(".mp4", ignoreCase = true)) {
                        runCatching { resp.peekBody(32_768).bytes() }.getOrDefault(ByteArray(0))
                    } else {
                        resp.body?.byteStream()?.use { readBoundedPrefix(it, 524_288) } ?: ByteArray(0)
                    }
                    val snippet = String(rawBytes, 0, minOf(rawBytes.size, 65_536), Charsets.UTF_8)
                    val trim = snippet.removePrefix("\uFEFF").trimStart()
                    val detected = when {
                        trim.contains("#EXTM3U") -> ExtractorLinkType.M3U8
                        trim.contains("<MPD", ignoreCase = true) -> ExtractorLinkType.DASH
                        ct.contains("video/") || rawUrl.contains(".mp4", ignoreCase = true) -> ExtractorLinkType.VIDEO
                        trim.startsWith("<!doctype", ignoreCase = true) ||
                            trim.startsWith("<html", ignoreCase = true) ||
                            trim.startsWith("{") -> null
                        rawUrl.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
                        rawUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                        else -> null
                    }
                    ProbeInfo(detected, code, fUrl, snippet, rawBytes)
                }
            }.getOrNull()
            if (res != null && (res.type != null || res.code in 400..499)) return res
        }
        return ProbeInfo(null, 0, rawUrl, "", ByteArray(0))
    }

    private fun emitOrderedSubtitles(
        sniffedSubs: List<String>,
        extSubs: List<VidSrcFyiSubtitles.SubCandidate>,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        val seen = HashSet<String>()
        var count = 0
        val sniffVi = sniffedSubs.filter { VidSrcFyiSubtitles.isVietnameseLabel(it) }
        val sniffOther = sniffedSubs.filter { !VidSrcFyiSubtitles.isVietnameseLabel(it) }

        for (u in sniffVi) {
            if (seen.add(u)) { subtitleCallback.invoke(SubtitleFile("Tiếng Việt (WebVTT)", u)); count++ }
        }
        for (sub in extSubs.filter { it.langCode == "vi" }) {
            if (seen.add(sub.url)) { subtitleCallback.invoke(SubtitleFile(sub.label, sub.url)); count++ }
        }
        for (u in sniffOther) {
            if (seen.add(u)) { subtitleCallback.invoke(SubtitleFile("WebVTT", u)); count++ }
        }
        for (sub in extSubs.filter { it.langCode != "vi" }) {
            if (seen.add(sub.url)) { subtitleCallback.invoke(SubtitleFile(sub.label, sub.url)); count++ }
        }
        return count
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("START", "=== VidSrc.fyi loadLinks: $data ===")
        val subPool = Executors.newFixedThreadPool(3)

        return try {
            val ref = parseRef(data) ?: run {
                ClipboardLogger.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
                return false
            }

            // 1. Lấy IMDb ID + Title + Year nếu chưa có đủ
            var imdbId = ref.imdbId ?: imdbCache[ref.tmdbId]
            var metaTitle = ref.title
            var metaYear = ref.year
            if (imdbId.isNullOrBlank() || metaTitle.isNullOrBlank()) {
                val resolved = VidSrcFyiSubtitles.resolveMetaFromTmdb(httpClients, ref.tmdbId.toString(), metaTitle, ref.type == "tv")
                if (imdbId.isNullOrBlank()) imdbId = resolved.first
                if (metaTitle.isNullOrBlank()) metaTitle = resolved.second
                if (metaYear == null) metaYear = resolved.third
                if (!imdbId.isNullOrBlank()) imdbCache[ref.tmdbId] = imdbId
            }

            // Chạy tìm phụ đề song song (2 VI + 1 EN OpenSubs & SubDL) ngay đầu loadLinks
            val subFutures = VidSrcFyiSubtitles.submitAll(
                subPool, httpClients, imdbId, ref.tmdbId.toString(), metaTitle, metaYear,
                ref.season, ref.episode, ref.type == "tv"
            )

            // 2. Phân giải đa chuỗi embed: vidsrc.fyi -> vidsrc.sh -> /vs_src.php -> player
            val fyiEmbedUrl = if (ref.type == "tv") {
                val s = ref.season ?: 1
                val e = ref.episode ?: 1
                "$mainUrl/embed/tv/${ref.tmdbId}/$s/$e"
            } else {
                "$mainUrl/embed/movie/${ref.tmdbId}"
            }

            val fallbackShEmbed = if (ref.type == "tv") {
                val s = ref.season ?: 1
                val e = ref.episode ?: 1
                "https://vidsrc.sh/embed/tv/${ref.tmdbId}/$s-$e"
            } else {
                "https://vidsrc.sh/embed/movie/${ref.tmdbId}/"
            }

            val shEmbeds = LinkedHashSet<String>()
            runCatching {
                val fyiHtml = httpSync(fyiEmbedUrl, mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))?.third.orEmpty()
                Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                    .findAll(fyiHtml)
                    .map { absUrl(fyiEmbedUrl, cleanJsUrl(it.groupValues[1])) }
                    .forEach { shEmbeds.add(it) }
            }
            shEmbeds.add(fallbackShEmbed)

            var emittedLinks = 0
            val sniffedSubs = LinkedHashSet<String>()
            val seenStreamUrls = HashSet<String>()

            for ((idx, shEmbedUrl) in shEmbeds.take(3).withIndex()) {
                val attempt = idx + 1
                try {
                    val shOrigin = Regex("""^(https?://[^/]+)""").find(shEmbedUrl)?.groupValues?.getOrNull(1)
                        ?: "https://vidsrc.sh"

                    val srcApi = runCatching {
                        val shHtml = httpSync(shEmbedUrl, mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))?.third.orEmpty()
                        Regex("""data-api=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                            .find(shHtml)?.groupValues?.getOrNull(1)?.let { absUrl(shOrigin, cleanJsUrl(it)) }
                    }.getOrNull() ?: if (ref.type == "tv") {
                        val s = ref.season ?: 1
                        val e = ref.episode ?: 1
                        "$shOrigin/vs_src.php?type=tv&id=${ref.tmdbId}&season=$s&episode=$e"
                    } else {
                        "$shOrigin/vs_src.php?type=movie&id=${ref.tmdbId}"
                    }

                    val r2 = httpSync(
                        srcApi,
                        mapOf(
                            "User-Agent" to ua,
                            "Accept" to "application/json",
                            "Referer" to shEmbedUrl,
                            "Origin" to shOrigin
                        )
                    )
                    val innerEmbed = r2?.third?.let { body ->
                        Regex(""""src"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1)?.let { cleanJsUrl(it) }
                    }

                    if (innerEmbed.isNullOrBlank()) {
                        ClipboardLogger.logAndCopy("Attempt $attempt", "vs_src HTTP ${r2?.first ?: 0}")
                        continue
                    }

                    val savedCookie = buildCookieFor(innerEmbed, "$shOrigin/")
                    val probeUa = lastSolvedWebUa ?: ua
                    val innerHdrs = mutableMapOf("User-Agent" to probeUa, "Referer" to "$shOrigin/").apply {
                        if (savedCookie.isNotEmpty()) put("Cookie", savedCookie)
                    }
                    val r3Body = httpSync(innerEmbed, innerHdrs)?.third.orEmpty()
                    val playerPath = Regex(""""playerUrl"\s*:\s*"([^"]+)"""").find(r3Body)?.groupValues?.getOrNull(1)
                    val targetUrl = playerPath?.let { absUrl(innerEmbed, cleanJsUrl(it)) } ?: innerEmbed

                    // Kiểm tra nhanh bằng HTTP trước khi mở WebView (tiết kiệm RAM trên TV 1GB nếu cookie còn hiệu lực)
                    var capturedUrl: String? = null
                    var capturedHdrs: Map<String, String> = emptyMap()
                    var capturedUa = probeUa
                    var capturedTokens: Map<String, Pair<String, String>> = emptyMap()

                    val directBody = if (targetUrl != innerEmbed) {
                        httpSync(targetUrl, mapOf("User-Agent" to probeUa, "Referer" to innerEmbed, "Cookie" to buildCookieFor(targetUrl, innerEmbed)))?.third.orEmpty()
                    } else r3Body

                    val directMatch = Regex("""(https?://[^"'\s<>]+?(?:\.m3u8|\.mpd)(?:[^"'\s<>]*)?)""", RegexOption.IGNORE_CASE)
                        .find(directBody)?.groupValues?.getOrNull(1)
                        ?.let { cleanJsUrl(it) }
                    if (!directMatch.isNullOrBlank() && !directMatch.contains("/embed/iframe_player/")) {
                        ClipboardLogger.logAndCopy("HTTP/Direct", "Bắt thẳng luồng không cần WebView -> ${directMatch.take(100)}")
                        capturedUrl = directMatch
                    } else {
                        ClipboardLogger.logAndCopy("Attempt $attempt", "WebView sniff: ${targetUrl.take(120)}")
                        val seenReqs = mutableListOf<String>()
                        val sniffed = sniffStream(targetUrl, innerEmbed, seenReqs)
                        if (sniffed == null) {
                            val reqSample = seenReqs
                                .filter { !it.contains("challenges.cloudflare") && !it.contains("cloudflareinsights") }
                                .distinct()
                                .take(8)
                                .joinToString(" | ") { it.substringAfter("://").take(70) }
                            ClipboardLogger.logAndCopy("Attempt $attempt Miss", "Không bắt được luồng (${seenReqs.size} reqs): $reqSample")
                            continue
                        }
                        sniffedSubs.addAll(sniffed.subs)
                        capturedUrl = sniffed.url
                        capturedHdrs = sniffed.reqHeaders
                        capturedUa = sniffed.userAgent
                        capturedTokens = sniffed.tokens
                    }

                    // Đăng ký token (như /generate.php -> ?token=...) trước khi probe & proxy
                    VidSrcFyiLocalProxy.clients = httpClients
                    VidSrcFyiLocalProxy.ua = capturedUa
                    VidSrcFyiLocalProxy.desktopUa = ua
                    VidSrcFyiLocalProxy.clearRuntimeLogs()
                    capturedTokens.forEach { (tokOrig, tokPair) ->
                        VidSrcFyiLocalProxy.registerToken(tokOrig, tokPair.first, tokPair.second)
                    }
                    capturedUrl?.let { VidSrcFyiLocalProxy.extractAndRegisterToken(it) }
                    val streamUrl = capturedUrl?.let { VidSrcFyiLocalProxy.stampToken(it) } ?: continue

                    val origin = Regex("""^(https?://[^/]+)""").find(innerEmbed)?.groupValues?.getOrNull(1)
                        ?: "https://stellarconductornexus.com"
                    val capRef = capturedHdrs.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                        ?.takeIf { it.startsWith("http") } ?: "$origin/"
                    val capOrig = capturedHdrs.entries.firstOrNull { it.key.equals("Origin", true) }?.value
                        ?.takeIf { it.startsWith("http") }
                        ?: (Regex("""^(https?://[^/]+)""").find(capRef)?.groupValues?.getOrNull(1) ?: origin)
                    val cookie = buildCookieFor(streamUrl, capRef)
                    val playHeaders = LinkedHashMap<String, String>()
                    capturedHdrs.forEach { (k, v) ->
                        val low = k.lowercase()
                        if (v.isNotBlank() && low != "accept-encoding" && low != "host" && low != "connection") {
                            playHeaders[k] = v
                        }
                    }
                    playHeaders["User-Agent"] = capturedUa
                    playHeaders["Referer"] = capRef
                    playHeaders["Origin"] = capOrig
                    if (cookie.isNotEmpty()) playHeaders["Cookie"] = cookie

                    val probe = probeStreamTypeBounded(streamUrl, playHeaders)
                    val detectedType = probe.type
                    val probeCode = probe.code
                    val snippet = probe.snippet
                    if (detectedType == null) {
                        ClipboardLogger.logAndCopy("Attempt $attempt Dead", "HTTP $probeCode -> ${streamUrl.take(120)}")
                        continue
                    }

                    if (!seenStreamUrls.add(streamUrl)) continue

                    // Bảo đảm đăng ký token cả trên probe.finalUrl sau redirect và cache playlist master
                    VidSrcFyiLocalProxy.extractAndRegisterToken(probe.finalUrl)
                    VidSrcFyiLocalProxy.defaultReferer = capRef
                    if (detectedType == ExtractorLinkType.M3U8 && probe.rawBytes.isNotEmpty()) {
                        VidSrcFyiLocalProxy.seedPlaylist(streamUrl, probe.finalUrl, probe.rawBytes)
                    }
                    val proxyOk = runCatching {
                        httpSync("http://127.0.0.1:${VidSrcFyiLocalProxy.port()}/ping")?.third?.trim() == "ok"
                    }.getOrDefault(false)

                    if (proxyOk && (detectedType == ExtractorLinkType.M3U8 || detectedType == ExtractorLinkType.VIDEO)) {
                        val hk = VidSrcFyiLocalProxy.registerHeaders(playHeaders)
                        if (detectedType == ExtractorLinkType.M3U8) {
                            val hasAudio = snippet.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
                            val maxHeight = Regex("""RESOLUTION=\d+x(\d+)""")
                                .findAll(snippet)
                                .mapNotNull { it.groupValues[1].toIntOrNull() }
                                .maxOrNull()
                            val autoUrl = VidSrcFyiLocalProxy.wrap(streamUrl, true, capRef, hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = if (hasAudio) "VidSrc.fyi (HLS Multi-Audio)" else "VidSrc.fyi (Auto ${maxHeight?.let { "${it}p" } ?: "HLS"})".trim(),
                                    url = autoUrl,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = ""
                                    this.quality = qualityFromHeight(maxHeight)
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++

                            var variantCount = 0
                            if (!hasAudio && snippet.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
                                val lines = snippet.lines()
                                val variantTargets = ArrayList<Pair<Int?, String>>(4)
                                for (i in lines.indices) {
                                    if (variantTargets.size >= 4) break
                                    if (!lines[i].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
                                    val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                                    val varUrl = VidSrcFyiLocalProxy.stampToken(absUrl(probe.finalUrl, uri))
                                    variantTargets.add(height to varUrl)
                                }
                                // Nạp sẵn variant playlist vào cache 127.0.0.1 phòng trường hợp token ngắn hạn hoặc chỉ dùng 1 lần
                                if (variantTargets.isNotEmpty()) {
                                    val warmPool = Executors.newFixedThreadPool(minOf(3, variantTargets.size))
                                    try {
                                        val warmFuts = variantTargets.map { (_, vUrl) ->
                                            warmPool.submit(Callable {
                                                runCatching {
                                                    val vp = probeStreamTypeBounded(vUrl, playHeaders)
                                                    if (vp.type == ExtractorLinkType.M3U8 && vp.rawBytes.isNotEmpty()) {
                                                        VidSrcFyiLocalProxy.seedPlaylist(vUrl, vp.finalUrl, vp.rawBytes)
                                                    }
                                                }
                                            })
                                        }
                                        warmFuts.forEach { runCatching { it.get(4, TimeUnit.SECONDS) } }
                                    } finally {
                                        warmPool.shutdownNow()
                                    }
                                }
                                for ((height, varUrl) in variantTargets) {
                                    val proxiedVariant = VidSrcFyiLocalProxy.wrap(varUrl, true, capRef, hk)
                                    callback.invoke(
                                        newExtractorLink(
                                            source = this.name,
                                            name = "VidSrc.fyi (${height?.let { "${it}p" } ?: "HD"})",
                                            url = proxiedVariant,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = ""
                                            this.quality = qualityFromHeight(height)
                                            this.headers = emptyMap()
                                        }
                                    )
                                    variantCount++
                                    emittedLinks++
                                }
                            }
                            ClipboardLogger.logAndCopy(
                                "Live/Proxy",
                                "HTTP $probeCode (Proxy 127.0.0.1 · ${if (hasAudio) "Multi-Audio" else "${1 + variantCount} link"}) -> ${streamUrl.take(90)}"
                            )
                            break
                        } else {
                            val proxiedMp4 = VidSrcFyiLocalProxy.wrap(streamUrl, false, capRef, hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = "VidSrc.fyi (MP4 Proxy)",
                                    url = proxiedMp4,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                            ClipboardLogger.logAndCopy("Live/Proxy", "HTTP $probeCode (MP4 127.0.0.1) -> ${streamUrl.take(90)}")
                            break
                        }
                    }

                    val finalUrl = when (detectedType) {
                        ExtractorLinkType.M3U8 ->
                            if (streamUrl.contains(".m3u8", ignoreCase = true)) streamUrl else "${streamUrl}#file.m3u8"
                        ExtractorLinkType.DASH ->
                            if (streamUrl.contains(".mpd", ignoreCase = true)) streamUrl else "${streamUrl}#file.mpd"
                        else -> streamUrl
                    }

                    val isMuxedHls = detectedType == ExtractorLinkType.M3U8 &&
                        !snippet.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true) &&
                        snippet.contains("#EXT-X-STREAM-INF", ignoreCase = true)

                    if (isMuxedHls) {
                        val variants = runCatching {
                            M3u8Helper.generateM3u8(
                                source = this.name,
                                streamUrl = finalUrl,
                                referer = capRef,
                                headers = playHeaders
                            )
                        }.getOrDefault(emptyList())
                        if (variants.isNotEmpty()) {
                            for (v in variants.take(5)) {
                                callback.invoke(v)
                                emittedLinks++
                            }
                            ClipboardLogger.logAndCopy("Live", "HTTP $probeCode (HLS ${variants.size} chất lượng) -> ${finalUrl.take(100)}")
                            break
                        }
                    }

                    val formatLabel = when (detectedType) {
                        ExtractorLinkType.DASH -> "DASH"
                        ExtractorLinkType.M3U8 -> if (snippet.contains("#EXT-X-MEDIA:TYPE=AUDIO", true)) "HLS Multi-Audio" else "HLS"
                        else -> "MP4"
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "VidSrc.fyi ($formatLabel)",
                            url = finalUrl,
                            type = detectedType
                        ) {
                            this.referer = capRef
                            this.quality = Qualities.P1080.value
                            this.headers = playHeaders
                        }
                    )
                    emittedLinks++
                    ClipboardLogger.logAndCopy("Live", "HTTP $probeCode ($formatLabel) -> ${finalUrl.take(100)}")
                    break
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.logAndCopy("Attempt $attempt Err", "${e.message}")
                }
            }

            // 3. Gom toàn bộ phụ đề đã giải nén & đẩy VI trước -> EN sau
            val extSubs = VidSrcFyiSubtitles.collectAndSort(subFutures)
            val totalSubs = emitOrderedSubtitles(sniffedSubs.toList(), extSubs, subtitleCallback)

            ClipboardLogger.logAndCopy(
                if (emittedLinks > 0) "Done" else "Failed",
                "Đã nạp $emittedLinks luồng phát & $totalSubs phụ đề (OpenSubs/SubDL 2 VI + 1 EN)."
            )
            emittedLinks > 0
        } finally {
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}
