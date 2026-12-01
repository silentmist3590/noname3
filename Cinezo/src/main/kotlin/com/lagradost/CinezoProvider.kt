package com.lagradost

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
 * Bộ giải DNS IPv4-ưu-tiên + DoH (1.1.1.1 & 8.8.8.8) cho Cinezo trên Android 7 / mạng VN.
 */
private object CinezoDns {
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
private object CinezoSubServer {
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
            worker.name = "Cinezo-SubServer"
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
 * Bộ tìm & giải nén phụ đề song song cho Cinezo (thuần OkHttp + ExecutorService):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (hỗ trợ keyless qua subdl.com + giải nén ZIP).
 * - Giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object CinezoSubtitles {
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
            return CinezoSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                CinezoSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
        return CinezoSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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

class CinezoProvider : MainAPI() {
    override var mainUrl = "https://cinezo.live"
    override var name = "Cinezo"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val playerUrl = "https://player.cinezo.live"
    private val punkflixBase = "https://punkflix.net"
    private val flikhubStreamHosts = listOf(
        "https://proxy3.flikhub.net",
        "https://proxy1.flikhub.net"
    )
    private val flikhubSubHosts = listOf(
        "https://proxy1.flikhub.net",
        "https://proxy3.flikhub.net"
    )

    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val fallbackUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:133.0) Gecko/20100101 Firefox/133.0"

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

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(CinezoDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(CinezoDns.dohFirst)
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

    override val mainPage = mainPageOf(
        "/trending/movie/week" to "Trending Movies",
        "/trending/tv/week" to "Trending TV Shows",
        "/movie/now_playing" to "Now Playing",
        "/movie/popular" to "Popular Movies",
        "/movie/top_rated" to "Top Rated Movies",
        "/tv/popular" to "Popular TV Shows",
        "/tv/top_rated" to "Top Rated TV Shows"
    )

    private fun playerHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Referer" to "$playerUrl/",
        "Origin" to playerUrl,
        "Accept" to "application/json, text/event-stream, */*"
    )

    private fun playbackHeaders(): Map<String, String> = mapOf(
        "User-Agent" to ua,
        "Referer" to "$playerUrl/",
        "Origin" to playerUrl
    )

    private fun httpSync(url: String, headers: Map<String, String> = playerHeaders()): Triple<Int, String, String>? {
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

    private fun httpProbe(url: String, headers: Map<String, String>): Pair<Int, String>? {
        for (client in httpClients) {
            val res = runCatching {
                val rb = Request.Builder().url(url)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    val text = runCatching { resp.peekBody(16_384).string() }.getOrDefault("")
                    resp.code to text
                }
            }.getOrNull()
            if (res != null && res.first in 200..299) return res
            if (res != null && res.first in listOf(403, 404, 410)) return res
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
        val dataUrl = "cinezo:$type:$id"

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

        Regex("""cinezo:(movie|tv):(\d+)(?::(\d+):(\d+))?""").find(base)?.let { m ->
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

        val canonical = "cinezo:${ref.type}:$tmdbId"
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
                        val epData = "cinezo:tv:$tmdbId:$sNum:$epNum|$imdbId|${year ?: 0}|$cleanTitle"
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

    private data class CandidateStream(
        val label: String,
        val rawUrl: String,
        val hintType: String,
        val quality: Int
    )

    private data class ResolvedSub(val label: String, val url: String, val langCode: String)

    private data class ProbedStream(
        val label: String,
        val finalUrl: String,
        val linkType: ExtractorLinkType,
        val quality: Int,
        val statusCode: Int,
        val alive: Boolean,
        val manifestText: String = ""
    )

    private fun parseQualityHeight(resStr: String?): Int {
        if (resStr.isNullOrBlank()) return Qualities.P1080.value
        val nums = Regex("(\\d{3,4})").findAll(resStr).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
        val maxDim = nums.maxOrNull() ?: return Qualities.P1080.value
        return when {
            maxDim >= 3800 || resStr.contains("2160") || resStr.contains("4k", ignoreCase = true) -> Qualities.P2160.value
            maxDim >= 1900 || resStr.contains("1080") -> Qualities.P1080.value
            maxDim >= 1200 || resStr.contains("720") -> Qualities.P720.value
            maxDim >= 800 || resStr.contains("480") -> Qualities.P480.value
            else -> Qualities.P1080.value
        }
    }

    private fun fetchJennifer(ref: MediaRef, headers: Map<String, String>): Pair<List<CandidateStream>, List<ResolvedSub>> {
        val url = if (ref.type == "tv") {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "$punkflixBase/tv/${ref.tmdbId}/$s/$e.json"
        } else {
            "$punkflixBase/movie/${ref.tmdbId}.json"
        }

        val candidates = ArrayList<CandidateStream>()
        val subs = ArrayList<ResolvedSub>()

        runCatching {
            val resp = httpSync(url, headers) ?: run {
                ClipboardLogger.logAndCopy("Jennifer", "No response / blocked")
                return@runCatching
            }
            val json = JSONObject(resp.third)
            val qualityRes = json.optJSONObject("quality")?.optString("resolution", "") ?: ""
            val qVal = parseQualityHeight(qualityRes)
            val streamObj = json.optJSONObject("stream")

            if (streamObj != null) {
                val hls = streamObj.optString("hls", "").trim()
                val original = streamObj.optString("original", "").trim()
                val remux = streamObj.optString("remux", "").trim()

                val primaryHls = hls.ifBlank { original }
                if (primaryHls.startsWith("http")) {
                    candidates.add(CandidateStream("Cinezo • Jennifer (HLS)", primaryHls, "hls", qVal))
                }
                if (original.startsWith("http") && original != primaryHls) {
                    val hint = if (original.contains(".m3u8", ignoreCase = true)) "hls" else "file"
                    candidates.add(CandidateStream("Cinezo • Jennifer (Original)", original, hint, qVal))
                }
                if (json.optBoolean("remux_playable", false) && remux.startsWith("http")) {
                    candidates.add(CandidateStream("Cinezo • Jennifer (Remux)", remux, "file", qVal))
                }
            }

            val directUrl = json.optString("url", "").trim()
            if (candidates.isEmpty() && directUrl.startsWith("http")) {
                candidates.add(CandidateStream("Cinezo • Jennifer", directUrl, "hls", qVal))
            }

            val subArr = json.optJSONArray("subtitles")
            if (subArr != null) {
                for (i in 0 until subArr.length()) {
                    val sObj = subArr.optJSONObject(i) ?: continue
                    val subUrl = sObj.optString("url", "").ifBlank { sObj.optString("file", "") }.trim()
                    if (!subUrl.startsWith("http")) continue
                    val rawLang = sObj.optString("language", sObj.optString("label", "")).trim()
                    val label = sObj.optString("label", "").ifBlank { rawLang.ifBlank { "Subtitle" } }.trim()
                    val code = CinezoSubtitles.normalizeLang(rawLang.ifBlank { label })
                    if (code == "vi" || code == "en") {
                        subs.add(ResolvedSub("$label [Jennifer]", subUrl, code))
                    }
                }
            }
        }.onFailure { ex ->
            ClipboardLogger.logAndCopy("Jennifer", "ERR: ${ex.message}")
        }

        return Pair(candidates, subs)
    }

    private data class FlikhubServer(val id: String, val label: String, val useHevc: Boolean)

    private val flikhubServers = listOf(
        FlikhubServer("zendaya", "Zendaya", true),
        FlikhubServer("berlin", "Berlin", true),
        FlikhubServer("sadie", "Sadie", true),
        FlikhubServer("scarlet", "Scarlet", false)
    )

    private fun fetchFlikhubServer(
        srv: FlikhubServer,
        ref: MediaRef,
        headers: Map<String, String>
    ): List<CandidateStream> {
        val out = ArrayList<CandidateStream>()
        val hevcParam = if (srv.useHevc) "&hevc=1" else ""

        for (host in flikhubStreamHosts) {
            val url = if (ref.type == "tv") {
                val s = ref.season ?: 1
                val e = ref.episode ?: 1
                "$host/tv?id=${ref.tmdbId}&season=$s&episode=$e&mode=json&sources=${srv.id}$hevcParam"
            } else {
                "$host/movie?id=${ref.tmdbId}&mode=json&sources=${srv.id}$hevcParam"
            }

            val ok = runCatching {
                val resp = httpSync(url, headers) ?: run {
                    ClipboardLogger.logAndCopy("Flikhub", "${srv.label} ($host) -> Lỗi kết nối / 403")
                    return@runCatching false
                }
                val text = resp.third.trim()
                if (!text.startsWith("{")) return@runCatching false

                val json = JSONObject(text)
                val sourceObj = json.optJSONObject("source") ?: return@runCatching true
                val streamUrl = sourceObj.optString("url", "").trim()
                val streamType = sourceObj.optString("type", "").lowercase()
                val srcLabel = sourceObj.optString("label", "").ifBlank { srv.label }.trim()

                if (streamUrl.startsWith("http")) {
                    out.add(
                        CandidateStream(
                            label = "Cinezo • $srcLabel",
                            rawUrl = streamUrl,
                            hintType = streamType,
                            quality = Qualities.P1080.value
                        )
                    )
                }

                val qObj = sourceObj.optJSONObject("qualities")
                if (qObj != null) {
                    val keys = qObj.keys()
                    while (keys.hasNext()) {
                        val qKey = keys.next()
                        val item = qObj.optJSONObject(qKey) ?: continue
                        val qUrl = item.optString("url", "").trim()
                        val qType = item.optString("type", streamType).lowercase()
                        if (qUrl.startsWith("http") && qUrl != streamUrl) {
                            out.add(
                                CandidateStream(
                                    label = "Cinezo • $srcLabel ($qKey)",
                                    rawUrl = qUrl,
                                    hintType = qType,
                                    quality = parseQualityHeight(qKey)
                                )
                            )
                        }
                    }
                }
                true
            }.getOrDefault(false)

            if (ok) break
        }
        return out
    }

    private fun fetchFlikhubSubtitles(ref: MediaRef, headers: Map<String, String>): List<ResolvedSub> {
        for (host in flikhubSubHosts) {
            val url = if (ref.type == "tv") {
                val s = ref.season ?: 1
                val e = ref.episode ?: 1
                "$host/subtitles/tv/${ref.tmdbId}/$s/$e"
            } else {
                "$host/subtitles/movie/${ref.tmdbId}"
            }

            val result = runCatching {
                val resp = httpSync(url, headers) ?: return@runCatching null
                val body = resp.third.trim()
                if (!body.startsWith("[")) return@runCatching null
                val arr = JSONArray(body)
                val viList = ArrayList<ResolvedSub>()
                val enList = ArrayList<ResolvedSub>()
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val subUrl = item.optString("file", "").trim()
                    if (!subUrl.startsWith("http")) continue
                    val label = item.optString("label", "Subtitle").trim()
                    when {
                        CinezoSubtitles.isVietnameseLabel(label) -> viList.add(ResolvedSub("$label [Cinezo]", subUrl, "vi"))
                        CinezoSubtitles.isEnglishLabel(label) && enList.size < 2 -> enList.add(ResolvedSub("$label [Cinezo]", subUrl, "en"))
                    }
                }
                viList + enList
            }.getOrNull()

            if (result != null) return result
        }
        return emptyList()
    }

    private fun probeCandidate(
        cand: CandidateStream,
        baseHeaders: Map<String, String>
    ): ProbedStream {
        val isLikelyManifest = cand.hintType == "hls" ||
            cand.hintType == "dash" ||
            cand.rawUrl.contains(".m3u8", ignoreCase = true) ||
            cand.rawUrl.contains(".mpd", ignoreCase = true) ||
            cand.rawUrl.contains("manifest", ignoreCase = true)

        return runCatching {
            val probeHeaders = if (isLikelyManifest) {
                baseHeaders
            } else {
                baseHeaders + ("Range" to "bytes=0-1023")
            }

            val resp = httpProbe(cand.rawUrl, probeHeaders)
                ?: return ProbedStream(cand.label, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, 0, false)
            val code = resp.first
            if (code !in 200..299) {
                return ProbedStream(cand.label, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, code, false)
            }

            val body = resp.second
            if (isLikelyManifest) {
                val snippet = body.take(2500).trimStart()
                val detectedType = when {
                    snippet.contains("#EXTM3U") -> ExtractorLinkType.M3U8
                    snippet.contains("<MPD", ignoreCase = true) -> ExtractorLinkType.DASH
                    snippet.startsWith("<!doctype", ignoreCase = true) ||
                        snippet.startsWith("<html", ignoreCase = true) ||
                        snippet.startsWith("{") -> null
                    cand.hintType == "dash" || cand.rawUrl.contains(".mpd", ignoreCase = true) -> ExtractorLinkType.DASH
                    cand.hintType == "hls" || cand.rawUrl.contains(".m3u8", ignoreCase = true) -> ExtractorLinkType.M3U8
                    else -> null
                } ?: return ProbedStream(cand.label, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, code, false)

                val finalUrl = when (detectedType) {
                    ExtractorLinkType.M3U8 ->
                        if (cand.rawUrl.contains(".m3u8", ignoreCase = true)) cand.rawUrl
                        else "${cand.rawUrl}#file.m3u8"
                    ExtractorLinkType.DASH ->
                        if (cand.rawUrl.contains(".mpd", ignoreCase = true)) cand.rawUrl
                        else "${cand.rawUrl}#file.mpd"
                    else -> cand.rawUrl
                }
                val formatTag = if (detectedType == ExtractorLinkType.DASH) "DASH" else "HLS"
                val finalLabel = if (cand.label.contains(formatTag, ignoreCase = true)) {
                    cand.label
                } else {
                    "${cand.label} ($formatTag)"
                }
                ProbedStream(finalLabel, finalUrl, detectedType, cand.quality, code, true, body)
            } else {
                val snippet = body.take(300).trimStart()
                if (snippet.startsWith("<!doctype", ignoreCase = true) ||
                    snippet.startsWith("<html", ignoreCase = true) ||
                    snippet.startsWith("{")
                ) {
                    return ProbedStream(cand.label, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, code, false)
                }
                val finalLabel = if (cand.label.contains("MP4", ignoreCase = true) ||
                    cand.label.contains("Remux", ignoreCase = true)
                ) {
                    cand.label
                } else {
                    "${cand.label} (MP4)"
                }
                ProbedStream(finalLabel, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, code, true)
            }
        }.getOrElse {
            ProbedStream(cand.label, cand.rawUrl, ExtractorLinkType.VIDEO, cand.quality, 0, false)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset("Cinezo loadLinks: $data")
        val subPool = Executors.newFixedThreadPool(3)
        val streamPool = Executors.newFixedThreadPool(3)
        return try {
            val ref = parseRef(data) ?: run {
                ClipboardLogger.logAndCopy("Error", "Không phân tích được data: $data")
                return false
            }

            val isTv = ref.type == "tv"
            val tmdbStr = ref.tmdbId.toString()
            var imdbId = ref.imdbId ?: imdbCache[ref.tmdbId]
            var metaTitle = ref.title
            var metaYear = ref.year
            if (imdbId.isNullOrBlank() || metaTitle.isNullOrBlank()) {
                val resolved = CinezoSubtitles.resolveMetaFromTmdb(httpClients, tmdbStr, metaTitle, isTv)
                if (imdbId.isNullOrBlank()) imdbId = resolved.first
                if (metaTitle.isNullOrBlank()) metaTitle = resolved.second
                if (metaYear == null) metaYear = resolved.third
                if (!imdbId.isNullOrBlank()) imdbCache[ref.tmdbId] = imdbId
            }

            // 1. Khởi chạy tìm phụ đề song song: 2 VI + 1 EN OpenSubtitles & 2 VI + 1 EN SubDL
            val extSubFutures = CinezoSubtitles.submitAll(
                subPool, httpClients, imdbId, tmdbStr, metaTitle, metaYear, ref.season, ref.episode, isTv
            )

            val apiHdrs = playerHeaders()
            val playHdrs = playbackHeaders()

            // 2. Lấy song song (giới hạn 3 luồng cho TV RAM 1GB): Jennifer 4K, FlikHub servers & FlikHub subs
            val jenFuture = streamPool.submit(Callable { fetchJennifer(ref, apiHdrs) })
            val fhSubFuture = streamPool.submit(Callable { fetchFlikhubSubtitles(ref, apiHdrs) })
            val fhFutures = flikhubServers.map { srv ->
                srv.label to streamPool.submit(Callable { fetchFlikhubServer(srv, ref, apiHdrs) })
            }

            val (jenniferStreams, jenniferSubs) = runCatching { jenFuture.get(12, TimeUnit.SECONDS) }
                .getOrElse { emptyList<CandidateStream>() to emptyList() }
            val flikhubSubs = runCatching { fhSubFuture.get(10, TimeUnit.SECONDS) }.getOrElse { emptyList() }
            val flikhubStreams = ArrayList<CandidateStream>()
            for ((_, fut) in fhFutures) {
                runCatching { fut.get(12, TimeUnit.SECONDS) }.getOrNull()?.let { flikhubStreams.addAll(it) }
            }

            // 3. Loại trùng URL & Pre-flight probe giới hạn luồng
            val uniqueCandidates = (jenniferStreams + flikhubStreams).distinctBy { it.rawUrl }
            val probeFutures = uniqueCandidates.map { cand ->
                streamPool.submit(Callable { probeCandidate(cand, playHdrs) })
            }
            val probedResults = ArrayList<ProbedStream>(probeFutures.size)
            for (pf in probeFutures) {
                runCatching { pf.get(12, TimeUnit.SECONDS) }.getOrNull()?.let { probedResults.add(it) }
            }

            // 4. Đẩy toàn bộ phụ đề (ưu tiên Tiếng Việt trước -> Tiếng Anh sau, loại trùng URL)
            val extSubs = CinezoSubtitles.collectAndSort(extSubFutures)
            val seenSubs = HashSet<String>()
            var subCount = 0

            // Tiếng Việt từ OpenSubs/SubDL trước -> Tiếng Việt từ FlikHub/Jennifer -> Tiếng Anh
            for (sub in extSubs.filter { it.langCode == "vi" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in (jenniferSubs + flikhubSubs).filter { it.langCode == "vi" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in extSubs.filter { it.langCode != "vi" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for (sub in (jenniferSubs + flikhubSubs).filter { it.langCode != "vi" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }

            // 5. Đẩy các luồng sống cho CloudStream (giữ Master M3U8 nếu có #EXT-X-MEDIA:TYPE=AUDIO, tách chất lượng bằng M3u8Helper nếu HLS muxed)
            val seenStreams = HashSet<String>()
            var streamCount = 0
            for (res in probedResults) {
                if (!res.alive) {
                    ClipboardLogger.logAndCopy("Dead", "${res.label} -> HTTP ${res.statusCode}")
                    continue
                }
                if (!seenStreams.add(res.finalUrl)) continue

                ClipboardLogger.logAndCopy("Live", "${res.label} -> HTTP ${res.statusCode}")
                val isMuxedHls = res.linkType == ExtractorLinkType.M3U8 &&
                    !res.manifestText.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true) &&
                    res.manifestText.contains("#EXT-X-STREAM-INF", ignoreCase = true)

                if (isMuxedHls) {
                    val variants = runCatching {
                        M3u8Helper.generateM3u8(
                            source = res.label,
                            streamUrl = res.finalUrl,
                            referer = "$playerUrl/",
                            headers = playHdrs
                        )
                    }.getOrDefault(emptyList())
                    if (variants.isNotEmpty()) {
                        for (v in variants.take(5)) {
                            callback.invoke(v)
                            streamCount++
                        }
                        continue
                    }
                }

                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = res.label,
                        url = res.finalUrl,
                        type = res.linkType
                    ) {
                        this.referer = "$playerUrl/"
                        this.quality = res.quality
                        this.headers = playHdrs
                    }
                )
                streamCount++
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
            streamPool.shutdownNow()
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}
