package com.lagradost

import android.os.Handler
import android.os.Looper
import android.util.Base64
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
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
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
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho Android 7 TV Box:
 * - Tránh kẹt IPv6 hoặc DNS nhà mạng VN chặn rest.opensubtitles.org / subdl.com / videm.buzz / vidsrc.buzz.
 */
private object MoviesProDns {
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
 * Proxy cục bộ 127.0.0.1 cho MoviesPro (v6 · TV Android 7 RAM 1GB):
 * - Dùng FixedThreadPool(4), giới hạn cache 32 mục & socket timeout 30s (không chặn luồng, không tràn thread).
 * - Tự gia hạn token /play.m3u8 từ videm.buzz & vidsrc.buzz (phân biệt đúng embedUrl và apiBase).
 * - Tước header ảnh ngụy trang (.jpg/.png) trước byte đồng bộ 0x47 (MPEG-TS) & tự viết lại playlist con.
 */
private object MoviesProLocalProxy {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var pool: ExecutorService? = null
    @Volatile var clients: List<OkHttpClient> = emptyList()
    @Volatile var ua: String = ""
    @Volatile var defaultReferer: String = "https://videm.buzz/"

    private const val MAX_CACHE_SIZE = 32
    private val cache = ConcurrentHashMap<String, Pair<Long, String>>()

    fun port(): Int = synchronized(this) {
        server?.let { return it.localPort }
        val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "MoviesPro-LocalProxy").apply { isDaemon = true }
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
            name = "MoviesPro-ProxyAccept"
            isDaemon = true
            start()
        }
        s.localPort
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun isPlaylistUrl(u: String) =
        u.contains(".m3u8", true) || u.contains("_stream", true) || u.contains("master.txt", true)

    fun wrap(url: String, playlist: Boolean = isPlaylistUrl(url), ref: String = defaultReferer): String =
        "http://127.0.0.1:${port()}/" + (if (playlist) "p.m3u8" else "seg") + "?u=" + enc(url) + "&r=" + enc(ref)

    fun lazy(name: String, index: Int, embed: String, apiBase: String, site: String): String =
        "http://127.0.0.1:${port()}/play.m3u8?k=${enc(name)}&i=$index&e=${enc(embed)}&o=${enc(apiBase)}&m=${enc(site)}&r=${enc(embed)}"

    private fun abs(base: String, u: String): String =
        try { URI(base).resolve(u.replace("\\/", "/")).toString() } catch (_: Throwable) { u }

    private fun rewrite(text: String, base: String, ref: String): String =
        text.lines().joinToString("\n") { l ->
            when {
                l.isBlank() -> l
                l.startsWith("#") -> Regex("URI=\"([^\"]+)\"").replace(l) { m ->
                    val target = abs(base, m.groupValues[1])
                    "URI=\"" + wrap(target, isPlaylistUrl(target), ref) + "\""
                }
                else -> {
                    val target = abs(base, l.trim())
                    wrap(target, isPlaylistUrl(target), ref)
                }
            }
        }

