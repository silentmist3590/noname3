package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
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
import com.lagradost.cloudstream3.utils.loadExtractor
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

private const val BASE_URL = "https://multiembed.mov"
private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val IMG_PROXY = "https://wsrv.nl/?url="

private val ID_REGEX = Regex("""(movie|tv):(\d+)(?::(\d+):(\d+))?""")

private data class Ref(
    val type: String,
    val id: Int,
    val season: Int?,
    val episode: Int?,
    val imdbId: String?,
    val year: Int?,
    val title: String?
)

private fun parseRef(raw: String): Ref? {
    val parts = raw.split("|")
    val m = ID_REGEX.find(parts[0]) ?: return null
    val id = m.groupValues[2].toIntOrNull() ?: return null
    val imdb = parts.getOrNull(1)?.trim()?.takeIf { it.startsWith("tt") }
    val year = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it > 1900 }
    val title = parts.getOrNull(3)?.trim()?.takeIf { it.isNotBlank() }
    return Ref(
        type = m.groupValues[1],
        id = id,
        season = m.groupValues[3].toIntOrNull(),
        episode = m.groupValues[4].toIntOrNull(),
        imdbId = imdb,
        year = year,
        title = title
    )
}

private data class SniffCapture(
    val url: String,
    val headers: Map<String, String>,
    val referer: String,
    val sourceLabel: String
)

private data class HosterCapture(
    val url: String,
    val referer: String,
    val label: String
)

private data class SniffResult(
    val streams: List<SniffCapture>,
    val hosters: List<HosterCapture>
)

private val AD_DOMAINS = listOf(
    "doubleclick.net", "googlesyndication.com", "googleadservices.com",
    "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
    "adsterra.com", "adcash.com", "rapidadexchange.com", "youradexchange.com",
    "adexchangerapid.com", "googletagmanager.com", "googletagservices.com",
    "crwdcntrl.net", "tynt.com", "mrktmtrcs.net", "dtscout.com", "onaudience.com",
    "histats.com", "luugy.com", "llvpn.com", "rtmark.net", "dvzcfqpdoaxtr.website",
    "adsco.re", "ntwkbc21.com", "ntwkbc42.com", "usrpubtrck.com", "cdn4ads.com",
    "bkkunbeurvocc.website", "enveulpwblred.space", "my.rtmark.net",
    "bdcdmyzacrjkh.space", "acscdn.com", "aclib.net", "createlouisville.org",
    "workdeadlinededicate.com", "protrafficinspector.com", "push-sdk.com", "portalfluently.com",
    "5gvci.com", "jwpltx.com", "ping.gif"
)

private val JUNK_ASSET_REGEX = Regex("""\.(css|png|jpe?g|gif|webp|svg|woff2?|ttf|eot|ico)(\?|$)""", RegexOption.IGNORE_CASE)
private val BROKEN_SERVERS = listOf("vipstream-A")

/**
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho Android 7 TV Box.
 */
private object SuperembedDns {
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
 * Proxy cục bộ 127.0.0.1 cho Superembed (TV Android 7 RAM 1GB):
 * - Dùng FixedThreadPool(4), socket timeout 30s và bộ nhớ đệm LRU tối đa 32 bộ header.
 * - Tự gắn đủ Cookie / Referer / Origin / User-Agent cho stream bắt từ streamingnow.mov & các hoster nội bộ.
 * - Tự tước byte ảnh ngụy trang .jpg/.png trước sync-byte 0x47 (MPEG-TS).
 */
private object SuperembedLocalProxy {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile var clients: List<OkHttpClient> = emptyList()
    @Volatile var ua: String = ""
    @Volatile var defaultReferer: String = "https://streamingnow.mov/"

    private val headerCounter = AtomicInteger(0)
    private val headerStore = object : LinkedHashMap<String, Map<String, String>>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>?): Boolean =
            size > 32
    }

    fun port(): Int = synchronized(this) {
        server?.let { return it.localPort }
        val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "Superembed-LocalProxy").apply { isDaemon = true }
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
            name = "Superembed-ProxyAccept"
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
    private fun isPlaylistUrl(u: String) =
        u.contains(".m3u8", true) || u.contains("_stream", true) || u.contains("master.txt", true) || u.contains("playlist.txt", true)

    fun wrap(
        url: String,
        playlist: Boolean = isPlaylistUrl(url),
        ref: String = defaultReferer,
        hk: String = ""
    ): String {
        val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
        return "http://127.0.0.1:${port()}/" + (if (playlist) "p.m3u8" else "seg") + "?u=" + enc(url) + "&r=" + enc(ref) + hkPart
    }

    private fun abs(base: String, u: String): String =
        try { URI(base).resolve(u.replace("\\/", "/")).toString() } catch (_: Throwable) { u }

    private fun rewrite(text: String, base: String, ref: String, hk: String): String =
        text.lines().joinToString("\n") { l ->
            when {
                l.isBlank() -> l
                l.startsWith("#") -> Regex("URI=\"([^\"]+)\"").replace(l) { m ->
                    val target = abs(base, m.groupValues[1])
                    "URI=\"" + wrap(target, isPlaylistUrl(target), ref, hk) + "\""
                }
                else -> {
                    val target = abs(base, l.trim())
                    wrap(target, isPlaylistUrl(target), ref, hk)
                }
            }
        }

    private fun params(raw: String): Map<String, String> =
        raw.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        }

    private fun tsOffset(b: ByteArray): Int {
        if (b.isNotEmpty() && b[0] == 0x47.toByte()) return 0
        val lim = minOf(b.size - 376, 8192)
        for (i in 0 until lim) {
            if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return i
        }
        return -1
    }

    private class R(val code: Int, val ct: String, val url: String, val bytes: ByteArray)

    private fun fetch(url: String, headers: Map<String, String>): R {
        val activeClients = clients.ifEmpty { listOf(app.baseClient) }
        var last: R? = null
        for (client in activeClients) {
            val res = runCatching {
                val rb = Request.Builder().url(url)
                headers.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                client.newCall(rb.build()).execute().use { r ->
                    R(r.code, r.header("Content-Type") ?: "application/octet-stream", r.request.url.toString(), r.body?.bytes() ?: ByteArray(0))
                }
            }.getOrNull()
            if (res != null) {
                last = res
                if (res.code in 200..399) return res
            }
        }
        return last ?: R(502, "text/plain", url, ByteArray(0))
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 30_000
            val inp = BufferedReader(InputStreamReader(c.getInputStream()))
            val first = inp.readLine() ?: return
            var hLines = 0
            while (hLines < 64) {
                val l = inp.readLine() ?: break
                if (l.isEmpty()) break
                hLines++
            }
            val raw = first.split(" ").getOrNull(1) ?: return
            val out = c.getOutputStream()
            if (raw.startsWith("/ping")) {
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                out.flush()
                return
            }
            val p = params(raw)
            val ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
            val hk = p["hk"].orEmpty()
            val stored = if (hk.isNotBlank()) synchronized(headerStore) { headerStore[hk] } else null
            val target = p["u"] ?: run {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val reqHeaders = LinkedHashMap<String, String>()
            reqHeaders["User-Agent"] = ua
            reqHeaders["Referer"] = ref
            stored?.forEach { (k, v) -> if (v.isNotBlank()) reqHeaders[k] = v }

            val r = fetch(target, reqHeaders)
            if (r.code >= 400 || r.bytes.isEmpty()) {
                val code = if (r.code >= 400) r.code else 502
                out.write("HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val bytes = r.bytes
            val textHead = String(bytes, 0, minOf(bytes.size, 64), Charsets.UTF_8).trimStart()
            val isM3u8Payload = textHead.startsWith("#EXTM3U")
            if (raw.startsWith("/p.m3u8") || isM3u8Payload) {
                val txt = String(bytes, Charsets.UTF_8)
                val body = if (txt.trimStart().startsWith("#EXTM3U")) rewrite(txt, r.url, ref, hk).toByteArray() else bytes
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body)
                out.flush()
                return
            }
            val off = tsOffset(bytes)
            val isMp4 = bytes.size > 8 && String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp"
            val data = if (off > 0) bytes.copyOfRange(off, bytes.size) else bytes
            val type = if (off >= 0 && !isMp4) "video/mp2t" else r.ct
            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(data)
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { c.close() } catch (_: Throwable) {}
        }
    }
}

