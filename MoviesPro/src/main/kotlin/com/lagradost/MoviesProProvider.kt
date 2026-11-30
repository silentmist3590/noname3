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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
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
 * - Tránh kẹt IPv6 hoặc DNS nhà mạng VN chặn rest.opensubtitles.org / subdl.com / api.themoviedb.org.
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
    private const val SUBDL_API_KEY = ""
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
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
            val slug = Regex("""/(?:s|subtitle)/(sd\d+/[^"'\\s<>]+)""").find(html)?.groupValues?.get(1)
            if (slug != null) return "https://subdl.com/subtitle/$slug"
            if (q == imdbId) {
                val alt = httpGetText(clients, "https://subdl.com/$kindPath/$imdbId")
                val sd = alt?.let { Regex("""https://subdl\\.com/subtitle/sd\\d+/[^"'\\s<>]+""").find(it)?.value }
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

    private val ua = "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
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
            // Fallback sang OkHttpClient DoH + HTTP/1.1 nếu NiceHttp lỗi trên Android 7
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

    private fun safeToken(s: String): String = s.replace("|", " ").trim()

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
        val webVi = webSubs.filter { MoviesProSubtitles.isVietnameseLabel(it.first) }
        val webOther = webSubs.filter { !MoviesProSubtitles.isVietnameseLabel(it.first) }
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
        MoviesProClipboardLogger.reset("loadLinks: $data")
        val subPool = Executors.newFixedThreadPool(3)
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

            // Chạy tìm phụ đề OpenSubtitles & SubDL song song ngay từ đầu trong lúc chạy FilemoonSource
            val subFutures = MoviesProSubtitles.submitAll(
                subPool, httpClients, imdb, tmdbId, metaTitle, metaYear, season, episode, !isMovie
            )

            val webSubs = ArrayList<Pair<String, String>>()
            var n = 0

            val effImdb = imdb ?: tmdbId
            if (!effImdb.isNullOrBlank()) {
                val playerUrl = if (isMovie) "$PLAYER?video_id=$effImdb" else "$PLAYER?video_id=$effImdb&s=${season ?: 1}&e=${episode ?: 1}"
                val res = FilemoonSource.run(playerUrl, ua)
                if (res != null) {
                    val done = HashSet<String>()
                    val streamHeaders = mapOf("User-Agent" to ua, "Referer" to "https://streamingnow.mov/")
                    for ((nm, urls) in res.servers) {
                        for (u in urls) {
                            if (!done.add(u)) continue
                            try {
                                if (Regex("""\\.(vtt|srt|ass)(\\?|$)""", RegexOption.IGNORE_CASE).containsMatchIn(u)) {
                                    webSubs.add("Filemoon $nm" to u)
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
                                    loadExtractor(u, "https://streamingnow.mov/", { sub -> webSubs.add(sub.lang to sub.url) }) { l ->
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
            subPool.shutdownNow()
            MoviesProClipboardLogger.flushNow()
        }
    }
}
