package com.movieuniverse

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JsResult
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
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
 * Server HTTP nội bộ 127.0.0.1 phục vụ file phụ đề .srt/.vtt/.ass đã giải nén từ ZIP/GZIP:
 * - Tương thích 100% CloudStream 4.5.2 & ExoPlayer trên Android 7 TV Box.
 * - Bộ đệm LRU tối đa 16 mục (~2MB) giữ RAM ổn định trên TV Box 1GB RAM.
 */
private object MovieuniverseSubServer {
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
                    val sock = try {
                        server.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    handleSocket(sock)
                }
            }
            worker.name = "Movieuniverse-SubServer"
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
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho Android 7 TV Box:
 * - Tránh treo kết nối do IPv6 lỗi hoặc DNS nhà mạng VN chặn rest.opensubtitles.org / subdl.com.
 * - Bộ đệm 5 phút giảm độ trễ khi đổi tập / tìm lại nguồn.
 */
private object MovieuniverseDns {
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
 * Bộ tải phụ đề song song cho Movieuniverse (v17):
 * - Đúng định mức: 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio fallback).
 * - Đúng định mức: 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (tự tìm keyless qua subdl.com + giải nén .zip).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để chuyển sang file kế tiếp, chuẩn hóa UTF-8 / Windows-1258.
 * - Dùng MovieuniverseDns (IPv4 + DoH 1.1.1.1/8.8.8.8) & HTTP/1.1 TLS fallback tương thích Android 7.
 * - Sắp xếp ưu tiên tuyệt đối: Tiếng Việt (vi) -> Tiếng Anh (en).
 */