/**
 * Server HTTP nội bộ 127.0.0.1 (LRU 16 mục ~2MB) phục vụ file phụ đề .srt/.vtt/.ass UTF-8 đã giải nén từ ZIP/GZIP.
 */
private object SuperembedSubServer {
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
            worker.name = "Superembed-SubServer"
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
 * Bộ tìm & giải nén phụ đề song song cho Superembed (thuần OkHttp + ExecutorService):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (hỗ trợ keyless qua subdl.com + giải nén ZIP).
 * - Giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object SuperembedSubtitles {
    private const val SUBDL_API_KEY = ""
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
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

    private fun langRank(code: String): Int = when (normalizeLang(code)) {
        "vi" -> 0
        "en" -> 1
        else -> 2
    }

    private fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s == "vie" || s.contains("viet") -> "vi"
            s == "en" || s == "eng" || s.contains("english") -> "en"
            else -> s.take(2)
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
        val cleanImdb = imdbId?.takeIf { it.startsWith("tt") }
        ClipboardLogger.stage(
            "SUBS",
            "Tìm song song 2 VI + 1 EN (OpenSubs & SubDL) | imdb=$cleanImdb tmdb=$tmdbId title=$title S${season ?: "-"}E${episode ?: "-"}"
        )
        return listOf(
            pool.submit(Callable<List<SubCandidate>> {
                fromOpenSubtitlesQuota(clients, cleanImdb, tmdbId, title, season, episode, isTv, "vie", TARGET_OS_VI)
            }),
            pool.submit(Callable<List<SubCandidate>> {
                fromOpenSubtitlesQuota(clients, cleanImdb, tmdbId, title, season, episode, isTv, "eng", TARGET_OS_EN)
            }),
            pool.submit(Callable<List<SubCandidate>> {
                fromSubDLQuota(clients, cleanImdb, tmdbId, title, year, season, episode, isTv)
            })
        )
    }

    fun collectAndSort(futures: List<Future<List<SubCandidate>>>): List<SubCandidate> {
        val raw = ArrayList<SubCandidate>()
        val deadline = System.currentTimeMillis() + 9000L
        for (f in futures) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(250L)
            val part = runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
            if (part != null) raw.addAll(part)
        }
        val seen = HashSet<String>(raw.size * 2)
        val sorted = raw
            .filter { it.url.startsWith("http") && seen.add(it.url.substringBefore("#")) }
            .sortedWith(compareBy<SubCandidate>({ langRank(it.langCode) }, { -it.score }, { it.source }))

