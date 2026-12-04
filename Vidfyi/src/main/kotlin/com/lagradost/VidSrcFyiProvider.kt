package com.lagradost

import android.util.Base64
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho VidNest trên Android 7 / mạng VN.
 */
private object VidNestDns {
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
                    if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val ans = json.optJSONArray("Answer") ?: return@use emptyList<InetAddress>()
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
 * Proxy HTTP nội bộ 127.0.0.1 (FixedThreadPool 4 · LRU 32 mục):
 * - Khắc phục lỗi ExoPlayer 2001/2004 trên Android 7 (TLS + DoH + Origin/Referer chuẩn).
 * - Định tuyến HLS của Nova (.json variant, AES-128 key, /file2/...), Comet (.jpg TS), Raven (.html/.jpg variant + 64B PNG giả trước TS 0x47).
 * - Định tuyến DASH MPD của Zenith (s1.flixcdn.cyou/dash-mpd -> rewrite <BaseURL>/dash-seg/... về proxy /d/... để tải .m4s ổn định).
 */
private object VidNestLocalProxy {
    private const val MAX_HEADERS = 32
    private const val MAX_STREAM_IN_MEMORY = 2_621_440L
    private const val PLAYLIST_CACHE_TTL_MS = 18_000L
    private const val VOD_PLAYLIST_CACHE_TTL_MS = 300_000L
    private const val MAX_PLAYLIST_CACHE_SIZE = 32

    @Volatile
    private var server: ServerSocket? = null
    @Volatile
    private var pool: ExecutorService? = null
    @Volatile
    var clients: List<OkHttpClient> = emptyList()
    @Volatile
    var ua: String = ""
    @Volatile
    var desktopUa: String = ""
    @Volatile
    var defaultReferer: String = "https://vidnext.pro/"

    private val headerCounter = AtomicInteger(0)
    private val headerStore = object : LinkedHashMap<String, Map<String, String>>(MAX_HEADERS + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > MAX_HEADERS
    }

    private data class CachedPlaylist(
        val ts: Long,
        val ttlMs: Long,
        val finalUrl: String,
        val bytes: ByteArray
    )

    private val playlistCache = object : LinkedHashMap<String, CachedPlaylist>(36, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaylist>?): Boolean =
            size > MAX_PLAYLIST_CACHE_SIZE
    }

    private val loggedErrKeys = Collections.synchronizedSet(LinkedHashSet<String>())

    fun clearRuntimeLogs() {
        loggedErrKeys.clear()
    }