private object MovieuniverseSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val SOURCE_TIMEOUT_MS = 8500L
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val TMDB_TOKEN =
        "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJiYmYxODFkOTRiMzk2MTg1ZDBhYmQ5NzA5M2ZkNDhlMCIsIm5iZiI6MTY5MjUzNzk2MS45MTgwMDAyLCJzdWIiOiI2NGUyMTQ2OTM3MTA5NzAxMWM1NDk3YjgiLCJzY29wZXMiOlsiYXBpX3JlYWQiXSwidmVyc2lvbiI6MX0.t4GsujVl9LceOrnPmx-WDdncTSAx60QBLAoaiuTCvXI"

    private val subClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .dns(MovieuniverseDns.ipv4SystemFirst)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val subHttp1FallbackClient: OkHttpClient by lazy {
        val b = app.baseClient.newBuilder()
            .dns(MovieuniverseDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(7, TimeUnit.SECONDS)
            .followRedirects(true)
        runCatching {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            b.sslSocketFactory(sc.socketFactory, tm)
            b.hostnameVerifier(HostnameVerifier { _, _ -> true })
        }
        b.build()
    }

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

    private fun httpGetText(url: String, headers: Map<String, String> = emptyMap()): String? {
        for (client in listOf(subClient, subHttp1FallbackClient)) {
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

    private fun httpGetBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        for (client in listOf(subClient, subHttp1FallbackClient)) {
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
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String? {
        val raw = httpGetBytes(url, headers) ?: return null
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
            return MovieuniverseSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                MovieuniverseSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản kế tiếp
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            ClipboardLogger.logAndCopy("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. File phụ đề văn bản thuần (.srt/.vtt/.ass)
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return MovieuniverseSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    private fun resolveImdbFromTmdb(
        tmdbId: String?,
        title: String?,
        isTv: Boolean
    ): Triple<String?, String?, Int?> {
        val headers = mapOf("Authorization" to "Bearer $TMDB_TOKEN", "Accept" to "application/json")
        val hosts = listOf("https://api.themoviedb.org/3", "https://api.tmdb.org/3")
        val kind = if (isTv) "tv" else "movie"

        if (!tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() }) {
            for (h in hosts) {
                val txt = httpGetText("$h/$kind/$tmdbId?append_to_response=external_ids&language=en-US", headers) ?: continue
                val j = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                val imdb = j.optJSONObject("external_ids")?.optString("imdb_id")?.takeIf { it.startsWith("tt") }
                val cleanT = j.optString("title").ifBlank { j.optString("name") }.takeIf { it.isNotBlank() }
                val date = if (isTv) j.optString("first_air_date") else j.optString("release_date")
                val yr = date.take(4).toIntOrNull()
                if (imdb != null || cleanT != null) return Triple(imdb, cleanT, yr)
            }
        }

        if (!title.isNullOrBlank()) {
            val q = URLEncoder.encode(title.trim(), "UTF-8")
            for (h in hosts) {
                val txt = httpGetText("$h/search/$kind?query=$q&language=en-US", headers) ?: continue
                val first = runCatching { JSONObject(txt).optJSONArray("results")?.optJSONObject(0) }.getOrNull() ?: continue
                val foundId = first.optLong("id", 0L).takeIf { it > 0 }?.toString() ?: continue
                return resolveImdbFromTmdb(foundId, null, isTv)
            }
        }

        return Triple(null, title, null)
    }

    suspend fun fetchAllParallel(
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> = withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
        var effImdb = imdbId?.takeIf { it.startsWith("tt") }
        var effTitle = title?.trim()?.takeIf { it.isNotBlank() }
        var effYear = year

        if (effImdb == null && (!tmdbId.isNullOrBlank() || !effTitle.isNullOrBlank())) {
            val (rImdb, rTitle, rYear) = resolveImdbFromTmdb(tmdbId, effTitle, isTv)
            effImdb = effImdb ?: rImdb
            effTitle = effTitle ?: rTitle
            effYear = effYear ?: rYear
        }

        ClipboardLogger.logAndCopy(
            "SUBS",
            "Tìm phụ đề (2 VI + 1 EN OpenSubs, 2 VI + 1 EN SubDL) | imdb=$effImdb tmdb=$tmdbId title=$effTitle S${season ?: "-"}E${episode ?: "-"}"
        )

        val candidates = coroutineScope {
            listOf(
                async(Dispatchers.IO) { fetchOpenSubtitlesQuota(effImdb, season, episode, "vie", TARGET_OS_VI) },
                async(Dispatchers.IO) { fetchOpenSubtitlesQuota(effImdb, season, episode, "eng", TARGET_OS_EN) },
                async(Dispatchers.IO) { fetchSubDLQuota(effImdb, tmdbId, effTitle, effYear, season, episode, isTv) }
            ).awaitAll().flatten()
        }

        val seen = HashSet<String>(candidates.size * 2)
        val sorted = candidates
            .filter { it.url.startsWith("http") && seen.add(it.url.substringBefore("#")) }
            .sortedWith(compareBy<SubCandidate>({ langRank(it.langCode) }, { -it.score }, { it.source }))

        val osVi = sorted.count { it.source == "OpenSubs" && it.langCode == "vi" }
        val osEn = sorted.count { it.source == "OpenSubs" && it.langCode == "en" }
        val sdVi = sorted.count { it.source == "SubDL" && it.langCode == "vi" }
        val sdEn = sorted.count { it.source == "SubDL" && it.langCode == "en" }
        ClipboardLogger.logAndCopy(
            "SUBS",
            "Đã nạp ${sorted.size} phụ đề (OpenSubs: VI=$osVi EN=$osEn | SubDL: VI=$sdVi EN=$sdEn)"
        )
        sorted
    } ?: emptyList()

    private fun fetchOpenSubtitlesQuota(
        imdbId: String?,
        season: Int?,
        episode: Int?,
        osLang: String,
        quota: Int
    ): List<SubCandidate> {
        val norm = if (osLang == "vie") "vi" else "en"
        val labelBase = if (norm == "vi") "Tiếng Việt" else "English"
        val out = ArrayList<SubCandidate>(quota)

        val imdbDigits = imdbId?.removePrefix("tt")?.trim()?.takeIf { it.all { ch -> ch.isDigit() } }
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
                val text = httpGetText(
                    restUrl,
                    mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent")
                ) ?: continue
                if (!text.trimStart().startsWith("[")) continue
                val arr = runCatching { JSONArray(text) }.getOrNull() ?: continue
                if (arr.length() == 0) continue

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

                    val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: continue

                    val idx = out.size + 1
                    out.add(
                        SubCandidate(
                            langCode = norm,
                            label = "$labelBase #$idx [OpenSubs]",
                            url = hosted,
                            source = "OpenSubs",
                            score = if (norm == "vi") (100 - idx) else (78 - idx)
                        )
                    )
                }
            }
        }

        if (out.size < quota && !imdbId.isNullOrBlank()) {
            val mediaKey = if (season != null && episode != null) "$imdbId:$season:$episode" else imdbId
            val kind = if (season != null && episode != null) "series" else "movie"
            val stremText = httpGetText("https://opensubtitles-v3.strem.io/subtitles/$kind/$mediaKey.json")
            val arr = runCatching { JSONObject(stremText.orEmpty()).optJSONArray("subtitles") }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (out.size >= quota) break
                    val obj = arr.optJSONObject(i) ?: continue
                    if (normalizeLang(obj.optString("lang")) != norm) continue
                    val subUrl = obj.optString("url")
                    if (!subUrl.startsWith("http")) continue
                    val hosted = extractAndHostSubtitle(subUrl, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                    val idx = out.size + 1
                    out.add(
                        SubCandidate(
                            langCode = norm,
                            label = "$labelBase #$idx [OpenSubs]",
                            url = hosted,
                            source = "OpenSubs",
                            score = if (norm == "vi") (96 - idx) else (74 - idx)
                        )
                    )
                }
            }
        }
        return out
    }

    private fun fetchSubDLQuota(
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> {
        val viUrls = ArrayList<String>()
        val enUrls = ArrayList<String>()

        if (SUBDL_API_KEY.isNotBlank()) {
            val q = buildString {
                append("languages=VI,EN&subs_per_page=18&api_key=$SUBDL_API_KEY")
                if (!imdbId.isNullOrBlank()) append("&imdb_id=$imdbId")
                else if (!tmdbId.isNullOrBlank()) append("&tmdb_id=$tmdbId")
                else if (!title.isNullOrBlank()) append("&film_name=${URLEncoder.encode(title, "UTF-8")}")
                if (year != null) append("&year=$year")
                if (season != null) append("&season_number=$season")
                if (episode != null) append("&episode_number=$episode")
            }
            val apiJson = httpGetText("https://api.subdl.com/api/v1/subtitles?$q")
            val arr = runCatching { JSONObject(apiJson.orEmpty()).optJSONArray("subtitles") }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val norm = normalizeLang(o.optString("lang"))
                    val p = o.optString("url")
                    if (p.isBlank()) continue
                    val full = if (p.startsWith("http")) p else "https://dl.subdl.com$p"
                    if (norm == "vi") viUrls.add(full) else if (norm == "en") enUrls.add(full)
                }
            }
        }

        if ((viUrls.isEmpty() || enUrls.isEmpty()) && !title.isNullOrBlank()) {
            val moviePath = findSubDLMoviePath(title, year, isTv || season != null)
            if (!moviePath.isNullOrBlank()) {
                val targetPath = if ((isTv || season != null) && season != null) {
                    findSubDLSeasonPath(moviePath, season) ?: moviePath
                } else moviePath
                if (viUrls.isEmpty()) viUrls.addAll(scrapeSubDLLangLinks("https://subdl.com$targetPath/vietnamese", episode))
                if (enUrls.isEmpty()) enUrls.addAll(scrapeSubDLLangLinks("https://subdl.com$targetPath/english", episode))
            }
        }

        val out = ArrayList<SubCandidate>(TARGET_SD_VI + TARGET_SD_EN)
        val subdlHeaders = mapOf("Referer" to "https://subdl.com/")

        var viPicked = 0
        for (dl in viUrls.distinct().take(6)) {
            if (viPicked >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(dl, subdlHeaders, season, episode, "SubDL") ?: continue
            viPicked++
            out.add(SubCandidate("vi", "Tiếng Việt #$viPicked [SubDL]", hosted, "SubDL", 92 - viPicked))
        }

        var enPicked = 0
        for (dl in enUrls.distinct().take(4)) {
            if (enPicked >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(dl, subdlHeaders, season, episode, "SubDL") ?: continue
            enPicked++
            out.add(SubCandidate("en", "English #$enPicked [SubDL]", hosted, "SubDL", 72 - enPicked))
        }
        return out
    }

    private fun findSubDLMoviePath(title: String, year: Int?, isTv: Boolean): String? {
        val candidates = listOf(title.trim(), title.substringBefore(":").trim()).distinct().filter { it.isNotBlank() }
        for (term in candidates) {
            val q = URLEncoder.encode(term, "UTF-8").replace("+", "%20")
            val html = httpGetText("https://subdl.com/search/$q") ?: continue
            val cardRegex = Regex("<a\\s+href=\"(/subtitle/sd\\d+/[a-z0-9-]+)\"[^>]*>([\\s\\S]{0,1600}?)</a>", RegexOption.IGNORE_CASE)
            var bestPath: String? = null
            var bestScore = -1
            for (m in cardRegex.findAll(html)) {
                val path = m.groupValues[1]
                val card = m.groupValues[2]
                var score = 10
                if (isTv && card.contains(">tv<", true)) score += 50
                if (!isTv && card.contains(">movie<", true)) score += 50
                if (year != null && card.contains("($year)")) score += 40
                if (card.contains(">${term}", true)) score += 20
                if (score > bestScore) {
                    bestScore = score
                    bestPath = path
                }
            }
            if (bestPath != null) return bestPath
        }
        return null
    }

    private fun findSubDLSeasonPath(moviePath: String, season: Int): String? {
        val html = httpGetText("https://subdl.com$moviePath") ?: return null
        val ordinals = listOf(
            "", "first-season", "second-season", "third-season", "fourth-season", "fifth-season",
            "sixth-season", "seventh-season", "eighth-season", "ninth-season", "tenth-season"
        )
        val ord = ordinals.getOrNull(season)
        val escaped = Regex.escape(moviePath)
        val links = Regex("($escaped/[^\"'<>\\s]+)").findAll(html).map { it.groupValues[1] }.distinct().toList()
        if (ord != null) {
            links.firstOrNull { it.endsWith("/$ord", true) }?.let { return it }
        }
        return links.firstOrNull { it.endsWith("/season-$season", true) || it.contains("-$season", true) }
    }

    private fun scrapeSubDLLangLinks(pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(pageUrl) ?: return emptyList()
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

class MovieuniverseProvider : MainAPI() {
    override var mainUrl = "https://movieuniverse.skin"
    override var name = "Movieuniverse"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua = "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    private val hdr get() = mapOf("User-Agent" to ua, "Referer" to "$mainUrl/")

    override val mainPage = mainPageOf(
        "$mainUrl/home" to "Trending",
        "$mainUrl/just-added" to "Just Added (Movies)",
        "$mainUrl/latest-episodes" to "Latest Episodes",
        "$mainUrl/latest" to "Latest Movies",
        "$mainUrl/tvshows" to "TV Shows",
        "$mainUrl/toprated" to "Top Rated Movies",
        "$mainUrl/tvtopps" to "Top TV Shows"
    )

    private suspend fun getRetry(url: String, headers: Map<String, String>, tries: Int = 3): com.lagradost.nicehttp.NiceResponse {
        var last: com.lagradost.nicehttp.NiceResponse? = null
        var err: Throwable? = null
        for (i in 1..tries) {
            try {
                val r = app.get(url, headers = headers, timeout = 30)
                if (r.code < 500) return r
                last = r
            } catch (e: Throwable) {
                err = e
            }
            kotlinx.coroutines.delay(800L * i)
        }
        return last ?: throw (err ?: Exception("GET failed: $url"))
    }

    private fun Element.toCard(): SearchResponse? {
        val a = selectFirst("h6.movie-title a[href]") ?: selectFirst("a.movie-play[href]") ?: selectFirst("a[href*=watch-]") ?: return null
        val href = fixUrl(a.attr("href"))
        val title = (selectFirst("h6.movie-title a")?.text() ?: selectFirst("img")?.attr("alt") ?: "").trim()
        if (title.isBlank()) return null
        val img = selectFirst("div.movie-img img") ?: selectFirst("img")
        val poster = img?.attr("data-src")?.ifBlank { null } ?: img?.attr("src")
        val year = selectFirst("span.movie-quality")?.text()?.trim()?.toIntOrNull()
        val isTv = href.contains("watch-tv-")
        return if (isTv) newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = poster
            this.year = year
        } else newMovieSearchResponse(title, href, TvType.Movie) {
            this.posterUrl = poster
            this.year = year
        }
    }

    private fun parseCards(html: String): List<SearchResponse> {
        val doc = Jsoup.parse(html, mainUrl)
        val seen = HashSet<String>()
        return doc.select("div.movie-item").mapNotNull { it.toCard() }.filter { seen.add(it.url) }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return try {
            val base = request.data
            val url = if (page <= 1) base else base + (if (base.contains("?")) "&" else "?") + "page=$page"
            val r = getRetry(url, hdr)
            val items = parseCards(r.text)
            ClipboardLogger.logAndCopy("MainPage", "url=$url code=${r.code} items=${items.size}\n" + (if (items.isEmpty()) r.text.take(500) else ""))
            newHomePageResponse(request.name, items, hasNext = items.isNotEmpty() && page < 50)
        } catch (e: Throwable) {
            ClipboardLogger.logAndCopy("MainPage Error", e.stackTraceToString().take(800))
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query, "UTF-8")
        val out = ArrayList<SearchResponse>()
        for (cat in listOf("movie", "tv")) {
            try {
                out += parseCards(getRetry("$mainUrl/search?q=$q&category=$cat", hdr).text)
            } catch (e: Throwable) {
                ClipboardLogger.logAndCopy("Search Error", e.stackTraceToString().take(500))
            }
        }
        return out.distinctBy { it.url }
    }

    private fun cleanTitle(doc: org.jsoup.nodes.Document): String {
        val raw = doc.selectFirst("meta[property=og:title]")?.attr("content")?.ifBlank { null } ?: doc.title()
        return raw.replace(Regex("^\\s*Watch\\s+", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*-\\s*MovieUniverse.*$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s+S\\d+E\\d+\\s*$"), "")
            .trim()
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val r = getRetry(url, hdr)
            val doc = Jsoup.parse(r.text, mainUrl)
            val title = cleanTitle(doc)
            val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }
                ?: doc.selectFirst("div.movie-img img, img[src*=tmdb]")?.attr("src")
            val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null }
                ?: doc.selectFirst("meta[name=description]")?.attr("content")
            val tags = doc.select("a[href*=genre]").map { it.text() }.filter { it.isNotBlank() }.distinct()
            val isTv = url.contains("watch-tv-")
            if (!isTv) {
                return newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.tags = tags
                }
            }
            val id = Regex("watch-tv-(\\d+)").find(url)?.groupValues?.get(1) ?: return null
            val curSeason = Regex("season=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            fun seasonsOf(d: org.jsoup.nodes.Document): List<Int> =
                d.select("option").mapNotNull { Regex("^\\s*Season\\s+(\\d+)\\s*$", RegexOption.IGNORE_CASE).find(it.text())?.groupValues?.get(1)?.toIntOrNull() }.distinct()
            fun episodesOf(d: org.jsoup.nodes.Document): List<Pair<Int, String>> =
                d.select("option").mapNotNull {
                    val m = Regex("^\\s*EP\\s+(\\d+)\\s*[—–-]?\\s*(.*)$").find(it.text()) ?: return@mapNotNull null
                    m.groupValues[1].toInt() to m.groupValues[2].trim()
                }.distinctBy { it.first }
            val seasons = seasonsOf(doc).ifEmpty { listOf(curSeason) }
            val eps = ArrayList<Episode>()
            val perSeason: Map<Int, List<Pair<Int, String>>> = coroutineScope {
                seasons.take(40).map { s ->
                    async {
                        try {
                            val d = if (s == curSeason) doc else Jsoup.parse(getRetry("$mainUrl/watch-tv-$id&season=$s&episode=1", hdr).text, mainUrl)
                            s to episodesOf(d)
                        } catch (_: Throwable) {
                            s to emptyList<Pair<Int, String>>()
                        }
                    }
                }.awaitAll().toMap()
            }
            for (s in seasons) {
                val list = perSeason[s].orEmpty().ifEmpty { listOf(1 to "Episode 1") }
                for ((e, n) in list) {
                    eps += newEpisode("$mainUrl/watch-tv-$id&season=$s&episode=$e") {
                        this.name = n.ifBlank { "Episode $e" }
                        this.season = s
                        this.episode = e
                    }
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
            }
        } catch (e: Throwable) {
            ClipboardLogger.logAndCopy("Load Error", e.stackTraceToString().take(800))
            null
        }
    }

    private fun absUrl(base: String, u: String): String =
        try { URI(base).resolve(u.replace("\\/", "/")).toString() } catch (_: Throwable) { u }

    private fun jsonAfter(html: String, marker: String): JSONObject? {
        val i = html.indexOf(marker)
        if (i < 0) return null
        val s = html.indexOf('{', i)
        if (s < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (k in s until html.length) {
            val c = html[k]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return try { JSONObject(html.substring(s, k + 1)) } catch (_: Throwable) { null } }
            }
        }
        return null
    }

    private fun collect(o: Any?, key: String, out: MutableList<Pair<String, String>>) {
        when (o) {
            is JSONObject -> o.keys().forEach { k -> collect(o.opt(k), k, out) }
            is JSONArray -> for (i in 0 until o.length()) collect(o.opt(i), key, out)
            is String -> {
                val v = o.replace("\\/", "/")
                if (v.startsWith("http") || (v.startsWith("/") && v.length > 4)) out.add(key to v)
            }
        }
    }

    @Volatile private var proxyOk = false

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

    private suspend fun emitStream(
        url: String,
        label: String,
        embed: String,
        callback: (ExtractorLink) -> Unit,
        remint: (suspend () -> String?)? = null,
        lazyUrl: String? = null
    ) {
        val origin = Regex("^https?://[^/]+").find(embed)?.value ?: mainUrl
        val isM3u8 = url.contains(".m3u8", true) || url.contains("/hls", true) || url.contains("playlist", true) || url.contains("_stream") || url.contains("cap.php")
        val h = mapOf("User-Agent" to ua, "Referer" to "$origin/")
        fun px(u: String) = if (proxyOk) LocalProxy.wrap(u) else u

        if (isM3u8) {
            try {
                val mr = app.get(url, headers = h, timeout = 30)
                val txt = mr.text
                val hasAudio = txt.contains("#EXT-X-MEDIA:TYPE=AUDIO")
                if (!txt.contains("#EXTM3U")) {
                    ClipboardLogger.logAndCopy("Master Bad $label", "code=${mr.code}\n${txt.take(200)}")
                    return
                }

                val maxHeight = Regex("RESOLUTION=\\d+x(\\d+)")
                    .findAll(txt)
                    .mapNotNull { it.groupValues[1].toIntOrNull() }
                    .maxOrNull()

                if (proxyOk && lazyUrl != null) {
                    callback(
                        newExtractorLink(
                            name,
                            "$label Auto ${maxHeight?.let { "${it}p" } ?: ""}".trim(),
                            lazyUrl,
                            ExtractorLinkType.M3U8
                        ) {
                            this.referer = ""
                            this.quality = qualityFromHeight(maxHeight)
                            this.headers = emptyMap()
                        }
                    )
                }

                // Bóc tách từng mức chất lượng (#EXT-X-STREAM-INF) để TV 1GB RAM có thể chọn 720p/480p trực tiếp
                if (!hasAudio && txt.contains("#EXT-X-STREAM-INF")) {
                    val lines = txt.lines()
                    var emittedVariants = 0
                    for (i in lines.indices) {
                        if (emittedVariants >= 5) break
                        if (!lines[i].startsWith("#EXT-X-STREAM-INF")) continue
                        val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                        val height = Regex("RESOLUTION=\\d+x(\\d+)").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                        callback(
                            newExtractorLink(
                                name,
                                "$label ${height?.let { "${it}p" } ?: "HD"}".trim(),
                                px(absUrl(mr.url, uri)),
                                ExtractorLinkType.M3U8
                            ) {
                                this.referer = if (proxyOk) "" else "$origin/"
                                this.quality = qualityFromHeight(height)
                                this.headers = if (proxyOk) emptyMap() else h
                            }
                        )
                        emittedVariants++
                    }
                    if (emittedVariants > 0 || (proxyOk && lazyUrl != null)) return
                }

                if (proxyOk && lazyUrl != null) return

                val u2 = remint?.invoke() ?: url
                callback(
                    newExtractorLink(name, label, px(u2), ExtractorLinkType.M3U8) {
                        this.referer = if (proxyOk) "" else "$origin/"
                        this.quality = qualityFromHeight(maxHeight)
                        this.headers = if (proxyOk) emptyMap() else h
                    }
                )
                return
            } catch (e: Throwable) {
                ClipboardLogger.logAndCopy("Master Error $label", e.message.orEmpty())
                if (proxyOk && lazyUrl != null) {
                    callback(
                        newExtractorLink(name, "$label Auto", lazyUrl, ExtractorLinkType.M3U8) {
                            this.referer = ""
                            this.quality = Qualities.Unknown.value
                            this.headers = emptyMap()
                        }
                    )
                    return
                }
            }
        }
        callback(
            newExtractorLink(name, label, url, if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                this.referer = "$origin/"
                this.quality = Qualities.Unknown.value
                this.headers = h
            }
        )
    }

    private fun emitOrderedSubtitles(
        webSubs: List<Pair<String, String>>,
        extSubs: List<MovieuniverseSubtitles.SubCandidate>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        val safeWeb = synchronized(webSubs) { webSubs.toList() }
        val webVi = safeWeb.filter { MovieuniverseSubtitles.isVietnameseLabel(it.first) }
        val webOther = safeWeb.filter { !MovieuniverseSubtitles.isVietnameseLabel(it.first) }
        val extVi = extSubs.filter { it.langCode == "vi" }
        val extEn = extSubs.filter { it.langCode != "vi" }

        // Thứ tự ưu tiên tuyệt đối: Web Tiếng Việt -> OpenSubs/SubDL Tiếng Việt -> Web khác -> OpenSubs/SubDL Tiếng Anh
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
        val seen = ArrayList<String>()
        val found = AtomicBoolean(false)
        try {
            ClipboardLogger.reset()
            val page = getRetry(data, hdr)
            val html = page.text.replace("\\/", "/")
            val pageDoc = runCatching { Jsoup.parse(html, mainUrl) }.getOrNull()
            var pageTitle = pageDoc?.let { cleanTitle(it) }?.takeIf { it.isNotBlank() }
            val pageYear = pageDoc?.selectFirst("span.movie-quality")?.text()?.trim()?.toIntOrNull()
                ?: Regex("\\b(19\\d{2}|20\\d{2})\\b").find(pageTitle.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val isTvData = data.contains("watch-tv-", true)
            var tmdbId = Regex("watch-(?:movie|tv)-(\\d+)").find(data)?.groupValues?.get(1)
            var seasonNum = Regex("season=(\\d+)").find(data)?.groupValues?.get(1)?.toIntOrNull()
            var episodeNum = Regex("episode=(\\d+)").find(data)?.groupValues?.get(1)?.toIntOrNull()
            var imdbId = Regex("tt\\d{6,9}").find(html)?.value

            var embed = Regex("""(?:data-src|src)\s*=\s*["'](https?://[^"']*/embed/(?:movie|tv)/[^"']+)["']""").find(html)?.groupValues?.get(1)
                ?: Regex("""https?://[^"'\s<>]*/embed/(?:movie|tv)/[^"'\s<>]+""").find(html)?.value
            ClipboardLogger.logAndCopy("LoadLinks", "data=$data code=${page.code}\nembed=$embed")

            val webSubs = Collections.synchronizedList(ArrayList<Pair<String, String>>())
            var extSubs: List<MovieuniverseSubtitles.SubCandidate> = emptyList()

            if (embed == null) {
                val ctx = html.indexOf("embed").let { if (it >= 0) html.substring(maxOf(0, it - 200), minOf(html.length, it + 400)) else html.take(400) }
                ClipboardLogger.logAndCopy("LoadLinks no embed", ctx)
                extSubs = coroutineScope {
                    async(Dispatchers.IO) {
                        MovieuniverseSubtitles.fetchAllParallel(imdbId, tmdbId, pageTitle, pageYear, seasonNum, episodeNum, isTvData)
                    }.await()
                }
            } else {
                embed = embed.replace("&amp;", "&")
                val embMatch = Regex("/embed/(movie|tv)/(\\d+)(?:/(\\d+)/(\\d+))?").find(embed)
                if (embMatch != null) {
                    tmdbId = tmdbId ?: embMatch.groupValues[2].takeIf { it.isNotBlank() }
                    seasonNum = seasonNum ?: embMatch.groupValues[3].toIntOrNull()
                    episodeNum = episodeNum ?: embMatch.groupValues[4].toIntOrNull()
                }
                val emb = getRetry(embed, mapOf("User-Agent" to ua, "Referer" to "$mainUrl/"))
                val ehtml = emb.text
                val q = jsonAfter(ehtml, "var Q") ?: jsonAfter(ehtml, "Q =")
                ClipboardLogger.logAndCopy("Embed", "code=${emb.code} Q=${q != null} cookies=${emb.cookies.keys}\n" + (if (q == null) ehtml.take(600) else ""))

                if (q != null) {
                    val qId = q.optString("id")
                    if (qId.startsWith("tt")) imdbId = qId else if (qId.all { it.isDigit() } && qId.isNotBlank()) tmdbId = tmdbId ?: qId
                    val isTvQ = q.optString("type").equals("tv", true) || isTvData
                    if (isTvQ) {
                        seasonNum = q.optInt("s", seasonNum ?: 1).takeIf { it > 0 } ?: seasonNum
                        episodeNum = q.optInt("e", episodeNum ?: 1).takeIf { it > 0 } ?: episodeNum
                    }
                    if (pageTitle.isNullOrBlank()) {
                        pageTitle = q.optJSONObject("ssr")?.optString("title")
                            ?.replace(Regex("\\s+Season\\s+\\d+\\s+Episode\\s+\\d+.*$", RegexOption.IGNORE_CASE), "")
                            ?.trim()
                            ?.takeIf { it.isNotBlank() }
                    }

                    extSubs = coroutineScope {
                        // Chạy tìm phụ đề OpenSubtitles & SubDL song song ngay trong lúc dò sources và play server
                        val extSubJob = async(Dispatchers.IO) {
                            MovieuniverseSubtitles.fetchAllParallel(imdbId, tmdbId, pageTitle, pageYear, seasonNum, episodeNum, isTvQ)
                        }

                        val eOrigin = Regex("^https?://[^/]+").find(embed)!!.value
                        LocalProxy.ua = ua
                        LocalProxy.referer = "$eOrigin/"
                        proxyOk = try {
                            app.get("http://127.0.0.1:${LocalProxy.port()}/ping", timeout = 5).text.trim() == "ok"
                        } catch (_: Throwable) { false }
                        ClipboardLogger.logAndCopy("Proxy", "ok=$proxyOk")

                        val t = q.optString("t")
                        val qs = "type=${q.optString("type")}&id=${URLEncoder.encode(qId, "UTF-8")}&s=${q.optInt("s")}&e=${q.optInt("e")}&t=${URLEncoder.encode(t, "UTF-8")}"
                        val eh = mapOf("User-Agent" to ua, "Referer" to embed, "Accept" to "application/json, */*")
                        val ck = emb.cookies

                        var servers: JSONArray? = q.optJSONObject("ssr")?.optJSONArray("servers")
                        var tries = 0
                        while ((servers == null || servers.length() == 0) && tries < 24) {
                            tries++
                            try {
                                val r = app.get("$eOrigin/api.php?a=sources&$qs", headers = eh, cookies = ck, timeout = 30)
                                if (tries <= 2 || tries % 6 == 0 || r.text.contains("\"ok\"")) ClipboardLogger.logAndCopy("Sources#$tries", "code=${r.code}\n${r.text.take(500)}")
                                val j = JSONObject(r.text)
                                servers = j.optJSONArray("servers")
                            } catch (e: Throwable) {
                                ClipboardLogger.logAndCopy("Sources Error", e.message.orEmpty())
                            }
                            if (servers == null || servers.length() == 0) kotlinx.coroutines.delay(3000)
                        }
                        ClipboardLogger.logAndCopy("Servers", "count=${servers?.length() ?: 0}")

                        try {
                            val r = app.get("$eOrigin/api.php?a=subs&$qs", headers = eh, cookies = ck, timeout = 30)
                            ClipboardLogger.logAndCopy("Subs", "code=${r.code}\n${r.text.take(600)}")
                            val arr = JSONObject(r.text).optJSONArray("subs")
                            if (arr != null) for (i in 0 until arr.length()) {
                                val o = arr.optJSONObject(i) ?: continue
                                val u = o.optString("url").ifBlank { null }?.let { absUrl(embed, it) }
                                    ?: o.optString("ref").ifBlank { null }?.let { "$eOrigin/api.php?a=sub&ref=" + URLEncoder.encode(it, "UTF-8") }
                                    ?: continue
                                val label = o.optString("label").ifBlank { o.optString("lang").ifBlank { "Web Sub ${i + 1}" } }
                                webSubs.add(label to u)
                            }
                        } catch (e: Throwable) {
                            ClipboardLogger.logAndCopy("Subs Error", e.message.orEmpty())
                        }

                        // Dò đa server song song giới hạn tối đa 3 kết nối (Semaphore(3)) phù hợp CPU Quad-core RAM 1GB
                        if (servers != null && servers.length() > 0) {
                            val gate = Semaphore(3)
                            (0 until servers.length()).mapNotNull { idx ->
                                val s = servers.optJSONObject(idx) ?: return@mapNotNull null
                                idx to s
                            }.map { (i, s) ->
                                async(Dispatchers.IO) {
                                    gate.withPermit {
                                        withTimeoutOrNull(12_000L) {
                                            val ref = s.optString("ref")
                                            val sname = s.optString("name").ifBlank { "Server ${i + 1}" }
                                            val lg = s.optString("lang").takeIf { it.isNotBlank() && it != "null" }
                                            val label = if (lg != null) "$sname [$lg]" else sname
                                            try {
                                                suspend fun mint(fresh: Boolean): String {
                                                    val r = app.get(
                                                        "$eOrigin/api.php?a=play&ref=" + URLEncoder.encode(ref, "UTF-8") + "&t=" + URLEncoder.encode(t, "UTF-8") + (if (fresh) "&fresh=1" else ""),
                                                        headers = eh, cookies = ck, timeout = 12
                                                    )
                                                    ClipboardLogger.logAndCopy("Play $sname fresh=$fresh", "code=${r.code}\n${r.text.take(400)}")
                                                    return r.text
                                                }
                                                val body = mint(false)
                                                val j = try { JSONObject(body) } catch (_: Throwable) { null }
                                                val urls = ArrayList<Pair<String, String>>()
                                                if (j != null) collect(j, "", urls) else if (body.trim().startsWith("http")) urls.add("" to body.trim())
                                                val done = HashSet<String>()
                                                for ((k, v) in urls) {
                                                    val u = absUrl(embed, v)
                                                    val kl = k.lowercase()
                                                    val isSub = kl.contains("sub") || kl.contains("track") || kl.contains("caption") || Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u)
                                                    if (isSub) {
                                                        webSubs.add("$sname sub" to u)
                                                        continue
                                                    }
                                                    val isMedia = Regex("""\.(m3u8|mp4|mkv|webm|mpd)(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(u) ||
                                                        kl in setOf("url", "file", "src", "stream", "hls", "link", "source", "playlist")
                                                    if (isMedia && done.add(u)) {
                                                        emitStream(u, label, embed, callback, {
                                                            try {
                                                                val rr = app.get("$eOrigin/api.php?a=play&ref=" + URLEncoder.encode(ref, "UTF-8") + "&t=" + URLEncoder.encode(t, "UTF-8") + "&fresh=1", headers = eh, cookies = ck, timeout = 12)
                                                                JSONObject(rr.text).optString("url").replace("\\/", "/").takeIf { it.isNotBlank() }?.let { absUrl(embed, it) }
                                                            } catch (_: Throwable) { null }
                                                        }, if (proxyOk) LocalProxy.lazy(s.optString("name"), i, embed, eOrigin, "$mainUrl/") else null)
                                                        found.set(true)
                                                    }
                                                }
                                            } catch (e: Throwable) {
                                                ClipboardLogger.logAndCopy("Play Error $sname", e.stackTraceToString().take(400))
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                        extSubJob.await()
                    }
                } else {
                    extSubs = coroutineScope {
                        async(Dispatchers.IO) {
                            MovieuniverseSubtitles.fetchAllParallel(imdbId, tmdbId, pageTitle, pageYear, seasonNum, episodeNum, isTvData)
                        }.await()
                    }
                }
            }

            if (!found.get()) {
                val hit = sniffStream(data, "$mainUrl/", ua, seen, Regex("""\.m3u8|\.mpd|\.mp4(\?|$)""", RegexOption.IGNORE_CASE), 60_000L)
                ClipboardLogger.logAndCopy("Sniff", "hit=$hit\nseen=\n" + seen.joinToString("\n"))
                if (hit != null) {
                    val origin = Regex("^https?://[^/]+").find(hit)?.value ?: mainUrl
                    callback(
                        newExtractorLink(name, "$name WebView", hit, if (hit.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) {
                            this.referer = "$mainUrl/"
                            this.quality = Qualities.Unknown.value
                            this.headers = mapOf("User-Agent" to ua, "Origin" to origin, "Referer" to "$mainUrl/")
                        }
                    )
                    found.set(true)
                }
            }

            emitOrderedSubtitles(webSubs, extSubs, subtitleCallback)
        } catch (e: Throwable) {
            ClipboardLogger.logAndCopy("LoadLinks Error", e.stackTraceToString().take(900))
        }
        return found.get()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(pageUrl: String, referer: String, ua: String, seen: MutableList<String>, streamRegex: Regex, timeoutMs: Long = 45_000L): String? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val appCtx: Context? = ClipboardLogger.appContext()
                val act = CommonActivity.activity
                val ctx: Context? = act ?: appCtx
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(null)
                } else try {
                    // Khung 640x360 giúp tiết kiệm ~9x bộ nhớ đệm GPU/Compositor trên TV Box RAM 1GB
                    val w = 640
                    val h = 360
                    val wv = WebView(ctx)
                    var finished = false
                    fun finish(res: String?) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.clearHistory()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.removeAllViews()
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                        cont.resume(res)
                    }
                    val junkRegex = Regex("""\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf|webp)(\?|$)""", RegexOption.IGNORE_CASE)
                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        databaseEnabled = false
                        setSupportZoom(false)
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }
                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false
                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel(); return true
                        }
                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel(); return true
                        }
                    }
                    val fakePopup = "try{window.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}"
                    val clickJs = "(function(){function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                        "fire(document.getElementById('bigPlay'));" +
                        "fire(document.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,[aria-label=Play]'));" +
                        "var v=document.querySelector('video');if(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}})();"
                    var taps = 0
                    fun tap() {
                        if (finished) return
                        taps++
                        try {
                            wv.evaluateJavascript(fakePopup + clickJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle(); u.recycle()
                        } catch (_: Exception) {
                        }
                        if (taps < 25) handler.postDelayed({ tap() }, 1500)
                    }
                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (junkRegex.containsMatchIn(u)) return WebResourceResponse("text/plain", "utf-8", null)
                            if (seen.size < 80) seen.add(u.take(220))
                            if (streamRegex.containsMatchIn(u)) {
                                handler.post { finish(u) }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val ok = u.startsWith(pageUrl.substringBefore("?")) || u.startsWith(Regex("^https?://[^/]+").find(pageUrl)?.value ?: pageUrl)
                            if (!ok) seen.add("BLOCKED NAV: " + u.take(160))
                            return !ok
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            handler.postDelayed({ tap() }, 800)
                        }
                    }
                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) {
                    }
                    handler.postDelayed({ finish(null) }, timeoutMs)
                    wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(null)
                }
            }
        }
    }
}