        val osVi = sorted.count { it.source == "OpenSubs" && it.langCode == "vi" }
        val osEn = sorted.count { it.source == "OpenSubs" && it.langCode == "en" }
        val sdVi = sorted.count { it.source == "SubDL" && it.langCode == "vi" }
        val sdEn = sorted.count { it.source == "SubDL" && it.langCode == "en" }
        ClipboardLogger.stage(
            "SUBS/RESULT",
            "Tổng ${sorted.size} phụ đề | OpenSubs: VI=$osVi EN=$osEn | SubDL: VI=$sdVi EN=$sdEn"
        )
        return sorted
    }

    private fun httpGetText(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): String? {
        for (client in clients) {
            val res = try {
                val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { r ->
                    if (!r.isSuccessful) null else r.body?.string()
                }
            } catch (_: Throwable) {
                null
            }
            if (!res.isNullOrBlank()) return res
        }
        return null
    }

    private fun httpGetBytes(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        for (client in clients) {
            val res = try {
                val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { r ->
                    if (!r.isSuccessful) return@use null
                    val ins = r.body?.byteStream() ?: return@use null
                    readBoundedBytes(ins, MAX_ARCHIVE_BYTES)
                }
            } catch (_: Throwable) {
                null
            }
            if (res != null && res.isNotEmpty()) return res
        }
        return null
    }

    private fun readBoundedBytes(ins: InputStream, limit: Int): ByteArray {
        val bos = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val n = ins.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            bos.write(buf, 0, n)
            total += n
        }
        return bos.toByteArray()
    }

    private fun decodeTextBytes(raw: ByteArray): String {
        if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            return String(raw, 3, raw.size - 3, Charsets.UTF_8)
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
        }
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return dec.decode(ByteBuffer.wrap(raw)).toString()
        } catch (_: Throwable) {
        }
        return try {
            String(raw, Charset.forName("windows-1258"))
        } catch (_: Throwable) {
            String(raw, Charsets.ISO_8859_1)
        }
    }

    private fun looksLikeSubtitle(text: String): Boolean {
        val t = text.trimStart()
        if (t.isEmpty()) return false
        if (t.startsWith("<html", true) || t.startsWith("<!doctype", true) || t.startsWith("{")) return false
        return t.contains("-->") || t.contains("[Script Info]", true) || t.startsWith("WEBVTT", true)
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
            return SuperembedSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                SuperembedSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản khác
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            ClipboardLogger.stage("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. Văn bản phụ đề thuần
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return SuperembedSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
                "$TMDB_BASE_URL/$kind/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids",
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
        if (!title.isNullOrBlank()) {
            val q = URLEncoder.encode(title.trim(), "UTF-8")
            val headers = mapOf("Authorization" to "Bearer $TMDB_TOKEN", "Accept" to "application/json")
            for (h in listOf("https://api.themoviedb.org/3", "https://api.tmdb.org/3")) {
                val txt = httpGetText(clients, "$h/search/$kind?query=$q&language=en-US", headers) ?: continue
                val foundId = runCatching {
                    JSONObject(txt).optJSONArray("results")?.optJSONObject(0)?.optLong("id", 0L)
                }.getOrNull()?.takeIf { it > 0 }?.toString() ?: continue
                return resolveMetaFromTmdb(clients, foundId, null, isTv)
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
                    .sortedByDescending { it.optString("SubDownloadsCnt").toIntOrNull() ?: 0 }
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
            val preferred = candidates.firstOrNull { isTv && it.contains("/tv/") }
                ?: candidates.firstOrNull { !isTv && !it.contains("/tv/") }
                ?: candidates.firstOrNull { it.contains("/$kindPath/") }
                ?: candidates.first()
            return preferred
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

private object ApiServices {
    fun getTmdbDetails(clients: List<OkHttpClient>, type: String, tmdbId: Int): JSONObject? {
        val urls = listOf(
            "$TMDB_BASE_URL/$type/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids",
            "https://api.themoviedb.org/3/$type/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids",
            "https://api.tmdb.org/3/$type/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids"
        )
        for (client in clients) {
            for (u in urls) {
                val obj = runCatching {
                    val req = Request.Builder().url(u).header("Accept", "application/json").build()
                    client.newCall(req).execute().use { r ->
                        if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null
                    }
                }.getOrNull()
                if (obj != null && (obj.has("title") || obj.has("name"))) return obj
            }
        }
        return null
    }
}

class SuperembedProvider : MainAPI() {
    override var mainUrl = BASE_URL
    override var name = "MultiEmbed"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$TMDB_BASE_URL/trending/all/day?api_key=$TMDB_API_KEY" to "Trending Today",
        "$TMDB_BASE_URL/movie/popular?api_key=$TMDB_API_KEY" to "Popular Movies",
        "$TMDB_BASE_URL/tv/popular?api_key=$TMDB_API_KEY" to "Popular TV Shows"
    )

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val fallbackUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
    @Volatile private var lastSolvedWebUa: String? = null
    private val imdbCache = ConcurrentHashMap<Int, String>()

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(SuperembedDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(SuperembedDns.dohFirst)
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
        listOf(primary, fallback)
    }

    private suspend fun pauseMs(ms: Long) = suspendCoroutine<Unit> { cont ->
        Handler(Looper.getMainLooper()).postDelayed({ cont.resume(Unit) }, ms)
    }

    private fun httpSync(url: String, headers: Map<String, String> = mapOf("User-Agent" to ua)): Triple<Int, String, String>? {
        for (client in httpClients) {
            for (altUa in listOf<String?>(null, fallbackUa)) {
                val res = runCatching {
                    val rb = Request.Builder().url(url)
                    headers.forEach { (k, v) ->
                        if (altUa != null && k.equals("User-Agent", true)) rb.header(k, altUa) else rb.header(k, v)
                    }
                    if (altUa != null && headers.keys.none { it.equals("User-Agent", true) }) {
                        rb.header("User-Agent", altUa)
                    }
                    client.newCall(rb.build()).execute().use { resp ->
                        Triple(resp.code, resp.request.url.toString(), resp.body?.string().orEmpty())
                    }
                }.getOrNull()
                if (res != null && res.first in 200..399) return res
                if (res == null || (res.first != 403 && res.first != 406)) break
            }
        }
        return null
    }

    private fun poster(path: String?, size: String = "w500"): String? {
        if (path.isNullOrEmpty() || path == "null") return null
        return "$IMG_PROXY${URLEncoder.encode("https://image.tmdb.org/t/p/$size$path", "UTF-8")}"
    }

    private fun safeToken(s: String): String = s.replace("|", " ").trim()

    private fun qualityFromHeight(height: Int?): Int = when {
        height == null -> Qualities.Unknown.value
        height >= 2000 -> Qualities.P2160.value
        height >= 1400 -> Qualities.P1440.value
        height >= 1000 -> Qualities.P1080.value
        height >= 680 -> Qualities.P720.value
        height >= 440 -> Qualities.P480.value
        height >= 320 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private fun isDubServer(name: String): Boolean =
        Regex("\\b(hindi|tamil|telugu|malayalam|kannada|bengali|punjabi|dub|dubbed)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)

    private fun absUrl(base: String, u: String): String =
        try { URI(base).resolve(u.replace("\\/", "/")).toString() } catch (_: Throwable) { u }

    private fun jsVar(html: String, name: String): JSONObject? {
        val i = html.indexOf("var $name")
        if (i < 0) return null
        val s = html.indexOf('{', i)
        if (s < 0) return null
        var d = 0; var str = false; var esc = false
        for (k in s until html.length) {
            val c = html[k]
            if (str) { if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') str = false }
            else when (c) {
                '"' -> str = true
                '{' -> d++
                '}' -> { d--; if (d == 0) return try { JSONObject(html.substring(s, k + 1)) } catch (_: Throwable) { null } }
            }
        }
        return null
    }

    private fun tmdbUrlWithFallback(primaryUrl: String): String? {
        val direct = httpSync(primaryUrl, mapOf("User-Agent" to ua, "Accept" to "application/json"))?.third
        if (!direct.isNullOrBlank() && direct.trimStart().startsWith("{")) return direct
        val fallback = primaryUrl.replace(TMDB_BASE_URL, "https://api.themoviedb.org/3")
        return httpSync(fallback, mapOf("User-Agent" to ua, "Accept" to "application/json"))?.third
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val response = tmdbUrlWithFallback("${request.data}&page=$page") ?: throw Exception("No response")
            val json = JSONObject(response)
            val results = json.optJSONArray("results") ?: throw Exception("No results")
            val home = ArrayList<SearchResponse>(results.length())
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val mediaType = item.optString("media_type", if (request.name.contains("TV")) "tv" else "movie")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val itemTitle = item.optString("title", item.optString("name"))
                val itemPoster = poster(item.optString("poster_path"))
                val resp = if (mediaType == "tv") {
                    newTvSeriesSearchResponse(itemTitle, "superembed:tv:$id", TvType.TvSeries) {
                        this.posterUrl = itemPoster
                    }
                } else {
                    newMovieSearchResponse(itemTitle, "superembed:movie:$id", TvType.Movie) {
                        this.posterUrl = itemPoster
                    }
                }
                home.add(resp)
            }
            newHomePageResponse(request.name, home, hasNext = page < json.optInt("total_pages", 1))
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val text = tmdbUrlWithFallback("$TMDB_BASE_URL/search/multi?api_key=$TMDB_API_KEY&query=$q") ?: return emptyList()
            val json = JSONObject(text)
            val results = json.optJSONArray("results") ?: return emptyList()
            val out = ArrayList<SearchResponse>(results.length())
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                val mediaType = item.optString("media_type")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val itemTitle = item.optString("title", item.optString("name"))
                val itemPoster = poster(item.optString("poster_path"))
                val resp = if (mediaType == "tv") {
                    newTvSeriesSearchResponse(itemTitle, "superembed:tv:$id", TvType.TvSeries) {
                        this.posterUrl = itemPoster
                    }
                } else {
                    newMovieSearchResponse(itemTitle, "superembed:movie:$id", TvType.Movie) {
                        this.posterUrl = itemPoster
                    }
                }
                out.add(resp)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseRef(url) ?: return null
        val json = ApiServices.getTmdbDetails(httpClients, ref.type, ref.id) ?: return null
        val title = json.optString("title", json.optString("name"))
        val description = json.optString("overview")
        val posterUrl = poster(json.optString("poster_path"))
        val year = json.optString("release_date", json.optString("first_air_date")).take(4).toIntOrNull()

        var imdbId = json.optString("imdb_id")
        if (imdbId.isEmpty()) imdbId = json.optJSONObject("external_ids")?.optString("imdb_id") ?: ""
        if (imdbId.startsWith("tt")) imdbCache[ref.id] = imdbId

        val canonical = "superembed:${ref.type}:${ref.id}"
        val cleanTitle = safeToken(title)
        if (ref.type == "tv") {
            val totalSeasons = json.optInt("number_of_seasons", 1).coerceIn(1, 30)
            val pool = Executors.newFixedThreadPool(3)
            val episodes = ArrayList<Episode>()
            try {
                val futures = (1..totalSeasons).map { s ->
                    s to pool.submit(Callable<JSONArray?> {
                        val txt = tmdbUrlWithFallback("$TMDB_BASE_URL/tv/${ref.id}/season/$s?api_key=$TMDB_API_KEY")
                            ?: return@Callable null
                        runCatching { JSONObject(txt).optJSONArray("episodes") }.getOrNull()
                    })
                }
                for ((s, f) in futures) {
                    val eps = runCatching { f.get(15, TimeUnit.SECONDS) }.getOrNull() ?: continue
                    for (e in 0 until eps.length()) {
                        val ep = eps.optJSONObject(e) ?: continue
                        val sn = ep.optInt("season_number", s)
                        val en = ep.optInt("episode_number", e + 1)
                        val epData = "superembed:tv:${ref.id}:$sn:$en|$imdbId|${year ?: 0}|$cleanTitle"
                        episodes.add(newEpisode(epData) {
                            this.name = ep.optString("name").ifBlank { "Episode $en" }
                            this.episode = en
                            this.season = sn
                            this.description = ep.optString("overview").ifBlank { null }
                            this.posterUrl = poster(ep.optString("still_path"), "w300")
                        })
                    }
                }
            } finally {
                pool.shutdownNow()
            }
            return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                this.posterUrl = posterUrl
                this.plot = description
                this.year = year
            }
        } else {
            val movieData = "superembed:movie:${ref.id}|$imdbId|${year ?: 0}|$cleanTitle"
            return newMovieLoadResponse(title, canonical, TvType.Movie, movieData) {
                this.posterUrl = posterUrl
                this.plot = description
                this.year = year
            }
        }
    }

    private val HOSTER_URL_REGEX = Regex(
        """(voe\.sx|voe\.bar|voe-unblock|streamwish|wishfast|swishsrv|embedwish|hlswish|fastwish|filemoon|moonplayer|mixdrop|m1xdrop|streamtape|dood\.|ds2play|d000d|vidhide|upstream|lulustream|supervideo|dropload|uqload|mp4upload|streamlare|playvideo\.php)""",
        RegexOption.IGNORE_CASE
    )

    private fun isRealStreamUrl(rawUrl: String): Boolean {
        val u = rawUrl.trim()
        if (!u.startsWith("http")) return false
        val path = runCatching { Uri.parse(u).path.orEmpty() }.getOrDefault("").lowercase()
        val ext = path.substringAfterLast('.', "")
        val lower = u.lowercase()
        if (ext in setOf("ts", "m4s", "aac", "key", "vtt", "srt", "ass", "png", "jpg", "jpeg", "webp", "css", "js")) {
            return false
        }
        return ext == "m3u8" ||
            ext == "mp4" ||
            ext == "mpd" ||
            lower.contains(".m3u8?") ||
            lower.contains("master.txt") ||
            lower.contains("playlist.txt") ||
            lower.contains("/hls/") ||
            lower.contains("mime=video/")
    }

    private fun isTurnstileHtml(html: String): Boolean =
        html.contains("Just a moment", true) ||
            html.contains("challenges.cloudflare.com", true) ||
            html.contains("cf-turnstile", true)

    private fun resolveSuperembedEndpoints(
        isMovie: Boolean,
        tmdbId: String,
        imdbId: String?,
        season: Int?,
        episode: Int?
    ): List<String> {
        val out = LinkedHashSet<String>()
        val isTmdb = if (tmdbId.isNotBlank() && tmdbId.all { it.isDigit() }) "1" else "0"
        val primaryId = tmdbId.ifBlank { imdbId.orEmpty() }
        if (primaryId.isBlank()) return emptyList()

        val seQuery = if (isMovie) {
            "video_id=$primaryId&tmdb=$isTmdb&player_sources_toggle_type=2"
        } else {
            "video_id=$primaryId&tmdb=$isTmdb&season=${season ?: 1}&episode=${episode ?: 1}&player_sources_toggle_type=2"
        }

        // Endpoint chính thức từ se_player.php của Superembed.stream -> trả thẳng https://streamingnow.mov/?play=...
        for (apiUrl in listOf(
            "https://getsuperembed.link/?$seQuery",
            "https://getsuperembed.link/?$seQuery&preferred_server=29"
        )) {
            val res = httpSync(
                apiUrl,
                mapOf("User-Agent" to ua, "Referer" to "https://superembed.stream/")
            )
            if (res != null) {
                val finalU = res.second
                val body = res.third.replace("\\/", "/")
                if (finalU.contains("streamingnow.mov", true) || finalU.contains("multiembed.mov", true)) {
                    out.add(finalU)
                }
                Regex("""https?://[^"'\s<>]*(?:streamingnow|multiembed)\.mov/[^"'\s<>]+""", RegexOption.IGNORE_CASE)
                    .findAll(body)
                    .forEach { out.add(it.groupValues[0].replace("&amp;", "&")) }
            }
        }

        if (isMovie) {
            out.add("$BASE_URL/directstream.php?video_id=$primaryId&tmdb=$isTmdb")
            out.add("$BASE_URL/?video_id=$primaryId&tmdb=$isTmdb")
        } else {
            val s = season ?: 1
            val e = episode ?: 1
            out.add("$BASE_URL/directstream.php?video_id=$primaryId&tmdb=$isTmdb&s=$s&e=$e")
            out.add("$BASE_URL/?video_id=$primaryId&tmdb=$isTmdb&s=$s&e=$e")
        }
        return out.toList()
    }

    private fun buildCookieFor(url: String, referer: String): String {
        val cm = runCatching { CookieManager.getInstance() }.getOrNull() ?: return ""
        val parts = listOf(
            cm.getCookie(url).orEmpty(),
            cm.getCookie(referer).orEmpty(),
            cm.getCookie("https://streamingnow.mov/").orEmpty(),
            cm.getCookie("$BASE_URL/").orEmpty()
        )
        return parts.flatMap { it.split(";") }
            .map { it.trim() }
            .filter { it.contains("=") }
            .distinct()
            .joinToString("; ")
    }

    private fun parseSuperembedPageHtml(
        pageUrl: String,
        html: String,
        cookie: String,
        webSubs: MutableList<Pair<String, String>>,
        streamsOut: MutableList<SniffCapture>,
        hostersOut: MutableList<HosterCapture>,
        effUa: String = ua
    ) {
        val clean = html.replace("\\/", "/")
        val origin = Regex("""^https?://[^/]+""").find(pageUrl)?.value ?: "https://streamingnow.mov"
        val hdr = LinkedHashMap<String, String>().apply {
            put("User-Agent", effUa)
            put("Referer", pageUrl)
            put("Origin", origin)
            if (cookie.isNotBlank()) put("Cookie", cookie)
        }

        Regex("""<(?:track|source)[^>]+src=["']([^"']+\.(?:vtt|srt|ass)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean)
            .forEach { m ->
                val subU = absUrl(pageUrl, m.groupValues[1].replace("&amp;", "&"))
                synchronized(webSubs) { webSubs.add("Superembed Sub" to subU) }
            }

        Regex("""["'](https?://[^"'\s<>]+\.(?:m3u8|mp4|mpd)(?:\?[^"'\s<>]*)?)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean)
            .forEach { m ->
                val sUrl = m.groupValues[1].replace("&amp;", "&")
                if (isRealStreamUrl(sUrl) && !AD_DOMAINS.any { sUrl.contains(it, true) }) {
                    streamsOut.add(SniffCapture(sUrl, hdr, pageUrl, "Superembed"))
                }
            }

        Regex("""(?:src|data-url|data-src|href)=["'](https?://[^"'\s<>]+)["']""", RegexOption.IGNORE_CASE)
            .findAll(clean)
            .forEach { m ->
                val u = m.groupValues[1].replace("&amp;", "&")
                if (!AD_DOMAINS.any { u.contains(it, true) } && HOSTER_URL_REGEX.containsMatchIn(u)) {
                    val hostLabel = Regex("""^https?://([^/]+)""").find(u)?.groupValues?.get(1)?.substringBefore(".") ?: "Server"
                    hostersOut.add(HosterCapture(u, pageUrl, hostLabel))
                }
            }
    }

    private fun tryHttpSuperembedExtraction(
        endpoints: List<String>,
        probePool: ExecutorService,
        webSubs: MutableList<Pair<String, String>>
    ): SniffResult {
        val streams = Collections.synchronizedList(ArrayList<SniffCapture>())
        val hosters = Collections.synchronizedList(ArrayList<HosterCapture>())

        for (ep in endpoints.take(3)) {
            val ck = buildCookieFor(ep, "https://streamingnow.mov/")
            val activeUa = if (ck.isNotBlank()) (lastSolvedWebUa ?: ua) else ua
            val hdrs = LinkedHashMap<String, String>().apply {
                put("User-Agent", activeUa)
                put("Referer", "https://getsuperembed.link/")
                if (ck.isNotBlank()) put("Cookie", ck)
            }
            val res = httpSync(ep, hdrs) ?: continue
            val finalUrl = res.second
            val body = res.third
            if (isTurnstileHtml(body)) {
                ClipboardLogger.stage("HTTP/CF", "$finalUrl yêu cầu Turnstile -> chuyển WebView nhẹ")
                continue
            }
            parseSuperembedPageHtml(finalUrl, body, ck, webSubs, streams, hosters, activeUa)

            // Nếu streamingnow.mov trả danh sách server data-hash / data-id / playvideo -> dò song song tối đa 6 server
            val serverUrls = LinkedHashSet<String>()
            val baseOrigin = Regex("""^https?://[^/]+""").find(finalUrl)?.value ?: "https://streamingnow.mov"
            Regex("""data-(?:id|hash)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(body)
                .forEach { m ->
                    val token = m.groupValues[1].trim()
                    if (token.isNotBlank() && token.length >= 4) {
                        serverUrls.add("$baseOrigin/playvideo.php?video_id=${URLEncoder.encode(token, "UTF-8")}")
                    }
                }
            if (serverUrls.isNotEmpty()) {
                val futs = serverUrls.take(6).map { svUrl ->
                    probePool.submit(Callable<Unit> {
                        val svCk = buildCookieFor(svUrl, finalUrl)
                        val svRes = httpSync(
                            svUrl,
                            LinkedHashMap<String, String>().apply {
                                put("User-Agent", ua)
                                put("Referer", finalUrl)
                                if (svCk.isNotBlank()) put("Cookie", svCk)
                            }
                        ) ?: return@Callable
                        if (!isTurnstileHtml(svRes.third)) {
                            parseSuperembedPageHtml(svRes.second, svRes.third, svCk, webSubs, streams, hosters)
                        }
                    })
                }
                val deadline = System.currentTimeMillis() + 8_000L
                for (f in futs) {
                    val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(200L)
                    runCatching { f.get(rem, TimeUnit.MILLISECONDS) }
                }
            }
            if (streams.isNotEmpty() || hosters.isNotEmpty()) break
        }

        val uniqStreams = streams.distinctBy { it.url }
        val uniqHosters = hosters.distinctBy { it.url }
        ClipboardLogger.stage("HTTP/SUPEREMBED", "bắt được ${uniqStreams.size} stream + ${uniqHosters.size} hoster trực tiếp từ server Superembed")
        return SniffResult(uniqStreams, uniqHosters)
    }

    /**
     * WebView Sniffer tối ưu cho CloudStream trên TV & Điện thoại (server Superembed: getsuperembed.link -> streamingnow.mov):
     * - Khung WebView tính theo dp (tối thiểu 640x360px, tới 420x280dp) + useWideViewPort/loadWithOverviewMode để Turnstile (300dp) không bao giờ bị cắt viền gây "Thất bại".
     * - GIỮ NGUYÊN User-Agent gốc của Android WebView (khớp Sec-CH-UA / navigator.platform).
     * - TUYỆT ĐỐI KHÔNG bật blockNetworkImage hay hook fetch/XHR cho tới khi phát hiện DOM player thật (hasPlayerDom) và hết Turnstile ("that you are not a robot").
     * - Bọc WebView + con trỏ ➕ trong wvBox căn giữa, hỗ trợ chạm trực tiếp, phím Back, nút Tải lại & Đóng, tự lưu cf_clearance dùng lại.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffSuperembedWebView(
        pageUrl: String,
        webSubs: MutableList<Pair<String, String>>
    ): SniffResult = suspendCoroutine { cont ->
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            val ctx: Context? = CommonActivity.activity
            if (ctx == null) {
                ClipboardLogger.stage("WEBVIEW/ERR", "CommonActivity.activity == null")
                cont.resume(SniffResult(emptyList(), emptyList()))
                return@post
            }

            try {
                val dm = ctx.resources.displayMetrics
                val w = maxOf(640, (420 * dm.density).toInt()).coerceAtMost((dm.widthPixels * 0.92f).toInt())
                val h = maxOf(360, (280 * dm.density).toInt()).coerceAtMost((dm.heightPixels * 0.78f).toInt())
                ClipboardLogger.stage("WEBVIEW/START", "Mở WebView ${w}x${h} xác thực Superembed: ${pageUrl.take(120)}")
                val finished = AtomicBoolean(false)
                val turnstilePassed = AtomicBoolean(false)
                val container = FrameLayout(ctx).apply {
                    setBackgroundColor(Color.argb(175, 0, 0, 0))
                    isClickable = true
                    isFocusable = false
                }
                val wvBox = FrameLayout(ctx).apply {
                    setBackgroundColor(Color.BLACK)
                    isClickable = false
                    isFocusable = false
                }
                val wv = WebView(ctx).apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                val statusBanner = TextView(ctx).apply {
                    text = "Superembed · Đang tải Cloudflare Turnstile..."
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
                val retryBtn = TextView(ctx).apply {
                    text = " ↻ Tải lại "
                    setTextColor(Color.parseColor("#93C5FD"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(16, 4, 16, 4)
                    isClickable = true
                }
                val closeBtn = TextView(ctx).apply {
                    text = " ✕ Đóng "
                    setTextColor(Color.parseColor("#FCA5A5"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(12, 4, 8, 4)
                    isClickable = true
                }
                val topBar = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundColor(Color.argb(225, 15, 23, 42))
                    setPadding(24, 10, 18, 10)
                    addView(statusBanner)
                    addView(retryBtn)
                    addView(closeBtn)
                }
                val tvCursor = TextView(ctx).apply {
                    text = "➕"
                    setTextColor(Color.RED)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                    visibility = View.GONE
                    isClickable = false
                    isFocusable = false
                }
                var cursorX = w * 0.24f
                var cursorY = h * 0.50f
                val popups = Collections.synchronizedList(ArrayList<WebView>())
                val originalOrientation = ctx.resources.configuration.orientation
                var currentPageUrl = pageUrl
                var retryCount = 0
                var cfFailRetried = false
                var cfLogged = false
                var hosterCloseScheduled = false
                val capturedStreams = Collections.synchronizedList(ArrayList<SniffCapture>())
                val capturedHosters = Collections.synchronizedList(ArrayList<HosterCapture>())

                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                runCatching { cm.setAcceptThirdPartyCookies(wv, true) }

                // Giữ User-Agent nguyên bản của Android WebView để Sec-CH-UA / navigator.platform khớp 100% với Turnstile
                val nativeWebUa = wv.settings.userAgentString?.takeIf { it.isNotBlank() } ?: ua

                fun updateCursorPos() {
                    tvCursor.x = cursorX.coerceIn(12f, (w - 40).toFloat())
                    tvCursor.y = cursorY.coerceIn(12f, (h - 40).toFloat())
                }

                fun injectPlayerHooks(targetView: WebView?) {
                    if (!turnstilePassed.get()) return
                    val jsHook = """
                        (function() {
                            try {
                                if (window.__csHooked) return;
                                window.__csHooked = true;
                                var streamRe = /\.(m3u8|mp4|mpd)(\?|$)|master\.txt|playlist\.txt|\/hls\//i;
                                var subRe = /\.(vtt|srt|ass)(\?|$)/i;
                                function emitUrl(u) {
                                    if (!u || typeof u !== 'string' || u.indexOf('http') !== 0) return;
                                    if (streamRe.test(u) && !/\.(ts|m4s|aac|key)(\?|$)/i.test(u)) console.log("HOOK_VIDEO_URL:" + u);
                                    else if (subRe.test(u)) console.log("HOOK_SUB_URL:" + u);
                                }
                                var origFetch = window.fetch;
                                if (origFetch) {
                                    window.fetch = function(input) {
                                        try { emitUrl((typeof input === 'string') ? input : (input && input.url)); } catch(e) {}
                                        return origFetch.apply(this, arguments);
                                    };
                                }
                                var origOpen = XMLHttpRequest.prototype.open;
                                XMLHttpRequest.prototype.open = function(m, u) {
                                    try { emitUrl(u); } catch(e) {}
                                    return origOpen.apply(this, arguments);
                                };
                                try {
                                    var desc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
                                    if (desc && desc.set) {
                                        Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                                            set: function(val) { emitUrl(val); return desc.set.call(this, val); },
                                            get: desc.get
                                        });
                                    }
                                } catch(e) {}
                            } catch(e) {}
                        })();
                    """.trimIndent()
                    runCatching { targetView?.evaluateJavascript(jsHook, null) }
                }

                fun cleanup() {
                    if (!finished.compareAndSet(false, true)) return
                    handler.removeCallbacksAndMessages(null)
                    try {
                        runCatching { CookieManager.getInstance().flush() }
                        popups.toList().forEach { p ->
                            runCatching {
                                p.stopLoading()
                                p.loadUrl("about:blank")
                                p.removeAllViews()
                                p.destroy()
                            }
                        }
                        popups.clear()
                        container.visibility = View.GONE
                        wv.stopLoading()
                        wv.loadUrl("about:blank")
                        wv.clearHistory()
                        wv.removeAllViews()
                        wv.destroy()
                        (container.parent as? ViewGroup)?.removeView(container)
                        val root = CommonActivity.activity?.window?.decorView as? ViewGroup
                        root?.removeView(container)
                        if (ctx.resources.configuration.orientation != originalOrientation) {
                            CommonActivity.activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    } catch (_: Throwable) {
                    }
                    val outStreams = synchronized(capturedStreams) { capturedStreams.distinctBy { it.url } }
                    val outHosters = synchronized(capturedHosters) { capturedHosters.distinctBy { it.url } }
                    ClipboardLogger.stage("WEBVIEW/END", "Đóng WebView | streams=${outStreams.size} hosters=${outHosters.size}")
                    cont.resume(SniffResult(outStreams, outHosters))
                }

                closeBtn.setOnClickListener { cleanup() }
                retryBtn.setOnClickListener {
                    if (!finished.get()) {
                        turnstilePassed.set(false)
                        wv.settings.blockNetworkImage = false
                        wv.settings.loadsImagesAutomatically = true
                        statusBanner.text = "Superembed · Đang tải lại trang xác thực..."
                        runCatching { wv.clearCache(false) }
                        wv.loadUrl(pageUrl)
                    }
                }

                fun captureStream(url: String, requestHeaders: Map<String, String>) {
                    if (finished.get()) return
                    val clean = url.trim()
                    if (!isRealStreamUrl(clean)) return
                    if (AD_DOMAINS.any { clean.contains(it, ignoreCase = true) }) return

                    val streamHostOrigin = Regex("^https?://[^/]+").find(currentPageUrl)?.value ?: "https://streamingnow.mov"
                    val frameRef = requestHeaders["Referer"] ?: requestHeaders["referer"] ?: "$streamHostOrigin/"
                    val frameOrigin = Regex("^https?://[^/]+").find(frameRef)?.value ?: streamHostOrigin
                    val mergedCookie = buildCookieFor(clean, frameRef)
                    lastSolvedWebUa = nativeWebUa

                    val hdrMap = LinkedHashMap<String, String>()
                    requestHeaders.forEach { (k, v) -> hdrMap[k] = v }
                    hdrMap["User-Agent"] = nativeWebUa
                    hdrMap["Referer"] = frameRef
                    hdrMap["Origin"] = frameOrigin
                    if (mergedCookie.isNotEmpty()) hdrMap["Cookie"] = mergedCookie

                    val alreadyHave = synchronized(capturedStreams) {
                        val dup = capturedStreams.any { it.url == clean }
                        if (!dup) {
                            val label = Regex("^https?://([^/]+)").find(frameOrigin)?.groupValues?.get(1)?.substringBefore(".") ?: "Superembed"
                            capturedStreams.add(SniffCapture(clean, hdrMap, frameRef, label))
                        }
                        dup
                    }
                    if (!alreadyHave) {
                        ClipboardLogger.stage("Sniff/STREAM", "Chuyển về CloudStream: ${clean.take(120)} (ref=$frameRef)")
                        handler.postDelayed({ cleanup() }, 250L)
                    }
                }

                fun captureHoster(url: String, requestHeaders: Map<String, String>) {
                    if (finished.get()) return
                    val clean = url.trim()
                    if (!clean.startsWith("http")) return
                    if (AD_DOMAINS.any { clean.contains(it, true) }) return
                    if (!HOSTER_URL_REGEX.containsMatchIn(clean)) return
                    if (JUNK_ASSET_REGEX.containsMatchIn(clean)) return

                    val frameRef = requestHeaders["Referer"] ?: requestHeaders["referer"] ?: currentPageUrl
                    val hostLabel = Regex("^https?://([^/]+)").find(clean)?.groupValues?.get(1)?.substringBefore(".") ?: "Hoster"
                    val added = synchronized(capturedHosters) {
                        if (capturedHosters.none { it.url == clean }) {
                            capturedHosters.add(HosterCapture(clean, frameRef, hostLabel))
                            true
                        } else false
                    }
                    if (added) {
                        lastSolvedWebUa = nativeWebUa
                        ClipboardLogger.stage("Sniff/HOSTER", "Bắt được embed $hostLabel -> giao loadExtractor: ${clean.take(100)}")
                        if (!hosterCloseScheduled) {
                            hosterCloseScheduled = true
                            handler.postDelayed({
                                if (!finished.get() && (capturedStreams.isNotEmpty() || capturedHosters.isNotEmpty())) {
                                    cleanup()
                                }
                            }, 3_500L)
                        }
                    }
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
                    // Bắt buộc để tải ảnh/CSS trong lúc xác thực Cloudflare Turnstile; chỉ bật blockNetworkImage = true sau khi vào player thật
                    blockNetworkImage = false
                    loadsImagesAutomatically = true
                }
                wv.setInitialScale(0)

                wv.setOnKeyListener { _, keyCode, event ->
                    if (event?.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    if (keyCode == KeyEvent.KEYCODE_BACK) {
                        cleanup()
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
                        // Không tạo popup giả trong khi đang xác thực Cloudflare Turnstile
                        if (!turnstilePassed.get() || finished.get() || popups.size >= 2) return false
                        val popup = WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.blockNetworkImage = true
                            settings.loadsImagesAutomatically = false
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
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
                            msg.startsWith("HOOK_VIDEO_URL:") -> captureStream(msg.removePrefix("HOOK_VIDEO_URL:").trim(), emptyMap())
                            msg.startsWith("HOOK_HOSTER_URL:") -> captureHoster(msg.removePrefix("HOOK_HOSTER_URL:").trim(), emptyMap())
                            msg.startsWith("HOOK_SUB_URL:") -> {
                                val subUrl = msg.removePrefix("HOOK_SUB_URL:").trim()
                                if (subUrl.startsWith("http")) synchronized(webSubs) { webSubs.add("Superembed WebSub" to subUrl) }
                            }
                            msg == "TURNSTILE_DETECTED" -> {
                                handler.post {
                                    if (turnstilePassed.compareAndSet(true, false)) {
                                        wv.settings.blockNetworkImage = false
                                        wv.settings.loadsImagesAutomatically = true
                                    }
                                    if (!cfLogged) {
                                        cfLogged = true
                                        ClipboardLogger.stage("WEBVIEW/CF", "Đang hiện thử thách Cloudflare Turnstile — chờ tự vượt hoặc chạm ô xác minh")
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
                                    wv.settings.blockNetworkImage = false
                                    wv.settings.loadsImagesAutomatically = true
                                    ClipboardLogger.stage("WEBVIEW/CF_FAIL", "Turnstile báo Failure -> tải lại trang sạch")
                                    if (!cfFailRetried && !finished.get()) {
                                        cfFailRetried = true
                                        statusBanner.text = "Turnstile báo lỗi — đang thử tải lại 1 lần..."
                                        handler.postDelayed({
                                            if (!finished.get()) {
                                                runCatching { wv.clearCache(false) }
                                                wv.loadUrl(pageUrl)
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
                                        wv.settings.blockNetworkImage = true
                                        injectPlayerHooks(wv)
                                        ClipboardLogger.stage("WEBVIEW/CF_OK", "Đã vào player Superembed! Đang bắt stream/hoster...")
                                    }
                                    statusBanner.text = "Đã qua Cloudflare — đang dò link phát Superembed..."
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
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (url != null) currentPageUrl = url
                        if (url != null && url.contains("challenges.cloudflare.com", true)) return
                        if (turnstilePassed.get()) injectPlayerHooks(view)
                    }

                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        // Không bao giờ can thiệp/chặn tài nguyên của Cloudflare hoặc bất kỳ tài nguyên nào khi Turnstile chưa vượt qua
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
                        if (Regex("""\.(vtt|srt|ass)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                            synchronized(webSubs) { webSubs.add("Superembed WebSub" to u) }
                            return null
                        }
                        val reqHdrs = request?.requestHeaders ?: emptyMap()
                        if (isRealStreamUrl(u) && !u.contains("/embed/iframe_player/")) {
                            handler.post { captureStream(u, reqHdrs) }
                            return null
                        }
                        if (HOSTER_URL_REGEX.containsMatchIn(u)) {
                            handler.post { captureHoster(u, reqHdrs) }
                            return null
                        }
                        if (!turnstilePassed.get()) return null
                        if (AD_DOMAINS.any { u.contains(it, ignoreCase = true) }) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        if (JUNK_ASSET_REGEX.containsMatchIn(u) && !u.contains(".m3u8", true)) {
                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val u = request?.url?.toString() ?: return false
                        if (AD_DOMAINS.any { u.contains(it, ignoreCase = true) }) return true
                        return !u.startsWith("http")
                    }

                    override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                        if (request?.isForMainFrame == true && retryCount < 2) {
                            val desc = error?.description?.toString().orEmpty()
                            if (desc.contains("QUIC", true) || error?.errorCode == -1 || error?.errorCode == -6) {
                                retryCount++
                                handler.postDelayed({ if (!finished.get()) wv.loadUrl(pageUrl) }, 1200L)
                            }
                        }
                    }
                }

                wvBox.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                wvBox.addView(tvCursor, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                container.addView(wvBox, FrameLayout.LayoutParams(w, h, Gravity.CENTER))
                container.addView(topBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                    topMargin = 20
                })
                CommonActivity.activity?.addContentView(
                    container,
                    ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                )
                wv.requestFocus()

                val brokenCsv = BROKEN_SERVERS.joinToString(",") { it.lowercase() }
                val autoStep = object : Runnable {
                    override fun run() {
                        if (finished.get() || capturedStreams.isNotEmpty()) return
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
                                "var hasPlayerDom=!!document.querySelector('ul.sources-list,.sources-list,#bigPlay,video,.jw-video,[data-hash],[data-id],iframe:not([src*=\"challenges.cloudflare.com\"])');" +
                                "if(u.indexOf('http')!==0||ready!=='complete'||!hasPlayerDom){return;}" +
                                "console.log('TURNSTILE_CLEARED');" +
                                "function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                                "if(!window.__triedServers)window.__triedServers={};" +
                                "var now=Date.now();" +
                                "var broken='$brokenCsv'.split(',');" +
                                "var prio=['vip','voe','streamwish','filemoon','gdrive','vidhide','mixdrop','streamtape','dood','upstream','lulustream'];" +
                                "var items=document.querySelectorAll('ul.sources-list li, .sources-list li');" +
                                "var activeTooLong=!window.__lastPickTs || (now-window.__lastPickTs>11000);" +
                                "if(items.length>0 && activeTooLong){" +
                                "  var picked=null;" +
                                "  for(var p=0;p<prio.length&&!picked;p++){" +
                                "    for(var i=0;i<items.length;i++){" +
                                "      var tx=(items[i].innerText||'').toLowerCase();" +
                                "      var isBroken=broken.some(function(b){return b&&tx.indexOf(b)>=0;});" +
                                "      if(isBroken)continue;" +
                                "      if(tx.indexOf(prio[p])>=0 && !window.__triedServers['i_'+i]){picked={el:items[i],idx:i};break;}" +
                                "    }" +
                                "  }" +
                                "  if(!picked){" +
                                "    for(var i=0;i<items.length;i++){" +
                                "      var tx=(items[i].innerText||'').toLowerCase();" +
                                "      var isBroken=broken.some(function(b){return b&&tx.indexOf(b)>=0;});" +
                                "      if(!isBroken && !window.__triedServers['i_'+i]){picked={el:items[i],idx:i};break;}" +
                                "    }" +
                                "  }" +
                                "  if(picked){window.__triedServers['i_'+picked.idx]=now;window.__lastPickTs=now;fire(picked.el);}" +
                                "}" +
                                "fire(document.getElementById('bigPlay'));" +
                                "fire(document.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,.plyr__control--overlaid,.vjs-big-play-button,button[class*=\"play\"]'));" +
                                "var ifs=document.querySelectorAll('iframe');for(var j=0;j<ifs.length;j++){var sr=ifs[j].src||'';if(sr.indexOf('http')===0)console.log('HOOK_HOSTER_URL:'+sr);}" +
                                "var trs=document.querySelectorAll('track');for(var k=0;k<trs.length;k++){var ts=trs[k].src||'';if(ts.indexOf('http')===0)console.log('HOOK_SUB_URL:'+ts);}" +
                                "var v=document.querySelector('video');if(v){v.muted=true;var u=v.currentSrc||v.src;if(u&&u.indexOf('http')===0)console.log('HOOK_VIDEO_URL:'+u);var p=v.play();if(p&&p.catch)p.catch(function(){});}" +
                                "})()",
                                null
                            )
                        }
                        handler.postDelayed(this, 1800L)
                    }
                }
                handler.postDelayed(autoStep, 1800L)
                handler.postDelayed({ cleanup() }, 90_000L)
                wv.loadUrl(pageUrl)
            } catch (e: Throwable) {
                ClipboardLogger.error("WEBVIEW", "Init WebView failed", e)
                cont.resume(SniffResult(emptyList(), emptyList()))
            }
        }
    }

    private suspend fun emitDirectStream(
        st: SniffCapture,
        proxyOk: Boolean,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        if (!seen.add(st.url)) return 0
        var count = 0
        val isM3u8 = st.url.contains(".m3u8", true) ||
            st.url.contains("master.txt", true) ||
            st.url.contains("playlist.txt", true) ||
            st.url.contains("/hls/", true)
        if (isM3u8 && proxyOk) {
            val hk = SuperembedLocalProxy.registerHeaders(st.headers)
            val txt = httpSync(st.url, st.headers)?.third.orEmpty()
            val hasAudio = txt.contains("#EXT-X-MEDIA:TYPE=AUDIO")
            val maxHeight = Regex("""RESOLUTION=\d+x(\d+)""")
                .findAll(txt)
                .mapNotNull { it.groupValues[1].toIntOrNull() }
                .maxOrNull()

            val autoUrl = SuperembedLocalProxy.wrap(st.url, true, st.referer, hk)
            count++
            callback(
                newExtractorLink(this.name, "Superembed (${st.sourceLabel}) Auto ${maxHeight?.let { "${it}p" } ?: ""}".trim(), autoUrl, ExtractorLinkType.M3U8) {
                    this.referer = ""
                    this.quality = qualityFromHeight(maxHeight)
                    this.headers = emptyMap()
                }
            )
            if (!hasAudio && txt.contains("#EXT-X-STREAM-INF")) {
                val lines = txt.lines()
                var variants = 0
                for (i in lines.indices) {
                    if (variants >= 4) break
                    if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
                    val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                    val proxied = SuperembedLocalProxy.wrap(absUrl(st.url, uri), true, st.referer, hk)
                    count++
                    variants++
                    callback(
                        newExtractorLink(this.name, "Superembed (${st.sourceLabel}) ${height?.let { "${it}p" } ?: "HD"}".trim(), proxied, ExtractorLinkType.M3U8) {
                            this.referer = ""
                            this.quality = qualityFromHeight(height)
                            this.headers = emptyMap()
                        }
                    )
                }
            }
        } else if (isM3u8) {
            val variants = runCatching {
                M3u8Helper.generateM3u8(
                    source = "${this.name} [${st.sourceLabel}]",
                    streamUrl = st.url,
                    referer = st.referer,
                    headers = st.headers
                )
            }.getOrDefault(emptyList())
            if (variants.isNotEmpty()) {
                for (v in variants.take(5)) {
                    count++
                    callback(v)
                }
            } else {
                count++
                callback(newExtractorLink(this.name, "Superembed (${st.sourceLabel})", st.url, ExtractorLinkType.M3U8) {
                    this.referer = st.referer
                    this.quality = Qualities.P1080.value
                    this.headers = st.headers
                })
            }
        } else {
            count++
            callback(newExtractorLink(this.name, "Superembed (${st.sourceLabel})", st.url, ExtractorLinkType.VIDEO) {
                this.referer = st.referer
                this.quality = Qualities.Unknown.value
                this.headers = st.headers
            })
        }
        return count
    }

    private fun emitOrderedSubtitles(
        webSubs: List<Pair<String, String>>,
        extSubs: List<SuperembedSubtitles.SubCandidate>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        val safeWeb = synchronized(webSubs) { webSubs.toList() }
        val webVi = safeWeb.filter { SuperembedSubtitles.isVietnameseLabel(it.first) }
        val webOther = safeWeb.filter { !SuperembedSubtitles.isVietnameseLabel(it.first) }
        val extVi = extSubs.filter { it.langCode == "vi" }
        val extEn = extSubs.filter { it.langCode != "vi" }

        for ((label, subUrl) in webVi) {
            if (seen.add(subUrl)) runCatching { subtitleCallback(SubtitleFile(label, subUrl)) }
        }
        for (sub in extVi) {
            if (seen.add(sub.url)) runCatching { subtitleCallback(SubtitleFile(sub.label, sub.url)) }
        }
        for ((label, subUrl) in webOther) {
            if (seen.add(subUrl)) runCatching { subtitleCallback(SubtitleFile(label, subUrl)) }
        }
        for (sub in extEn) {
            if (seen.add(sub.url)) runCatching { subtitleCallback(SubtitleFile(sub.label, sub.url)) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset("Superembed loadLinks: $data")
        val subPool = Executors.newFixedThreadPool(3)
        val probePool = Executors.newFixedThreadPool(3)
        return try {
            val ref = parseRef(data) ?: return false
            val isMovie = ref.type == "movie"
            val tmdbStr = ref.id.toString()
            if (!isMovie && (ref.season == null || ref.episode == null)) return false

            var imdbId = ref.imdbId ?: imdbCache[ref.id]
            var metaTitle = ref.title
            var metaYear = ref.year
            if (imdbId.isNullOrBlank() || metaTitle.isNullOrBlank()) {
                val resolved = SuperembedSubtitles.resolveMetaFromTmdb(httpClients, tmdbStr, metaTitle, !isMovie)
                if (imdbId.isNullOrBlank()) imdbId = resolved.first
                if (metaTitle.isNullOrBlank()) metaTitle = resolved.second
                if (metaYear == null) metaYear = resolved.third
                if (!imdbId.isNullOrBlank()) imdbCache[ref.id] = imdbId
            }

            // 1. Khởi chạy tìm phụ đề song song (2 VI + 1 EN OpenSubtitles & 2 VI + 1 EN SubDL)
            val subFutures = SuperembedSubtitles.submitAll(
                subPool, httpClients, imdbId, tmdbStr, metaTitle, metaYear, ref.season, ref.episode, !isMovie
            )

            // 2. Khởi động SuperembedLocalProxy (127.0.0.1) để mọi stream chạy native trong ExoPlayer CloudStream
            SuperembedLocalProxy.clients = httpClients
            SuperembedLocalProxy.ua = ua
            SuperembedLocalProxy.defaultReferer = "https://streamingnow.mov/"
            val proxyOk = runCatching {
                httpSync("http://127.0.0.1:${SuperembedLocalProxy.port()}/ping")?.third?.trim() == "ok"
            }.getOrDefault(false)

            val webSubs = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            val seenStreams = HashSet<String>()
            val seenHosters = HashSet<String>()
            var emitted = 0

            // 3. Lấy endpoint chính thức từ chính Superembed (getsuperembed.link -> streamingnow.mov & multiembed.mov)
            val endpoints = resolveSuperembedEndpoints(isMovie, tmdbStr, imdbId, ref.season, ref.episode)
            val httpResult = tryHttpSuperembedExtraction(endpoints, probePool, webSubs)

            for (st in httpResult.streams) {
                emitted += emitDirectStream(st, proxyOk, seenStreams, callback)
            }
            for (hc in httpResult.hosters) {
                if (!seenHosters.add(hc.url)) continue
                runCatching {
                    loadExtractor(hc.url, hc.referer, { sub ->
                        synchronized(webSubs) { webSubs.add(sub.lang to sub.url) }
                    }) { link ->
                        emitted++
                        callback(link)
                    }
                }
            }

            // 4. Nếu Turnstile chặn bước HTTP: chạy WebView 640x360 giữ cookie cf_clearance & bắt thẳng link/hoster của Superembed về CloudStream
            if (emitted == 0) {
                val targetWebUrl = endpoints.firstOrNull() ?: if (isMovie) {
                    "$BASE_URL/?video_id=$tmdbStr&tmdb=1"
                } else {
                    "$BASE_URL/?video_id=$tmdbStr&tmdb=1&s=${ref.season}&e=${ref.episode}"
                }
                val sniffResult = sniffSuperembedWebView(targetWebUrl, webSubs)
                for (st in sniffResult.streams) {
                    emitted += emitDirectStream(st, proxyOk, seenStreams, callback)
                }
                for (hc in sniffResult.hosters) {
                    if (!seenHosters.add(hc.url)) continue
                    runCatching {
                        loadExtractor(hc.url, hc.referer, { sub ->
                            synchronized(webSubs) { webSubs.add(sub.lang to sub.url) }
                        }) { link ->
                            emitted++
                            callback(link)
                        }
                    }
                }
            }

            // 5. Trả toàn bộ phụ đề đã giải nén & ưu tiên VI -> EN về CloudStream
            val extSubs = SuperembedSubtitles.collectAndSort(subFutures)
            emitOrderedSubtitles(webSubs, extSubs, subtitleCallback)
            emitted > 0
        } catch (e: Throwable) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.error("loadLinks", data, e)
            false
        } finally {
            probePool.shutdownNow()
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}