    private fun params(raw: String): Map<String, String> =
        raw.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        }

    /** Tìm vị trí bắt đầu gói MPEG-TS thật (0x47 lặp mỗi 188 byte) trong 8KB đầu để giải mã .jpg/.png giả dạng. */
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
                headers.forEach { (k, v) -> rb.header(k, v) }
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

    private fun jsonAfter(html: String, marker: String): JSONObject? {
        val i = html.indexOf(marker)
        if (i < 0) return null
        val st = html.indexOf('{', i)
        if (st < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (k in st until html.length) {
            val c = html[k]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return try { JSONObject(html.substring(st, k + 1)) } catch (_: Throwable) { null } }
            }
        }
        return null
    }

    private fun putCache(key: String, value: String) {
        if (cache.size >= MAX_CACHE_SIZE) {
            val now = System.currentTimeMillis()
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (now - e.value.first > 15_000L || cache.size >= MAX_CACHE_SIZE) {
                    it.remove()
                }
            }
        }
        cache[key] = System.currentTimeMillis() to value
    }

    private fun mint(p: Map<String, String>): String? {
        val apiBase = (p["o"] ?: return null).trimEnd('/')
        val embed = p["e"] ?: return null
        val key = p["k"] ?: ""
        val ck = "$embed|$key"
        cache[ck]?.let { if (System.currentTimeMillis() - it.first < 15_000L) return it.second }
        try {
            val er = fetch(embed, mapOf("User-Agent" to ua, "Referer" to (p["m"] ?: "$apiBase/")))
            val q = jsonAfter(String(er.bytes, Charsets.UTF_8), "var Q") ?: return null
            val t = q.optString("t")
            var servers = q.optJSONObject("ssr")?.optJSONArray("servers")
            if (servers == null || servers.length() == 0) {
                val qs = "type=${q.optString("type")}&id=${enc(q.optString("id"))}&s=${q.optInt("s")}&e=${q.optInt("e")}&t=${enc(t)}"
                val sr = fetch("$apiBase/api.php?a=sources&$qs", mapOf("User-Agent" to ua, "Referer" to embed, "Accept" to "application/json, */*"))
                servers = runCatching { JSONObject(String(sr.bytes, Charsets.UTF_8)).optJSONArray("servers") }.getOrNull()
            }
            var ref: String? = null
            if (servers != null) {
                for (i in 0 until servers.length()) {
                    val o = servers.optJSONObject(i) ?: continue
                    if (key.isNotBlank() && o.optString("name") == key) { ref = o.optString("ref"); break }
                }
                if (ref == null) {
                    val idx = p["i"]?.toIntOrNull()
                    if (idx != null && idx in 0 until servers.length()) ref = servers.optJSONObject(idx)?.optString("ref")
                }
            }
            if (ref.isNullOrBlank()) return null
            for (attempt in 0..1) {
                val u = "$apiBase/api.php?a=play&ref=${enc(ref)}&t=${enc(t)}" + (if (attempt > 0) "&fresh=1" else "")
                val r = fetch(u, mapOf("User-Agent" to ua, "Referer" to embed, "Accept" to "application/json, */*"))
                val body = String(r.bytes, Charsets.UTF_8)
                val rawUrl = runCatching { JSONObject(body).optString("url") }.getOrNull()
                    ?: Regex("\"url\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
                if (!rawUrl.isNullOrBlank()) {
                    val res = abs(embed, rawUrl)
                    putCache(ck, res)
                    return res
                }
            }
        } catch (_: Throwable) {
        }
        return null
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
            val isPlay = raw.startsWith("/play")
            val ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
            val target = (if (isPlay) mint(p) else p["u"]) ?: run {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val r = fetch(target, mapOf("User-Agent" to ua, "Referer" to ref))
            if (r.code >= 400 || r.bytes.isEmpty()) {
                val code = if (r.code >= 400) r.code else 502
                out.write("HTTP/1.1 $code Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }
            val bytes = r.bytes
            val textHead = String(bytes, 0, minOf(bytes.size, 64), Charsets.UTF_8).trimStart()
            val isM3u8Payload = textHead.startsWith("#EXTM3U")
            if (raw.startsWith("/p.m3u8") || isPlay || isM3u8Payload) {
                val txt = String(bytes, Charsets.UTF_8)
                val body = if (txt.trimStart().startsWith("#EXTM3U")) rewrite(txt, r.url, ref).toByteArray() else bytes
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
private object MoviesProSubServer {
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
            worker.name = "MoviesPro-SubServer"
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
 * Bộ tìm & giải nén phụ đề song song (thuần OkHttp + ExecutorService, không phụ thuộc kotlinx-coroutines):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (hỗ trợ keyless qua subdl.com + giải nén ZIP).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để lấy bản khác, chuẩn hóa UTF-8 / Windows-1258.
 * - Sắp xếp ưu tiên tuyệt đối: Tiếng Việt (vi) -> Tiếng Anh (en).
 */
private object MoviesProSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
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
        MoviesProClipboardLogger.stage(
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
        MoviesProClipboardLogger.stage(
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
            return MoviesProSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                MoviesProSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản khác
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            MoviesProClipboardLogger.stage("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. Văn bản phụ đề thuần
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return MoviesProSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    private fun resolveImdbFromTmdb(
        clients: List<OkHttpClient>,
        tmdbId: String?,
        title: String?,
        isTv: Boolean
    ): String? {
        val headers = mapOf("Authorization" to "Bearer $TMDB_TOKEN", "Accept" to "application/json")
        val hosts = listOf("https://api.themoviedb.org/3", "https://api.tmdb.org/3")
        val kind = if (isTv) "tv" else "movie"
        if (!tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() }) {
            for (h in hosts) {
                val txt = httpGetText(clients, "$h/$kind/$tmdbId?append_to_response=external_ids&language=en-US", headers) ?: continue
                val imdb = runCatching { JSONObject(txt).optJSONObject("external_ids")?.optString("imdb_id") }.getOrNull()
                if (!imdb.isNullOrBlank() && imdb.startsWith("tt")) return imdb
            }
        }
        if (!title.isNullOrBlank()) {
            val q = URLEncoder.encode(title.trim(), "UTF-8")
            for (h in hosts) {
                val txt = httpGetText(clients, "$h/search/$kind?query=$q&language=en-US", headers) ?: continue
                val foundId = runCatching {
                    JSONObject(txt).optJSONArray("results")?.optJSONObject(0)?.optLong("id", 0L)
                }.getOrNull()?.takeIf { it > 0 }?.toString() ?: continue
                return resolveImdbFromTmdb(clients, foundId, null, isTv)
            }
        }
        return null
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
        val effImdb = imdbId ?: resolveImdbFromTmdb(clients, tmdbId, title, isTv)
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
        val effImdb = imdbId ?: resolveImdbFromTmdb(clients, tmdbId, title, isTv)

        if (SUBDL_API_KEY.isNotBlank()) {
            val params = ArrayList<String>()
            params.add("api_key=${URLEncoder.encode(SUBDL_API_KEY, "UTF-8")}")
            when {
                !effImdb.isNullOrBlank() -> params.add("imdb_id=$effImdb")
                !tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() } -> params.add("tmdb_id=$tmdbId")
                !title.isNullOrBlank() -> params.add("film_name=${URLEncoder.encode(title, "UTF-8")}")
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

        val pageBase = resolveSubDLPageUrl(clients, effImdb, title, year, isTv) ?: return out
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
            val m = Regex("href=\"(/subtitle/sd\\d+/[^\"/]+)\"").findAll(html).map { it.groupValues[1] }.toList()
            val direct = m.firstOrNull()
            if (direct != null) return "https://subdl.com$direct"
            val apiHint = Regex("""/api/v1/subtitle/(sd\d+)""").find(html)?.groupValues?.get(1)
            if (apiHint != null) return "https://subdl.com/subtitle/$apiHint/x"
            val slug = Regex("""/(?:s|subtitle)/(sd\d+/[^"'\s<>]+)""").find(html)?.groupValues?.get(1)
            if (slug != null) return "https://subdl.com/subtitle/$slug"
            if (q == imdbId) {
                val alt = httpGetText(clients, "https://subdl.com/$kindPath/$imdbId")
                val sd = alt?.let { Regex("""https://subdl\.com/subtitle/sd\d+/[^"'\s<>]+""").find(it)?.value }
                if (sd != null) return sd
            }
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

class MoviesProProvider : MainAPI() {
    override var mainUrl = "https://moviespro.top"
    override var name = "MoviesPro"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val mainPage = mainPageOf(
        "/category/movies/" to "Movies",
        "/category/tv-series/" to "TV Series",
        "/top-imdb" to "Top IMDb",
        "/category/action/" to "Action",
        "/category/comedy/" to "Comedy",
        "/category/horror/" to "Horror",
        "/category/animation/" to "Animation",
        "/category/science-fiction/" to "Science Fiction",
        "/category/drama/" to "Drama"
    )

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val fallbackUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"
    private val hdr get() = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")
    private val PLAYER = "https://ghostplayer.store/wp-content/plugins/fmovie-core/player/player.php"

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(MoviesProDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(MoviesProDns.dohFirst)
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

    private fun httpSync(url: String, headers: Map<String, String> = hdr): Triple<Int, String, String>? {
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

    private suspend fun getRetry(url: String, headers: Map<String, String> = hdr, tries: Int = 3): Pair<Int, String> {
        var lastCode = 0
        var lastBody = ""
        for (i in 1..tries) {
            val r = runCatching { app.get(url, headers = headers, timeout = 25) }.getOrNull()
            if (r != null) {
                lastCode = r.code
                lastBody = r.text
                if (r.code in 200..299) return r.code to r.text
                if (r.code in 400..499 && r.code != 429) return r.code to r.text
            }
            val fb = runCatching {
                val rb = Request.Builder().url(url)
                headers.forEach { (k, v) -> rb.header(k, v) }
                httpClients[1].newCall(rb.build()).execute().use { resp ->
                    resp.code to (resp.body?.string().orEmpty())
                }
            }.getOrNull()
            if (fb != null) {
                lastCode = fb.first
                lastBody = fb.second
                if (fb.first in 200..299) return fb
            }
            pauseMs(600L * i)
        }
        return lastCode to lastBody
    }

    private suspend fun document(url: String): org.jsoup.nodes.Document {
        MoviesProClipboardLogger.stage("HTTP/GET", url)
        val (code, body) = getRetry(url, hdr)
        MoviesProClipboardLogger.stage("HTTP/RESULT", "status=$code; bytes=${body.length}")
        if (code !in 200..299) {
            MoviesProClipboardLogger.stage("HTTP/BODY", body.replace(Regex("\\s+"), " ").take(400))
            throw IllegalStateException("HTTP $code @ $url")
        }
        return Jsoup.parse(body, url)
    }

    private fun Element.toCard(): SearchResponse? {
        val a = selectFirst(".poster a[href]") ?: selectFirst("a[href]") ?: return null
        val href = a.absUrl("href")
        if (!href.startsWith(mainUrl) || href.contains("/category/") || href.contains("/country/")) return null
        val img = selectFirst("img")
        val title = (selectFirst(".meta > a")?.text() ?: img?.attr("alt") ?: selectFirst(".title, .name")?.text() ?: a.attr("title")).orEmpty().trim()
        if (title.isBlank()) return null
        val poster = img?.let { it.absUrl("data-src").ifBlank { it.absUrl("src") } }?.takeIf { it.startsWith("http") }
        val type = selectFirst(".type")?.text().orEmpty()
        val tv = type.isNotBlank() && !type.equals("Movie", true)
        return if (tv) newTvSeriesSearchResponse(title, href, TvType.TvSeries) { posterUrl = poster }
        else newMovieSearchResponse(title, href, TvType.Movie) { posterUrl = poster }
    }

    private fun cards(doc: org.jsoup.nodes.Document): List<SearchResponse> =
        doc.select("div.filmlist div.item, .filmlist .item").mapNotNull { it.toCard() }.distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        MoviesProClipboardLogger.reset("home ${request.name} p=$page")
        return try {
            val base = request.data.trimEnd('/')
            val url = if (page <= 1) "$mainUrl$base/" else "$mainUrl$base/page/$page/"
            val items = cards(document(url))
            MoviesProClipboardLogger.stage("HOME/PARSE", "section=${request.name}; cards=${items.size}")
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
        } catch (e: Throwable) {
            MoviesProClipboardLogger.error("getMainPage", request.name, e)
            newHomePageResponse(request.name, emptyList(), false)
        } finally {
            MoviesProClipboardLogger.flushNow()
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        MoviesProClipboardLogger.reset("search: $query")
        return try {
            val r = cards(document("$mainUrl/?s=${URLEncoder.encode(query, "UTF-8")}"))
            MoviesProClipboardLogger.stage("SEARCH/PARSE", "results=${r.size}")
            r
        } catch (e: Throwable) {
            MoviesProClipboardLogger.error("search", query, e)
            emptyList()
        } finally {
            MoviesProClipboardLogger.flushNow()
        }
    }

    private fun jsVar(html: String, name: String): JSONObject? {
        val texts = ArrayList<String>()
        texts.add(html.replace("\\/", "/"))
        Regex("""base64,([A-Za-z0-9+/=]{20,})""").findAll(html).forEach {
            try { texts.add(String(Base64.decode(it.groupValues[1], Base64.DEFAULT)).replace("\\/", "/")) } catch (_: Throwable) {}
        }
        for (t in texts) {
            val i = t.indexOf("var $name")
            if (i < 0) continue
            val s = t.indexOf('{', i)
            if (s < 0) continue
            var d = 0; var str = false; var esc = false
            for (k in s until t.length) {
                val c = t[k]
                if (str) { if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') str = false }
                else when (c) {
                    '"' -> str = true
                    '{' -> d++
                    '}' -> { d--; if (d == 0) return try { JSONObject(t.substring(s, k + 1)) } catch (_: Throwable) { null } }
                }
            }
        }
        return null
    }

    private fun absUrl(base: String, u: String): String =
        try { URI(base).resolve(u.replace("\\/", "/")).toString() } catch (_: Throwable) { u }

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

    private data class ProbedStream(
        val embedTag: String,
        val serverName: String,
        val serverIndex: Int,
        val embedUrl: String,
        val apiBase: String,
        val streamUrl: String,
        val finalUrl: String,
        val playlistText: String?,
        val isM3u8: Boolean,
        val isDub: Boolean
    )

    override suspend fun load(url: String): LoadResponse? {
        MoviesProClipboardLogger.reset("load: $url")
        return try {
            val (_, html) = getRetry(url, hdr)
            val doc = Jsoup.parse(html, url)
            val title = doc.selectFirst("h1.name, h1")?.text()?.trim().orEmpty().ifBlank { doc.title() }
            val poster = doc.selectFirst("#w-info .poster img")?.let { it.absUrl("data-src").ifBlank { it.absUrl("src") } }?.takeIf { it.startsWith("http") }
            val plot = doc.selectFirst(".description")?.text()?.trim()
            val year = Regex("\\b(19|20)\\d{2}\\b").find(doc.selectFirst("#w-info .info")?.text().orEmpty())?.value?.toIntOrNull()
            val tags = doc.select("#w-info a[href*=/category/]").map { it.text() }.distinct()
            val ep = jsVar(html, "Episodes")
            val sv = jsVar(html, "Servers")
            MoviesProClipboardLogger.stage("DETAIL/PARSE", "title=$title; tv=${ep != null}; tmdb=${sv?.optString("id")}; tvid=${ep?.optString("tvid")}")
            if (ep != null) {
                val tvid = ep.optString("tvid")
                val key = ep.optString("tvapikey")
                val tvImdb = ep.optString("tvimdbid")
                val seasons = doc.select("a.season-item[data-tab]")
                    .mapNotNull { Regex("season(\\d+)").find(it.attr("data-tab"))?.groupValues?.get(1)?.toIntOrNull() }
                    .filter { it > 0 }
                    .distinct()
                    .ifEmpty { listOf(1) }

                // Tải JSON thông tin mùa phim song song giới hạn 3 luồng giúp TV Quad-core không lag
                val seasonPool = Executors.newFixedThreadPool(3)
                val eps = ArrayList<Episode>()
                try {
                    val seasonFutures = seasons.take(30).map { s ->
                        s to seasonPool.submit(Callable<JSONArray?> {
                            try {
                                val apiUrl = "https://api.themoviedb.org/3/tv/$tvid/season/$s?api_key=$key&language=en-US"
                                var text: String? = null
                                for (client in httpClients) {
                                    text = runCatching {
                                        val req = Request.Builder().url(apiUrl).header("User-Agent", ua).build()
                                        client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
                                    }.getOrNull()
                                    if (!text.isNullOrBlank()) break
                                }
                                if (text.isNullOrBlank()) return@Callable null
                                JSONObject(text).optJSONArray("episodes")
                            } catch (t: Throwable) {
                                MoviesProClipboardLogger.error("load/season", "s=$s", t)
                                null
                            }
                        })
                    }
                    val cleanTitle = safeToken(title)
                    for ((s, f) in seasonFutures) {
                        val arr = runCatching { f.get(15, TimeUnit.SECONDS) }.getOrNull() ?: continue
                        for (i in 0 until arr.length()) {
                            val e = arr.optJSONObject(i) ?: continue
                            val n = e.optInt("episode_number")
                            eps.add(newEpisode("mu:$tvid|$s|$n|$tvImdb|$cleanTitle|${year ?: 0}") {
                                this.name = e.optString("name").ifBlank { "Episode $n" }
                                this.season = s
                                this.episode = n
                                this.description = e.optString("overview").ifBlank { null }
                                this.posterUrl = e.optString("still_path").takeIf { it.isNotBlank() && it != "null" }?.let { p -> "https://image.tmdb.org/t/p/w500$p" }
                            })
                        }
                    }
                } finally {
                    seasonPool.shutdownNow()
                }
                MoviesProClipboardLogger.stage("DETAIL/EPS", "episodes=${eps.size}")
                newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                    posterUrl = poster; this.plot = plot; this.year = year; this.tags = tags
                }
            } else {
                val tmdb = sv?.optString("id").orEmpty()
                val imdb = sv?.optString("imdb_id").orEmpty()
                val payload = if (tmdb.isNotBlank()) "mu:movie|$tmdb|$imdb|${safeToken(title)}|${year ?: 0}" else url
                newMovieLoadResponse(title, url, TvType.Movie, payload) {
                    posterUrl = poster; this.plot = plot; this.year = year; this.tags = tags
                }
            }
        } catch (e: Throwable) {
            MoviesProClipboardLogger.error("load", url, e)
            null
        } finally {
            MoviesProClipboardLogger.flushNow()
        }
    }

    private fun emitOrderedSubtitles(
        webSubs: List<Pair<String, String>>,
        extSubs: List<MoviesProSubtitles.SubCandidate>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        val safeWeb = synchronized(webSubs) { webSubs.toList() }
        val webVi = safeWeb.filter { MoviesProSubtitles.isVietnameseLabel(it.first) }
        val webOther = safeWeb.filter { !MoviesProSubtitles.isVietnameseLabel(it.first) }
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

    private fun discoverEmbedCandidates(
        isMovie: Boolean,
        tmdbId: String?,
        imdbId: String?,
        season: Int?,
        episode: Int?
    ): List<String> {
        val ordered = LinkedHashSet<String>()
        val idList = listOfNotNull(
            tmdbId?.takeIf { it.isNotBlank() },
            imdbId?.takeIf { it.isNotBlank() && it != tmdbId }
        )
        val primaryId = idList.firstOrNull() ?: return emptyList()
        val twoEmbedUrl = if (isMovie) {
            "https://www.2embed.cc/embed/$primaryId"
        } else {
            "https://www.2embed.cc/embedtv/$primaryId&s=${season ?: 1}&e=${episode ?: 1}"
        }

        // Đọc danh sách embed trực tiếp từ 2embed.cc (thay cho ghostplayer/streamingnow đang bị Cloudflare Turnstile chặn)
        val twoEmbedRes = httpSync(twoEmbedUrl, mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
        if (twoEmbedRes != null) {
            val html = twoEmbedRes.third.replace("\\/", "/")
            Regex("""(?:go\(|data-src=|src=)["'](https?://(?:videm|vidsrc)\.buzz/embed/[^"']+)["']""", RegexOption.IGNORE_CASE)
                .findAll(html)
                .forEach { ordered.add(it.groupValues[1].replace("&amp;", "&")) }
        }

        for (id in idList) {
            if (isMovie) {
                ordered.add("https://videm.buzz/embed/movie/$id")
                ordered.add("https://vidsrc.buzz/embed/movie/$id")
            } else {
                val s = season ?: 1
                val e = episode ?: 1
                ordered.add("https://videm.buzz/embed/tv/$id/$s/$e")
                ordered.add("https://vidsrc.buzz/embed/tv/$id/$s/$e")
            }
        }
        return ordered.toList()
    }

    private suspend fun resolveDirectEmbeds(
        probePool: ExecutorService,
        candidates: List<String>,
        proxyOk: Boolean,
        webSubs: MutableList<Pair<String, String>>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var emittedTotal = 0
        val seenStreamUrls = HashSet<String>()

        for (embedUrl in candidates.take(4)) {
            if (emittedTotal >= 2) break
            val emb = httpSync(embedUrl, mapOf("User-Agent" to ua, "Referer" to "https://www.2embed.cc/"))
            if (emb == null) {
                MoviesProClipboardLogger.stage("DIRECT/SKIP", "$embedUrl -> lỗi kết nối/WAF")
                continue
            }
            val finalEmbed = emb.second
            val ehtml = emb.third
            val q = jsVar(ehtml, "Q")
            if (q == null) {
                MoviesProClipboardLogger.stage("DIRECT/SKIP", "$finalEmbed -> không có biến Q")
                continue
            }
            val baseHref = Regex("""<base\s+href=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(ehtml)?.groupValues?.get(1) ?: "/"
            val apiBase = absUrl(finalEmbed, baseHref).trimEnd('/')
            val embedHost = Regex("^https?://([^/]+)").find(finalEmbed)?.groupValues?.get(1)?.substringBefore(".") ?: "Direct"
            val t = q.optString("t")
            val qId = q.optString("id")
            val qs = "type=${q.optString("type")}&id=${URLEncoder.encode(qId, "UTF-8")}&s=${q.optInt("s")}&e=${q.optInt("e")}&t=${URLEncoder.encode(t, "UTF-8")}"
            val apiHdr = mapOf("User-Agent" to ua, "Referer" to finalEmbed, "Accept" to "application/json, */*")

            var servers = q.optJSONObject("ssr")?.optJSONArray("servers")
            var tries = 0
            while ((servers == null || servers.length() == 0) && tries < 3) {
                tries++
                val sr = httpSync("$apiBase/api.php?a=sources&$qs", apiHdr)
                servers = sr?.let { runCatching { JSONObject(it.third).optJSONArray("servers") }.getOrNull() }
                if ((servers == null || servers.length() == 0) && tries < 3) pauseMs(900L)
            }
            if (servers == null || servers.length() == 0) {
                MoviesProClipboardLogger.stage("DIRECT/SKIP", "$finalEmbed -> 0 server")
                continue
            }

            // Lấy phụ đề web của embed (videm/vidsrc)
            runCatching {
                val subRes = httpSync("$apiBase/api.php?a=subs&$qs", apiHdr)
                val arr = subRes?.let { JSONObject(it.third).optJSONArray("subs") }
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val u = o.optString("url").ifBlank { null }?.let { absUrl(finalEmbed, it) }
                            ?: o.optString("ref").ifBlank { null }?.let { "$apiBase/api.php?a=sub&ref=" + URLEncoder.encode(it, "UTF-8") }
                            ?: continue
                        val label = o.optString("label").ifBlank { o.optString("lang").ifBlank { "$embedHost Sub ${i + 1}" } }
                        synchronized(webSubs) { webSubs.add(label to u) }
                    }
                }
            }

            MoviesProClipboardLogger.stage("DIRECT/$embedHost", "dò ${servers.length()} server từ $finalEmbed")

            val tasks = (0 until minOf(servers.length(), 8)).mapNotNull { idx ->
                val obj = servers.optJSONObject(idx) ?: return@mapNotNull null
                val ref = obj.optString("ref").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val sname = obj.optString("name").ifBlank { "Server ${idx + 1}" }
                val lg = obj.optString("lang").takeIf { it.isNotBlank() && it != "null" }
                val displayName = if (lg != null) "$sname [$lg]" else sname
                val isDub = isDubServer(displayName)
                probePool.submit(Callable<ProbedStream?> {
                    val playUrl = "$apiBase/api.php?a=play&ref=${URLEncoder.encode(ref, "UTF-8")}&t=${URLEncoder.encode(t, "UTF-8")}"
                    val playRes = httpSync(playUrl, apiHdr) ?: return@Callable null
                    val pj = runCatching { JSONObject(playRes.third) }.getOrNull() ?: return@Callable null
                    val rawStream = pj.optString("url").ifBlank { pj.optString("file") }.ifBlank { return@Callable null }
                    val streamUrl = absUrl(finalEmbed, rawStream)
                    val isM3u8 = pj.optString("type").equals("hls", true) ||
                        streamUrl.contains(".m3u8", true) ||
                        streamUrl.contains("_stream", true) ||
                        streamUrl.contains("master.txt", true)

                    if (isM3u8) {
                        val mr = httpSync(streamUrl, mapOf("User-Agent" to ua, "Referer" to finalEmbed)) ?: return@Callable null
                        if (!mr.third.trimStart().startsWith("#EXTM3U")) return@Callable null
                        ProbedStream(embedHost, displayName, idx, finalEmbed, apiBase, streamUrl, mr.second, mr.third, true, isDub)
                    } else {
                        val hr = runCatching {
                            val req = Request.Builder().url(streamUrl).header("User-Agent", ua).header("Referer", finalEmbed).header("Range", "bytes=0-1").build()
                            httpClients.first().newCall(req).execute().use { it.code in 200..399 }
                        }.getOrDefault(false)
                        if (!hr) return@Callable null
                        ProbedStream(embedHost, displayName, idx, finalEmbed, apiBase, streamUrl, streamUrl, null, false, isDub)
                    }
                })
            }

            val working = ArrayList<ProbedStream>()
            val deadline = System.currentTimeMillis() + 10_000L
            for (f in tasks) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(250L)
                val item = runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull()
                if (item != null && seenStreamUrls.add(item.streamUrl)) {
                    working.add(item)
                }
            }

            // Ưu tiên bản gốc tiếng Anh (non-dub) trước các server lồng tiếng Hindi/Tamil để CloudStream tự chọn đúng ngôn ngữ gốc
            val ordered = working.sortedWith(compareBy<ProbedStream>({ it.isDub }, { it.serverIndex }))
            for (st in ordered) {
                val origin = Regex("^https?://[^/]+").find(st.embedUrl)?.value ?: st.apiBase
                val streamHeaders = mapOf("User-Agent" to ua, "Referer" to "$origin/")
                if (st.isM3u8) {
                    val txt = st.playlistText.orEmpty()
                    val hasAudio = txt.contains("#EXT-X-MEDIA:TYPE=AUDIO")
                    val maxHeight = Regex("RESOLUTION=\\d+x(\\d+)")
                        .findAll(txt)
                        .mapNotNull { it.groupValues[1].toIntOrNull() }
                        .maxOrNull()

                    if (proxyOk) {
                        val lazyUrl = MoviesProLocalProxy.lazy(st.serverName.substringBefore(" ["), st.serverIndex, st.embedUrl, st.apiBase, "$mainUrl/")
                        emittedTotal++
                        callback(
                            newExtractorLink(name, "${st.embedTag} · ${st.serverName} Auto ${maxHeight?.let { "${it}p" } ?: ""}".trim(), lazyUrl, ExtractorLinkType.M3U8) {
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
                                val height = Regex("RESOLUTION=\\d+x(\\d+)").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                                val proxied = MoviesProLocalProxy.wrap(absUrl(st.finalUrl, uri), true, st.embedUrl)
                                emittedTotal++
                                variants++
                                callback(
                                    newExtractorLink(name, "${st.embedTag} · ${st.serverName} ${height?.let { "${it}p" } ?: "HD"}".trim(), proxied, ExtractorLinkType.M3U8) {
                                        this.referer = ""
                                        this.quality = qualityFromHeight(height)
                                        this.headers = emptyMap()
                                    }
                                )
                            }
                        }
                    } else {
                        val m3u8Links = runCatching {
                            M3u8Helper.generateM3u8(
                                source = "$name [${st.embedTag} · ${st.serverName}]",
                                streamUrl = st.streamUrl,
                                referer = "$origin/",
                                headers = streamHeaders
                            )
                        }.getOrDefault(emptyList())
                        if (m3u8Links.isNotEmpty()) {
                            for (v in m3u8Links.take(5)) {
                                emittedTotal++
                                callback(v)
                            }
                        } else {
                            emittedTotal++
                            callback(newExtractorLink(name, "${st.embedTag} · ${st.serverName}", st.streamUrl, ExtractorLinkType.M3U8) {
                                this.referer = "$origin/"
                                this.quality = qualityFromHeight(maxHeight)
                                this.headers = streamHeaders
                            })
                        }
                    }
                } else {
                    emittedTotal++
                    callback(newExtractorLink(name, "${st.embedTag} · ${st.serverName}", st.streamUrl, ExtractorLinkType.VIDEO) {
                        this.referer = "$origin/"
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    })
                }
            }
        }
        MoviesProClipboardLogger.stage("DIRECT/KẾT QUẢ", "tổng $emittedTotal link từ 2embed/videm/vidsrc")
        return emittedTotal
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        MoviesProClipboardLogger.reset("loadLinks: $data")
        val subPool = Executors.newFixedThreadPool(3)
        val probePool = Executors.newFixedThreadPool(3)
        return try {
            var d = data
            var fallbackTitle: String? = null
            var fallbackYear: Int? = null
            if (!d.startsWith("mu:")) {
                val (_, html) = getRetry(d, hdr)
                val doc = runCatching { Jsoup.parse(html, d) }.getOrNull()
                fallbackTitle = doc?.selectFirst("h1.name, h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
                fallbackYear = Regex("\\b(19|20)\\d{2}\\b").find(doc?.selectFirst("#w-info .info")?.text().orEmpty())?.value?.toIntOrNull()
                val sv = jsVar(html, "Servers")
                val tmdb = sv?.optString("id").orEmpty()
                if (tmdb.isBlank()) {
                    MoviesProClipboardLogger.stage("LINKS/ERR", "không tìm thấy tmdb id")
                    return false
                }
                d = "mu:movie|$tmdb|${sv?.optString("imdb_id").orEmpty()}|${safeToken(fallbackTitle.orEmpty())}|${fallbackYear ?: 0}"
            }

            val p = d.removePrefix("mu:").split("|")
            val isMovie = p[0] == "movie"
            val tmdbId = (if (isMovie) p.getOrNull(1) else p.getOrNull(0))?.takeIf { it.isNotBlank() }
            val season = if (!isMovie) p.getOrNull(1)?.toIntOrNull() else null
            val episode = if (!isMovie) p.getOrNull(2)?.toIntOrNull() else null
            val imdb = (if (isMovie) p.getOrNull(2) else p.getOrNull(3))?.takeIf { it.isNotBlank() }
            val metaTitle = (if (isMovie) p.getOrNull(3) else p.getOrNull(4))?.takeIf { it.isNotBlank() } ?: fallbackTitle
            val metaYear = (if (isMovie) p.getOrNull(4) else p.getOrNull(5))?.toIntOrNull()?.takeIf { it > 1900 } ?: fallbackYear

            // 1. Chạy tìm phụ đề OpenSubtitles & SubDL song song ngay từ đầu
            val subFutures = MoviesProSubtitles.submitAll(
                subPool, httpClients, imdb, tmdbId, metaTitle, metaYear, season, episode, !isMovie
            )

            // 2. Khởi tạo MoviesProLocalProxy cục bộ
            MoviesProLocalProxy.clients = httpClients
            MoviesProLocalProxy.ua = ua
            MoviesProLocalProxy.defaultReferer = "https://videm.buzz/"
            val proxyOk = runCatching {
                httpSync("http://127.0.0.1:${MoviesProLocalProxy.port()}/ping")?.third?.trim() == "ok"
            }.getOrDefault(false)

            val webSubs = Collections.synchronizedList(ArrayList<Pair<String, String>>())

            // 3. Nguồn chính thuần HTTP (2embed.cc -> videm.buzz & vidsrc.buzz): miễn nhiễm Cloudflare Turnstile của ghostplayer/streamingnow
            val directCandidates = discoverEmbedCandidates(isMovie, tmdbId, imdb, season, episode)
            var n = if (directCandidates.isNotEmpty()) {
                resolveDirectEmbeds(probePool, directCandidates, proxyOk, webSubs, callback)
            } else 0

            // 4. Chỉ dự phòng sang FilemoonSource khi nguồn thuần HTTP trả về 0 link
            val effImdb = imdb ?: tmdbId
            if (n == 0 && !effImdb.isNullOrBlank()) {
                val playerUrl = if (isMovie) "$PLAYER?video_id=$effImdb" else "$PLAYER?video_id=$effImdb&s=${season ?: 1}&e=${episode ?: 1}"
                val res = FilemoonSource.run(playerUrl, ua)
                if (res != null) {
                    val done = HashSet<String>()
                    val streamHeaders = mapOf("User-Agent" to ua, "Referer" to "https://streamingnow.mov/")
                    for ((nm, urls) in res.servers) {
                        for (u in urls) {
                            if (!done.add(u)) continue
                            try {
                                if (Regex("""\.(vtt|srt|ass)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                                    synchronized(webSubs) { webSubs.add("Filemoon $nm" to u) }
                                    continue
                                }
                                if (u.contains(".m3u8", true) || u.contains(".mp4", true)) {
                                    var emittedMulti = 0
                                    if (u.contains(".m3u8", true)) {
                                        val variants = runCatching {
                                            M3u8Helper.generateM3u8(
                                                source = "$name [$nm]",
                                                streamUrl = u,
                                                referer = "https://streamingnow.mov/",
                                                headers = streamHeaders
                                            )
                                        }.getOrDefault(emptyList())
                                        for (v in variants.take(6)) {
                                            n++
                                            emittedMulti++
                                            callback(v)
                                        }
                                    }
                                    if (emittedMulti == 0) {
                                        n++
                                        callback(newExtractorLink(name, "Filemoon $nm", u, if (u.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                                            referer = "https://streamingnow.mov/"
                                            quality = Qualities.Unknown.value
                                            headers = streamHeaders
                                        })
                                    }
                                } else if (u.startsWith("http")) {
                                    val before = n
                                    loadExtractor(u, "https://streamingnow.mov/", { sub -> synchronized(webSubs) { webSubs.add(sub.lang to sub.url) } }) { l ->
                                        n++
                                        callback(l)
                                    }
                                    MoviesProClipboardLogger.stage("Extractor $nm", "${u.take(100)} -> ${n - before} link")
                                }
                            } catch (e: Throwable) {
                                if (e is java.util.concurrent.CancellationException) throw e
                            }
                        }
                    }
                }
                MoviesProClipboardLogger.stage("Filemoon/KẾT QUẢ", "tổng $n link")
            }

            val extSubs = MoviesProSubtitles.collectAndSort(subFutures)
            emitOrderedSubtitles(webSubs, extSubs, subtitleCallback)
            n > 0
        } catch (e: Throwable) {
            if (e is java.util.concurrent.CancellationException) throw e
            MoviesProClipboardLogger.error("loadLinks", data, e)
            false
        } finally {
            probePool.shutdownNow()
            subPool.shutdownNow()
            MoviesProClipboardLogger.flushNow()
        }
    }
}