    fun seedPlaylist(requestUrl: String, finalUrl: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > 2_097_152) return
        val txt = stripBomAndLeading(String(bytes, Charsets.UTF_8))
        if (!txt.startsWith("#EXTM3U") && !txt.startsWith("<MPD", ignoreCase = true) && !txt.contains("<MPD", ignoreCase = true)) {
            return
        }
        val isStaticOrVod = txt.contains("#EXT-X-STREAM-INF", true) ||
            txt.contains("#EXT-X-ENDLIST", true) ||
            txt.contains("<MPD", true)
        val ttl = if (isStaticOrVod) VOD_PLAYLIST_CACHE_TTL_MS else PLAYLIST_CACHE_TTL_MS
        val entry = CachedPlaylist(System.currentTimeMillis(), ttl, finalUrl.ifBlank { requestUrl }, bytes)
        synchronized(playlistCache) {
            playlistCache[requestUrl] = entry
            if (finalUrl.isNotBlank() && finalUrl != requestUrl) {
                playlistCache[finalUrl] = entry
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
            Thread(r, "VidNest-LocalProxy").apply { isDaemon = true }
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
            name = "VidNest-ProxyAccept"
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

    private fun b64UrlEnc(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun b64UrlDec(s: String): String =
        runCatching { String(Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8) }.getOrDefault("")

    private fun isPlaylistUrl(u: String): Boolean =
        u.contains(".m3u8", true) ||
            u.contains("master.txt", true) ||
            u.contains("playlist.txt", true) ||
            u.contains("chunklist", true) ||
            u.contains("index-v", true)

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

    fun wrapDash(url: String, ref: String = defaultReferer, hk: String = ""): String {
        val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
        return "http://127.0.0.1:${port()}/p.mpd?u=" + enc(url) + "&r=" + enc(ref) + hkPart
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

    private fun rewriteM3u8(text: String, base: String, ref: String, hk: String): String {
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
                val rewrittenLine = Regex("""URI=["']([^"']+)["']""").replace(l) { m ->
                    val target = abs(base, m.groupValues[1])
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
                val target = abs(base, l.trim())
                val pl = if (nextIsSegment) target.contains(".m3u8", true) else (nextIsPlaylist || isPlaylistUrl(target))
                nextIsPlaylist = false
                nextIsSegment = false
                out.add(wrap(target, pl, ref, hk))
            }
        }
        return out.joinToString("\n")
    }

    private fun rewriteMpd(xml: String, finalUrl: String, ref: String, hk: String): String {
        val cleanXml = xml.removePrefix("\uFEFF")
        val p = port()
        val hkSeg = hk.ifBlank { "h0" }
        val b64Ref = b64UrlEnc(ref)
        val baseTagRe = Regex("""<BaseURL([^>]*)>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
        if (baseTagRe.containsMatchIn(cleanXml)) {
            return baseTagRe.replace(cleanXml) { m ->
                val attrs = m.groupValues[1]
                val rawBase = m.groupValues[2].trim()
                val absBase = abs(finalUrl, rawBase).let { if (it.endsWith("/")) it else "$it/" }
                val proxiedBase = "http://127.0.0.1:$p/d/$hkSeg/$b64Ref/${b64UrlEnc(absBase)}/"
                "<BaseURL$attrs>$proxiedBase</BaseURL>"
            }
        }
        val parentBase = finalUrl.substringBeforeLast('/') + "/"
        val proxiedParent = "http://127.0.0.1:$p/d/$hkSeg/$b64Ref/${b64UrlEnc(parentBase)}/"
        val mpdOpenRe = Regex("""(<MPD\b[^>]*>)""", RegexOption.IGNORE_CASE)
        val m = mpdOpenRe.find(cleanXml)
        return if (m != null) {
            cleanXml.replaceRange(m.range, "${m.groupValues[1]}\n  <BaseURL>$proxiedParent</BaseURL>")
        } else {
            cleanXml
        }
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

    /**
     * Tước header ảnh giả (.png/.jpg/.gif) trước gói MPEG-TS 0x47 (lặp mỗi 188 byte).
     * Bỏ qua 8 byte đầu nếu có chữ ký PNG (0x89 'P' 'N' 'G') vì byte thứ 4 là 'G' = 0x47!
     * Không cắt nhầm payload mã hóa AES-128 (yêu cầu khớp 3 gói 0x47 cách đều 188 byte).
     */
    private fun tsOffset(b: ByteArray): Int {
        if (b.size < 188 || isMp4Box(b)) return -1
        if (b[0] == 0x47.toByte() && (b.size % 188 == 0 || (b.size > 188 && b[188] == 0x47.toByte()))) return 0
        if (b.size < 377) return -1
        val isPngHeader = b.size >= 4 &&
            b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val start = if (isPngHeader) 8 else 0
        val lim = minOf(b.size - 376, 8192)
        for (i in start until lim) {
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

        val headerSets = ArrayList<Map<String, String>>(6).apply {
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
                add(mapOf("User-Agent" to desktopUa))
            }
        }

        var lastResp: okhttp3.Response? = null
        val retryableCodes = setOf(400, 401, 403, 406)
        for (hdrSet in headerSets) {
            for (client in activeClients) {
                lastResp?.close()
                lastResp = null
                val resp = runCatching {
                    val rb = Request.Builder().url(url)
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

            val target: String
            val ref: String
            val hk: String
            val isRawBin: Boolean
            val isLikelyM3u8: Boolean
            val isLikelyMpd: Boolean

            if (raw.startsWith("/d/")) {
                val pathOnly = raw.substringBefore('?').removePrefix("/d/")
                val query = if (raw.contains('?')) "?" + raw.substringAfter('?') else ""
                val segParts = pathOnly.split("/", limit = 4)
                if (segParts.size < 4) {
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                hk = if (segParts[0] == "h0") "" else segParts[0]
                ref = b64UrlDec(segParts[1]).takeIf { it.startsWith("http") } ?: defaultReferer
                val base = b64UrlDec(segParts[2]).takeIf { it.startsWith("http") } ?: ""
                if (base.isBlank()) {
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                target = abs(base, segParts[3] + query)
                isRawBin = true
                isLikelyM3u8 = false
                isLikelyMpd = false
            } else {
                val p = params(raw)
                ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
                hk = p["hk"].orEmpty()
                isRawBin = p["raw"] == "1"
                target = p["u"]?.takeIf { it.startsWith("http") } ?: run {
                    logProxyFail("BAD_URL", 400, raw)
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                isLikelyM3u8 = raw.startsWith("/p.m3u8")
                isLikelyMpd = raw.startsWith("/p.mpd")
            }

            val stored = if (hk.isNotBlank()) synchronized(headerStore) { headerStore[hk] } else null
            val isManifest = isLikelyM3u8 || isLikelyMpd
            if (isManifest) {
                val cached = synchronized(playlistCache) { playlistCache[target] }
                if (cached != null && System.currentTimeMillis() - cached.ts < cached.ttlMs) {
                    val txt = String(cached.bytes, Charsets.UTF_8)
                    val trim = stripBomAndLeading(txt)
                    val isMpdBody = isLikelyMpd || trim.contains("<MPD", true)
                    val body = if (isMpdBody) {
                        rewriteMpd(txt, cached.finalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                    } else {
                        rewriteM3u8(txt, cached.finalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                    }
                    val ct = if (isMpdBody) "application/dash+xml" else "application/vnd.apple.mpegurl"
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: $ct\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(body)
                    out.flush()
                    return
                }
            }

            val reqHeaders = buildSanitizedHeaders(stored, ref, if (isManifest) null else reqRange)
            upstream = executeUpstream(target, reqHeaders, if (method == "HEAD" && !isManifest) "HEAD" else "GET")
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

            val isTextOrManifestCt = rCt.contains("mpegurl", true) || rCt.contains("dash+xml", true) || rCt.startsWith("text/", true)
            val shouldStreamDirect = !isManifest && !isTextOrManifestCt &&
                (rCode == 206 || rContentLen > MAX_STREAM_IN_MEMORY || method == "HEAD" || raw.startsWith("/d/"))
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
            val textHead = stripBomAndLeading(String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8))
            val isM3u8Payload = !isRawBin && textHead.startsWith("#EXTM3U")
            if (isM3u8Payload) {
                val txt = String(bytes, Charsets.UTF_8)
                seedPlaylist(target, rFinalUrl, bytes)
                val body = rewriteM3u8(txt, rFinalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(body)
                out.flush()
                return
            }

            val isMpdPayload = !isRawBin && (isLikelyMpd || textHead.contains("<MPD", ignoreCase = true))
            if (isMpdPayload) {
                val txt = String(bytes, Charsets.UTF_8)
                seedPlaylist(target, rFinalUrl, bytes)
                val body = rewriteMpd(txt, rFinalUrl, ref, hk).toByteArray(Charsets.UTF_8)
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/dash+xml\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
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
private object VidNestSubServer {
    private const val MAX_CACHE_ITEMS = 16
    private val lock = Any()
    private val counter = AtomicInteger(0)
    private val cache = object : LinkedHashMap<String, Pair<String, ByteArray>>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, ByteArray>>?): Boolean =
            size > MAX_CACHE_ITEMS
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
            worker.name = "VidNest-SubServer"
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
 * Bộ tìm & giải nén phụ đề song song cho VidNest (thuần OkHttp + ExecutorService):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio v3 fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (API + keyless qua subdl.com + giải nén ZIP).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object VidNestSubtitles {
    private const val SUBDL_API_KEY = ""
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

    fun isEnglishLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "en" || s == "eng" || s.startsWith("english")
    }

    fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") -> "vi"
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
            pool.submit(Callable<List<SubCandidate>> { fromOpenSubtitlesQuota(clients, imdbId, tmdbId, title, season, episode, isTv, "vie", TARGET_OS_VI) }),
            pool.submit(Callable<List<SubCandidate>> { fromOpenSubtitlesQuota(clients, imdbId, tmdbId, title, season, episode, isTv, "eng", TARGET_OS_EN) }),
            pool.submit(Callable<List<SubCandidate>> { fromSubDLQuota(clients, imdbId, tmdbId, title, year, season, episode, isTv) })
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
        return merged
            .distinctBy { it.url }
            .sortedWith(compareBy<SubCandidate> { if (it.langCode == "vi") 0 else 1 }.thenByDescending { it.score })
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
        if (low.startsWith("<!doctype") || low.startsWith("<html")) return false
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
                            if (Regex("""(s0?$s2.?e0?$ep2|\b${season ?: 1}x0?$ep2\b|\be$ep2\b)""").containsMatchIn(name)) {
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
            return VidNestSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                VidNestSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
        return VidNestSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
            val clean = title.replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "").trim()
            if (year != null && year > 1900) queries.add("$clean $year")
            queries.add(clean)
        }
        val kindPath = if (isTv) "tv" else "movie"
        for (q in queries.distinct()) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val html = httpGetText(clients, "https://subdl.com/search/$encoded") ?: continue
            val candidates = Regex("""href="(https://subdl\.com/subtitle/sd[^"'\s]+|/subtitle/sd[^"'\s]+)"""")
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
        val matches = Regex("""href="(https://dl\.subdl\.com/subtitle/[^"'\s]+)"""")
            .findAll(html).toList()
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

class VidNestProvider : MainAPI() {
    override var mainUrl = "https://vidnext.pro"
    override var name = "VidNest"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val fallbackUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"

    private val playerKey =
        "3a67e8866ae1d2bb9e81fe7f73315a56eb3bdf5e3e755c7554c8be6910aa6b13"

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

    private val posterCache = ConcurrentHashMap<String, String>()
    private val imdbCache = ConcurrentHashMap<Int, String>()

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(VidNestDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(VidNestDns.dohFirst)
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
            .dns(VidNestDns.dohFirst)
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
        "/api/discover/views?type=movie&views=week" to "Trending Movies",
        "/api/discover/views?type=tv&views=week" to "Trending TV Shows",
        "/api/discover/movies?ordering=created_at&direction=desc" to "Latest Movies",
        "/api/discover/tv?ordering=last_upload_date&direction=desc" to "Latest TV Shows",
        "/api/discover/movies?slider=1&ordering=views_month&direction=desc" to "Featured Movies",
        "/api/discover/movies?ordering=views&direction=desc" to "Top Viewed Movies",
        "/api/discover/tv?ordering=views&direction=desc" to "Top Viewed TV Shows"
    )

    private fun apiHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "x-player-key" to playerKey,
        "Accept" to "application/json"
    )

    private fun playbackHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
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
                        val body = runCatching { resp.peekBody(1_048_576).string() }.getOrDefault("")
                        Triple(resp.code, resp.request.url.toString(), body)
                    }
                }.getOrNull()
                if (res != null && res.first in 200..399) return res
                if (res == null || (res.first != 403 && res.first != 406)) break
            }
        }
        return null
    }

    private fun proxyImage(path: String?, size: String = "w500"): String {
        if (path.isNullOrBlank() || path == "null") return ""
        val clean = if (path.startsWith("/")) path else "/$path"
        val tmdbImg = "https://image.tmdb.org/t/p/$size$clean"
        return "https://wsrv.nl/?url=${URLEncoder.encode(tmdbImg, "UTF-8")}&w=${size.removePrefix("w")}&output=webp"
    }

    private fun parseYear(date: String?): Int? {
        if (date.isNullOrBlank()) return null
        return Regex("""^(\d{4})""").find(date)?.groupValues?.getOrNull(1)?.toIntOrNull()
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
                mapOf("User-Agent" to ua, "Authorization" to "Bearer $tmdbBearerToken", "Accept" to "application/json")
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

    private fun resolvePosterSync(mediaType: String, tmdbId: Int): String {
        val cacheKey = "$mediaType:$tmdbId"
        posterCache[cacheKey]?.let { return it }
        val details = tmdbGet("/$mediaType/$tmdbId") ?: return ""
        val url = proxyImage(details.optString("poster_path", ""), "w500")
        if (url.isNotEmpty()) posterCache[cacheKey] = url
        return url
    }

    private data class CatalogEntry(
        val type: String,
        val tmdbId: Int,
        val title: String,
        val year: Int?,
        val quality: String,
        val imdbId: String
    )

    private fun parseCatalogArray(arr: JSONArray, defaultType: String): List<CatalogEntry> {
        val list = ArrayList<CatalogEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val tmdbStr = obj.optString("tmdbid", "").trim()
            val tmdbId = tmdbStr.toIntOrNull() ?: obj.optInt("tmdbid", 0)
            if (tmdbId <= 0) continue
            val rawTitle = obj.optString("title", "").ifBlank { obj.optString("orig_title", "") }
            val title = rawTitle.replace(Regex("""\s+"""), " ").trim()
            if (title.isBlank()) continue
            val rawType = obj.optString("type", defaultType).lowercase()
            val mediaType = if (rawType == "tv" || rawType == "series") "tv" else "movie"
            val year = obj.optInt("year", 0).takeIf { it > 1900 }
            val quality = obj.optString("quality", "").ifBlank { obj.optString("Quality", "") }.trim()
            val imdbId = obj.optString("imdb_id", "").trim()
            if (imdbId.startsWith("tt")) imdbCache[tmdbId] = imdbId
            list.add(CatalogEntry(mediaType, tmdbId, title, year, quality, imdbId))
        }
        return list
    }

    private fun enrichCatalogItems(entries: List<CatalogEntry>): List<SearchResponse> {
        if (entries.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(4, entries.size))
        return try {
            val futs = entries.map { entry ->
                entry to pool.submit(Callable<String> { resolvePosterSync(entry.type, entry.tmdbId) })
            }
            futs.map { (entry, fut) ->
                val poster = runCatching { fut.get(6, TimeUnit.SECONDS) }.getOrDefault("")
                val dataUrl = "vidnest:${entry.type}:${entry.tmdbId}"
                if (entry.type == "tv") {
                    newTvSeriesSearchResponse(entry.title, dataUrl, TvType.TvSeries) {
                        this.posterUrl = poster.ifBlank { null }
                        this.year = entry.year
                    }
                } else {
                    newMovieSearchResponse(entry.title, dataUrl, TvType.Movie) {
                        this.posterUrl = poster.ifBlank { null }
                        this.year = entry.year
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun tmdbObjToSearchResponse(obj: JSONObject): SearchResponse? {
        val id = obj.optInt("id", 0)
        if (id <= 0) return null
        val mediaType = obj.optString("media_type")
        if (mediaType.isNotBlank() && mediaType != "movie" && mediaType != "tv") return null
        val isTv = if (mediaType.isNotBlank()) mediaType == "tv" else (obj.has("first_air_date") || obj.has("name"))
        val type = if (isTv) "tv" else "movie"
        val title = obj.optString(if (isTv) "name" else "title", "").trim()
        if (title.isBlank()) return null
        val poster = proxyImage(obj.optString("poster_path", ""), "w500")
        if (poster.isNotEmpty()) posterCache["$type:$id"] = poster
        val year = parseYear(obj.optString(if (isTv) "first_air_date" else "release_date", ""))
        val dataUrl = "vidnest:$type:$id"
        return if (isTv) {
            newTvSeriesSearchResponse(title, dataUrl, TvType.TvSeries) {
                this.posterUrl = poster.ifBlank { null }
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, dataUrl, TvType.Movie) {
                this.posterUrl = poster.ifBlank { null }
                this.year = year
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if (request.data.contains("?")) "&" else "?"
        val url = "$mainUrl${request.data}${sep}page=$page&resultsPerPage=20"
        val defaultType = if (request.data.contains("tv")) "tv" else "movie"
        val body = httpSync(url, mapOf("User-Agent" to ua, "Accept" to "application/json"))?.third
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val json = runCatching { JSONObject(body) }.getOrNull()
            ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val entries = parseCatalogArray(json.optJSONArray("data") ?: JSONArray(), defaultType)
        val items = enrichCatalogItems(entries)
        val currentPage = json.optInt("current_page", page)
        val lastPage = json.optInt("last_page", currentPage)
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = currentPage < lastPage
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")
        if (q.length >= 3) {
            val pool = Executors.newFixedThreadPool(2)
            val catalogEntries = try {
                val futs: List<Future<List<CatalogEntry>>> = listOf("movies" to "movie", "tv" to "tv").map { (endpoint, type) ->
                    pool.submit(Callable<List<CatalogEntry>> {
                        val body = httpSync(
                            "$mainUrl/api/discover/$endpoint?query=$encoded&resultsPerPage=20",
                            mapOf("User-Agent" to ua, "Accept" to "application/json")
                        )?.third ?: return@Callable emptyList<CatalogEntry>()
                        val arr = runCatching { JSONObject(body).optJSONArray("data") }.getOrNull() ?: JSONArray()
                        parseCatalogArray(arr, type)
                    })
                }
                futs.flatMap { runCatching { it.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyList<CatalogEntry>()) }
            } finally {
                pool.shutdownNow()
            }
            if (catalogEntries.isNotEmpty()) {
                return enrichCatalogItems(catalogEntries.distinctBy { "${it.type}:${it.tmdbId}" })
            }
        }
        val tmdbJson = tmdbGet("/search/multi?query=$encoded&include_adult=false&page=1")
            ?: return emptyList()
        val results = tmdbJson.optJSONArray("results") ?: JSONArray()
        val out = ArrayList<SearchResponse>(results.length())
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            tmdbObjToSearchResponse(obj)?.let { out.add(it) }
        }
        return out
    }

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

        Regex("""vidnest:(movie|tv):(\d+)(?::(\d+):(\d+))?""").find(base)?.let { m ->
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
        Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""").find(base)?.let { m ->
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
        if (imdbId.startsWith("tt")) imdbCache[tmdbId] = imdbId

        val canonical = "vidnest:${ref.type}:$tmdbId"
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
                        val epData = "vidnest:tv:$tmdbId:$sNum:$epNum|$imdbId|${year ?: 0}|$cleanTitle"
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
    // Stream Extraction + Bounded Pre-Flight Probe + LocalProxy + 2 VI / 1 EN Subs
    // =========================================================================

    private data class ServerDef(val id: String, val label: String, val query: String, val order: Int)

    // Ưu tiên HLS (Nova, Comet, Raven) trước DASH HEVC (Zenith) cho TV Android 7 RAM 1GB
    private val servers = listOf(
        ServerDef("vidora", "Nova", "", 0),
        ServerDef("q7mv", "Comet", "?source=q7mv", 1),
        ServerDef("j5wq", "Raven", "?source=j5wq", 2),
        ServerDef("f3xr", "Zenith", "?source=f3xr", 3)
    )

    private data class ResolvedSub(val label: String, val url: String, val langCode: String)

    private data class ProbeInfo(
        val type: ExtractorLinkType?,
        val code: Int,
        val finalUrl: String,
        val snippet: String,
        val rawBytes: ByteArray
    )

    private data class ResolvedStream(
        val serverLabel: String,
        val rawUrl: String,
        val probe: ProbeInfo,
        val quality: Int
    )

    private data class ServerFetchResult(
        val order: Int,
        val logLine: String,
        val streams: List<ResolvedStream>,
        val subs: List<ResolvedSub>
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
                    val rawBytes = if (ct.contains("video/") || rawUrl.contains(".mp4", ignoreCase = true) || rawUrl.contains(".mkv", ignoreCase = true)) {
                        runCatching { resp.peekBody(32_768).bytes() }.getOrDefault(ByteArray(0))
                    } else {
                        resp.body?.byteStream()?.use { readBoundedPrefix(it, 2_097_152) } ?: ByteArray(0)
                    }
                    val snippet = String(rawBytes, 0, minOf(rawBytes.size, 65_536), Charsets.UTF_8)
                    val trim = snippet.removePrefix("\uFEFF").trimStart()
                    val detected = when {
                        trim.contains("#EXTM3U") -> ExtractorLinkType.M3U8
                        trim.contains("<MPD", ignoreCase = true) -> ExtractorLinkType.DASH
                        ct.contains("video/") || rawUrl.contains(".mp4", ignoreCase = true) || rawUrl.contains(".mkv", ignoreCase = true) -> ExtractorLinkType.VIDEO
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

    private fun normalizeSubUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http", ignoreCase = true)) trimmed
        else "$mainUrl/api/stream/${trimmed.removePrefix("/")}"
    }

    private fun extractTracks(arr: JSONArray?, sourceTag: String): List<ResolvedSub> {
        if (arr == null) return emptyList()
        val subs = ArrayList<ResolvedSub>(arr.length())
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val rawSrc = t.optString("src", "").ifBlank { t.optString("file", "") }.trim()
            if (rawSrc.isBlank()) continue
            val fullUrl = normalizeSubUrl(rawSrc)
            val rawLang = t.optString("language", "").trim()
            val rawLabel = t.optString("languageName", "")
                .ifBlank { t.optString("label", "") }
                .ifBlank { rawLang.ifBlank { "Subtitle" } }
                .trim()
            val code = VidNestSubtitles.normalizeLang(rawLang.ifBlank { rawLabel })
            val display = if (sourceTag.isNotBlank() && !rawLabel.contains(sourceTag)) "$rawLabel [$sourceTag]" else rawLabel
            subs.add(ResolvedSub(display, fullUrl, code))
        }
        return subs
    }

    private fun queryVidNestServer(
        srv: ServerDef,
        streamPath: String,
        reqHeaders: Map<String, String>,
        playHeaders: Map<String, String>
    ): ServerFetchResult {
        val apiUrl = "$mainUrl/api/stream/v1/$streamPath${srv.query}"
        val logSb = StringBuilder()
        val validStreams = ArrayList<ResolvedStream>()
        val extraSubs = ArrayList<ResolvedSub>()

        runCatching {
            val resp = httpSync(apiUrl, reqHeaders)
            if (resp == null || resp.first !in 200..299) {
                logSb.append("${srv.label} (${srv.id}) -> API HTTP ${resp?.first ?: 0}")
                return@runCatching
            }
            val json = JSONObject(resp.third)
            if (!json.optBoolean("result", false)) {
                logSb.append("${srv.label} (${srv.id}) -> result=false")
                return@runCatching
            }
            val sources = json.optJSONArray("sources") ?: JSONArray()
            if (sources.length() == 0) {
                logSb.append("${srv.label} (${srv.id}) -> 0 sources")
                return@runCatching
            }
            for (i in 0 until sources.length()) {
                val srcObj = sources.optJSONObject(i) ?: continue
                extraSubs.addAll(extractTracks(srcObj.optJSONArray("tracks"), srv.label))
                val rawStreamUrl = srcObj.optString("url", "").trim()
                if (!rawStreamUrl.startsWith("http")) continue
                val probe = probeStreamTypeBounded(rawStreamUrl, playHeaders)
                if (probe.type == null) {
                    logSb.append("${srv.label} (${srv.id}) -> DEAD HTTP ${probe.code}; ")
                    continue
                }
                val tagFormat = when (probe.type) {
                    ExtractorLinkType.DASH -> "DASH"
                    ExtractorLinkType.M3U8 -> "HLS"
                    else -> "MP4"
                }
                val displayName = if (sources.length() > 1) {
                    "VidNest • ${srv.label} ($tagFormat #${i + 1})"
                } else {
                    "VidNest • ${srv.label} ($tagFormat)"
                }
                validStreams.add(ResolvedStream(displayName, rawStreamUrl, probe, Qualities.P1080.value))
                logSb.append("${srv.label} (${srv.id}) -> LIVE [$tagFormat HTTP ${probe.code}]")
            }
        }.onFailure { ex ->
            logSb.append("${srv.label} (${srv.id}) -> ERR: ${ex.message}")
        }
        return ServerFetchResult(srv.order, logSb.toString(), validStreams, extraSubs)
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset("VidNest loadLinks: $data")
        val subPool = Executors.newFixedThreadPool(3)
        val serverPool = Executors.newFixedThreadPool(5)

        return try {
            val ref = parseRef(data) ?: run {
                ClipboardLogger.logAndCopy("Error", "Không phân tích được data: $data")
                return false
            }

            var imdbId = ref.imdbId ?: imdbCache[ref.tmdbId]
            var metaTitle = ref.title
            var metaYear = ref.year
            if (imdbId.isNullOrBlank() || metaTitle.isNullOrBlank()) {
                val resolved = VidNestSubtitles.resolveMetaFromTmdb(httpClients, ref.tmdbId.toString(), metaTitle, ref.type == "tv")
                if (imdbId.isNullOrBlank()) imdbId = resolved.first
                if (metaTitle.isNullOrBlank()) metaTitle = resolved.second
                if (metaYear == null) metaYear = resolved.third
                if (!imdbId.isNullOrBlank()) imdbCache[ref.tmdbId] = imdbId
            }

            // 1. Chạy song song từ đầu: OpenSubtitles (2 VI + 1 EN) & SubDL (2 VI + 1 EN)
            val extSubFutures = VidNestSubtitles.submitAll(
                subPool, httpClients, imdbId, ref.tmdbId.toString(), metaTitle, metaYear,
                ref.season, ref.episode, ref.type == "tv"
            )

            val streamPath = if (ref.type == "tv") {
                val s = ref.season ?: 1
                val e = ref.episode ?: 1
                "tv/${ref.tmdbId}/$s/$e"
            } else {
                "movie/${ref.tmdbId}"
            }
            val reqHeaders = apiHeaders()
            val playHeaders = playbackHeaders()

            // 2. Truy vấn đồng thời endpoint phụ đề gốc VidNest + 4 server stream (Nova, Comet, Raven, Zenith)
            val dedicatedSubFuture = serverPool.submit(Callable<List<ResolvedSub>> {
                val subUrl = "$mainUrl/api/stream/v1/subtitles/$streamPath"
                val resp = httpSync(subUrl, reqHeaders)
                if (resp != null && resp.first in 200..299) {
                    val json = runCatching { JSONObject(resp.third) }.getOrNull()
                    extractTracks(json?.optJSONArray("tracks"), "VidNest")
                } else {
                    ClipboardLogger.logAndCopy("Subtitles", "VidNest native HTTP ${resp?.first ?: 0}")
                    emptyList<ResolvedSub>()
                }
            })

            val serverFutures = servers.map { srv ->
                serverPool.submit(Callable<ServerFetchResult> { queryVidNestServer(srv, streamPath, reqHeaders, playHeaders) })
            }

            val dedicatedSubs = runCatching { dedicatedSubFuture.get(10, TimeUnit.SECONDS) }.getOrDefault(emptyList())
            val serverResults = serverFutures.mapNotNull { fut ->
                runCatching { fut.get(16, TimeUnit.SECONDS) }.getOrNull()
            }.sortedBy { it.order }

            // 3. Gom và sắp xếp phụ đề: Tiếng Việt (OpenSubs/SubDL + VidNest) trước -> English -> khác
            val extSubs = VidNestSubtitles.collectAndSort(extSubFutures)
            val nativeSubs = dedicatedSubs + serverResults.flatMap { it.subs }
            val seenSubUrls = HashSet<String>()
            var subCount = 0

            for (sub in extSubs.filter { it.langCode == "vi" }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in nativeSubs.filter { it.langCode == "vi" || VidNestSubtitles.isVietnameseLabel(it.label) }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in extSubs.filter { it.langCode == "en" }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in nativeSubs.filter { it.langCode == "en" || VidNestSubtitles.isEnglishLabel(it.label) }.take(2)) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in nativeSubs.filter { it.langCode != "vi" && it.langCode != "en" }.take(6)) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }

            // 4. Khởi động VidNestLocalProxy (127.0.0.1) để phát mượt .jpg/.json/.png/MPD trên Android TV 7
            VidNestLocalProxy.clearRuntimeLogs()
            VidNestLocalProxy.clients = httpClients
            VidNestLocalProxy.ua = ua
            VidNestLocalProxy.desktopUa = fallbackUa
            VidNestLocalProxy.defaultReferer = "$mainUrl/"
            val proxyPort = VidNestLocalProxy.port()
            val hk = VidNestLocalProxy.registerHeaders(playHeaders)

            val seenStreamUrls = HashSet<String>()
            var streamCount = 0

            for (res in serverResults) {
                if (res.logLine.isNotBlank()) ClipboardLogger.logAndCopy("Server", res.logLine)
                for (st in res.streams) {
                    if (!seenStreamUrls.add(st.rawUrl)) continue
                    val probe = st.probe
                    when (probe.type) {
                        ExtractorLinkType.M3U8 -> {
                            VidNestLocalProxy.seedPlaylist(st.rawUrl, probe.finalUrl, probe.rawBytes)
                            val proxiedMaster = VidNestLocalProxy.wrap(st.rawUrl, playlist = true, ref = "$mainUrl/", hk = hk)
                            val hasVariants = probe.snippet.contains("#EXT-X-STREAM-INF", ignoreCase = true)
                            val hasAudio = probe.snippet.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

                            if (proxyPort > 0) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = this.name,
                                        name = if (hasVariants && !hasAudio) "${st.serverLabel} (Auto Proxy)" else "${st.serverLabel} (Proxy)",
                                        url = proxiedMaster,
                                        type = ExtractorLinkType.M3U8
                                    ) {
                                        this.referer = ""
                                        this.quality = st.quality
                                        this.headers = emptyMap()
                                    }
                                )
                                streamCount++

                                if (!hasAudio && hasVariants) {
                                    val lines = probe.snippet.lines()
                                    val variantTargets = ArrayList<Pair<Int?, String>>(5)
                                    for (i in lines.indices) {
                                        if (variantTargets.size >= 5) break
                                        if (!lines[i].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
                                        val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                                        val height = Regex("""RESOLUTION=\d+x(\d+)""").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                                        variantTargets.add(height to absUrl(probe.finalUrl, uri))
                                    }
                                    if (variantTargets.isNotEmpty()) {
                                        val warmPool = Executors.newFixedThreadPool(minOf(3, variantTargets.size))
                                        try {
                                            val futs = variantTargets.map { (_, vUrl) ->
                                                warmPool.submit(Callable<Unit> {
                                                    runCatching {
                                                        val vp = probeStreamTypeBounded(vUrl, playHeaders)
                                                        if (vp.type == ExtractorLinkType.M3U8 && vp.rawBytes.isNotEmpty()) {
                                                            VidNestLocalProxy.seedPlaylist(vUrl, vp.finalUrl, vp.rawBytes)
                                                        }
                                                    }
                                                    Unit
                                                })
                                            }
                                            futs.forEach { runCatching { it.get(4, TimeUnit.SECONDS) } }
                                        } finally {
                                            warmPool.shutdownNow()
                                        }
                                        for ((height, varUrl) in variantTargets) {
                                            val proxiedVar = VidNestLocalProxy.wrap(varUrl, playlist = true, ref = "$mainUrl/", hk = hk)
                                            callback.invoke(
                                                newExtractorLink(
                                                    source = this.name,
                                                    name = "${st.serverLabel} (${height?.let { "${it}p" } ?: "HD"})",
                                                    url = proxiedVar,
                                                    type = ExtractorLinkType.M3U8
                                                ) {
                                                    this.referer = ""
                                                    this.quality = qualityFromHeight(height)
                                                    this.headers = emptyMap()
                                                }
                                            )
                                            streamCount++
                                        }
                                    }
                                }
                                continue
                            }

                            val finalUrl = if (st.rawUrl.contains(".m3u8", ignoreCase = true)) st.rawUrl else "${st.rawUrl}#file.m3u8"
                            val variants = if (!hasAudio && hasVariants) {
                                runCatching {
                                    M3u8Helper.generateM3u8(
                                        source = this.name,
                                        streamUrl = finalUrl,
                                        referer = "$mainUrl/",
                                        headers = playHeaders
                                    )
                                }.getOrDefault(emptyList())
                            } else emptyList()
                            if (variants.isNotEmpty()) {
                                for (v in variants.take(5)) {
                                    callback.invoke(v)
                                    streamCount++
                                }
                            } else {
                                callback.invoke(
                                    newExtractorLink(this.name, st.serverLabel, finalUrl, ExtractorLinkType.M3U8) {
                                        this.referer = "$mainUrl/"
                                        this.quality = st.quality
                                        this.headers = playHeaders
                                    }
                                )
                                streamCount++
                            }
                        }

                        ExtractorLinkType.DASH -> {
                            VidNestLocalProxy.seedPlaylist(st.rawUrl, probe.finalUrl, probe.rawBytes)
                            val proxiedDash = if (proxyPort > 0) {
                                VidNestLocalProxy.wrapDash(st.rawUrl, ref = "$mainUrl/", hk = hk)
                            } else {
                                if (st.rawUrl.contains(".mpd", ignoreCase = true)) st.rawUrl else "${st.rawUrl}#file.mpd"
                            }
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = if (proxyPort > 0) "${st.serverLabel} (Proxy)" else st.serverLabel,
                                    url = proxiedDash,
                                    type = ExtractorLinkType.DASH
                                ) {
                                    this.referer = if (proxyPort > 0) "" else "$mainUrl/"
                                    this.quality = st.quality
                                    this.headers = if (proxyPort > 0) emptyMap() else playHeaders
                                }
                            )
                            streamCount++
                        }

                        else -> {
                            val proxiedVideo = if (proxyPort > 0) {
                                VidNestLocalProxy.wrap(st.rawUrl, playlist = false, ref = "$mainUrl/", hk = hk)
                            } else st.rawUrl
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = st.serverLabel,
                                    url = proxiedVideo,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = if (proxyPort > 0) "" else "$mainUrl/"
                                    this.quality = st.quality
                                    this.headers = if (proxyPort > 0) emptyMap() else playHeaders
                                }
                            )
                            streamCount++
                        }
                    }
                }
            }

            ClipboardLogger.logAndCopy(
                if (streamCount > 0) "Done" else "Failed",
                "Đã nạp $streamCount luồng phát & $subCount phụ đề (OpenSubs/SubDL 2 VI + 1 EN)."
            )
            streamCount > 0
        } catch (e: Throwable) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.error("loadLinks", data, e)
            false
        } finally {
            serverPool.shutdownNow()
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}
