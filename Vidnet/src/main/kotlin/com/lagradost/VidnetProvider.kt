package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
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
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val VIDROCK_BASE_URL = "https://vidrock.net"
private const val VIDROCK_SUB_URL = "https://sub.vdrk.site"
private const val VIDROCK_AES_KEY_HEX =
    "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"

private data class VnMediaRef(
    val type: String,
    val id: Int,
    val season: Int? = null,
    val episode: Int? = null
)

private data class VnDecryptedSource(
    val serverName: String,
    val url: String,
    val language: String,
    val flag: String,
    val type: String
)

private val VN_REF_REGEX =
    Regex("""^vidnet:(movie|tv):(\d+)(?::(\d+):(\d+))?$""")

private val VN_PATH_REGEX =
    Regex("""^/(?:embed/)?(movie|tv)/(\d+)(?:/(\d+)/(\d+))?/?$""")

private val VN_LEGACY_PATH_REGEX =
    Regex("""^/vidnet:(movie|tv):(\d+)(?::(\d+):(\d+))?/?$""")

private fun rethrowIfCancellation(t: Throwable) {
    var cur: Throwable? = t
    while (cur != null) {
        if (cur.javaClass.name.endsWith("CancellationException")) {
            throw t
        }
        cur = cur.cause
    }
}

private fun parseVnRef(value: String): VnMediaRef? {
    val input = value.trim()
    val path = try {
        URI(input).path ?: input
    } catch (_: Exception) {
        input
    }

    val match = VN_REF_REGEX.matchEntire(input)
        ?: VN_PATH_REGEX.matchEntire(path)
        ?: VN_LEGACY_PATH_REGEX.matchEntire(path)
        ?: return null

    return VnMediaRef(
        type = match.groupValues[1],
        id = match.groupValues[2].toIntOrNull() ?: return null,
        season = match.groupValues[3].takeIf { it.isNotBlank() }?.toIntOrNull(),
        episode = match.groupValues[4].takeIf { it.isNotBlank() }?.toIntOrNull()
    )
}

private fun vnDetailUrl(type: String, id: Int): String {
    return if (type == "movie") {
        "$VIDROCK_BASE_URL/movie/$id"
    } else {
        "$VIDROCK_BASE_URL/tv/$id/1/1"
    }
}

private fun resolveHttpUrl(baseUrl: String, raw: String?): String? {
    val value = raw
        ?.trim()
        ?.replace("&amp;", "&")
        ?.replace("\\u0026", "&")
        ?.replace("\\/", "/")
        ?.replace(" ", "%20")
        ?.takeIf { it.isNotBlank() }
        ?: return null

    if (value.startsWith("javascript:", ignoreCase = true) ||
        value.startsWith("data:", ignoreCase = true) ||
        value.startsWith("blob:", ignoreCase = true)
    ) return null

    return try {
        val resolved = URI(baseUrl).resolve(value).toString()
        resolved.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    } catch (_: Exception) {
        null
    }
}

private fun hexToBytes(hex: String): ByteArray {
    val len = hex.length / 2
    val out = ByteArray(len)
    for (i in 0 until len) {
        val hi = Character.digit(hex[i * 2], 16)
        val lo = Character.digit(hex[i * 2 + 1], 16)
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private object VidrockCrypto {
    private val secretKey by lazy {
        SecretKeySpec(hexToBytes(VIDROCK_AES_KEY_HEX), "AES")
    }

    fun decryptUrl(cipherB64Url: String): String? {
        val cleaned = cipherB64Url.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) return cleaned

        return runCatching {
            val raw = Base64.decode(
                cleaned,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            if (raw.size < 28) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val spec = GCMParameterSpec(128, raw, 0, 12)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
            val plain = cipher.doFinal(raw, 12, raw.size - 12)
            String(plain, Charsets.UTF_8).trim()
                .takeIf { it.startsWith("http://") || it.startsWith("https://") }
        }.getOrNull()
    }
}

/**
 * Local loopback HLS + PNG-unwrapping proxy for Vidrock nodes:
 * - Preserves required `Referer: https://vidrock.net/` and `Origin: https://vidrock.net` on every
 *   child playlist & segment request.
 * - Unwraps fake PNG-disguised MPEG-TS segments (e.g. `vercetti.org` `tsDa` PNG chunk / 64-byte PNG
 *   prefix + `IEND` trailer) into clean `video/mp2t` MPEG-TS streams so Android ExoPlayer plays
 *   every segment without `UnrecognizedInputFormatException`.
 */
private object VidnetHlsProxy {
    data class RouteEntry(
        val targetUrl: String,
        val isPlaylist: Boolean,
        val unwrapPngTs: Boolean,
        val referer: String,
        val origin: String,
        val userAgent: String
    )

    private var serverSocket: ServerSocket? = null
    private var port: Int = -1
    private val seq = AtomicInteger(0)
    private val entries = ConcurrentHashMap<String, RouteEntry>()
    private val keyToId = ConcurrentHashMap<String, String>()

    @Synchronized
    fun ensureStarted(): Int {
        if (port > 0 && serverSocket?.isClosed == false) return port
        return runCatching {
            val ss = ServerSocket(0, 48, InetAddress.getByName("127.0.0.1"))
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

    fun registerPlaylist(
        targetUrl: String,
        unwrapPngTs: Boolean,
        referer: String,
        origin: String,
        userAgent: String
    ): String? {
        val p = ensureStarted()
        if (p <= 0) return null
        val key = "pl|$unwrapPngTs|$targetUrl"
        keyToId[key]?.let { existingId ->
            if (entries.containsKey(existingId)) {
                return "http://127.0.0.1:$p/vn_pl/$existingId.m3u8"
            }
        }
        if (entries.size > 12_000) {
            entries.clear()
            keyToId.clear()
        }
        val id = seq.incrementAndGet().toString()
        entries[id] = RouteEntry(
            targetUrl = targetUrl,
            isPlaylist = true,
            unwrapPngTs = unwrapPngTs,
            referer = referer,
            origin = origin,
            userAgent = userAgent
        )
        keyToId[key] = id
        return "http://127.0.0.1:$p/vn_pl/$id.m3u8"
    }

    fun registerSegment(
        targetUrl: String,
        unwrapPngTs: Boolean,
        referer: String,
        origin: String,
        userAgent: String
    ): String? {
        val p = ensureStarted()
        if (p <= 0) return null
        val key = "seg|$unwrapPngTs|$targetUrl"
        keyToId[key]?.let { existingId ->
            if (entries.containsKey(existingId)) {
                return "http://127.0.0.1:$p/vn_seg/$existingId.ts"
            }
        }
        if (entries.size > 12_000) {
            entries.clear()
            keyToId.clear()
        }
        val id = seq.incrementAndGet().toString()
        entries[id] = RouteEntry(
            targetUrl = targetUrl,
            isPlaylist = false,
            unwrapPngTs = unwrapPngTs,
            referer = referer,
            origin = origin,
            userAgent = userAgent
        )
        keyToId[key] = id
        return "http://127.0.0.1:$p/vn_seg/$id.ts"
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
            val path = parts.getOrNull(1) ?: ""
            val plId = Regex("""/vn_pl/(\d+)\.m3u8""").find(path)?.groupValues?.getOrNull(1)
            val segId = Regex("""/vn_seg/(\d+)\.ts""").find(path)?.groupValues?.getOrNull(1)
            val id = plId ?: segId
            val entry = id?.let { entries[it] }

            val out = socket.getOutputStream()
            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                return
            }

            if (entry.isPlaylist) {
                val fetched = fetchTextBlocking(entry)
                if (fetched == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val (effectiveUrl, rawBody) = fetched
                val rewritten = rewriteM3u8(rawBody, effectiveUrl, entry)
                val bytes = rewritten.toByteArray(Charsets.UTF_8)
                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(bytes)
                out.flush()
            } else {
                val fetched = fetchBytesBlocking(entry)
                if (fetched == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val (rawBytes, contentType) = fetched
                val slice = if (entry.unwrapPngTs) unwrapPngWrappedTs(rawBytes) else (0 to rawBytes.size)
                val offset = slice.first
                val length = slice.second
                val outMime = if (entry.unwrapPngTs || contentType.contains("image/png", ignoreCase = true)) {
                    "video/mp2t"
                } else {
                    contentType.ifBlank { "video/mp2t" }
                }

                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $outMime\r\n" +
                    "Content-Length: $length\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD" && length > 0) {
                    out.write(rawBytes, offset, length)
                }
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) { }
        }
    }

    private fun openUpstream(url: String, entry: RouteEntry): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 12_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("User-Agent", entry.userAgent)
            setRequestProperty("Accept", "*/*")
            if (entry.referer.isNotBlank()) setRequestProperty("Referer", entry.referer)
            if (entry.origin.isNotBlank()) setRequestProperty("Origin", entry.origin)
        }
    }

    private fun fetchTextBlocking(entry: RouteEntry): Pair<String, String>? {
        var current = entry.targetUrl
        for (hop in 0..3) {
            var conn: HttpURLConnection? = null
            try {
                conn = openUpstream(current, entry)
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                    if (!loc.isNullOrBlank()) {
                        current = resolveHttpUrl(current, loc) ?: loc
                        continue
                    }
                }
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    return current to body
                }
                return null
            } catch (_: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun fetchBytesBlocking(entry: RouteEntry): Pair<ByteArray, String>? {
        var current = entry.targetUrl
        for (hop in 0..3) {
            var conn: HttpURLConnection? = null
            try {
                conn = openUpstream(current, entry)
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                    if (!loc.isNullOrBlank()) {
                        current = resolveHttpUrl(current, loc) ?: loc
                        continue
                    }
                }
                if (code in 200..299) {
                    val ct = conn.contentType ?: ""
                    val baos = ByteArrayOutputStream(maxOf(8192, conn.contentLength))
                    conn.inputStream.use { inp ->
                        val buf = ByteArray(16_384)
                        while (true) {
                            val r = inp.read(buf)
                            if (r <= 0) break
                            baos.write(buf, 0, r)
                        }
                    }
                    return baos.toByteArray() to ct
                }
                return null
            } catch (_: Exception) {
                return null
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    private fun isPngHeader(buf: ByteArray, size: Int = buf.size): Boolean {
        return size >= 8 &&
            (buf[0].toInt() and 0xFF) == 0x89 &&
            (buf[1].toInt() and 0xFF) == 0x50 &&
            (buf[2].toInt() and 0xFF) == 0x4E &&
            (buf[3].toInt() and 0xFF) == 0x47 &&
            (buf[4].toInt() and 0xFF) == 0x0D &&
            (buf[5].toInt() and 0xFF) == 0x0A &&
            (buf[6].toInt() and 0xFF) == 0x1A &&
            (buf[7].toInt() and 0xFF) == 0x0A
    }

    fun findTsSyncOffset(buf: ByteArray, size: Int = buf.size): Int {
        val limit = minOf(4096, size - 565)
        if (limit < 0) return -1
        for (i in 0..limit) {
            if ((buf[i].toInt() and 0xFF) == 0x47 &&
                (buf[i + 188].toInt() and 0xFF) == 0x47 &&
                (buf[i + 376].toInt() and 0xFF) == 0x47 &&
                (buf[i + 564].toInt() and 0xFF) == 0x47
            ) {
                return i
            }
        }
        return -1
    }

    private fun unwrapPngWrappedTs(raw: ByteArray): Pair<Int, Int> {
        if (!isPngHeader(raw)) return 0 to raw.size

        // 1. Parse PNG chunks cleanly to locate custom TS chunk (e.g. `tsDa` on vercetti.org)
        var pos = 8
        while (pos + 8 <= raw.size) {
            val chunkLen = ((raw[pos].toInt() and 0xFF) shl 24) or
                ((raw[pos + 1].toInt() and 0xFF) shl 16) or
                ((raw[pos + 2].toInt() and 0xFF) shl 8) or
                (raw[pos + 3].toInt() and 0xFF)
            val chunkType = String(raw, pos + 4, 4, Charsets.US_ASCII)
            val dataStart = pos + 8
            if (chunkLen < 0 || dataStart.toLong() + chunkLen > raw.size) break

            if (chunkLen >= 188 && (
                    chunkType == "tsDa" ||
                        ((raw[dataStart].toInt() and 0xFF) == 0x47 &&
                            dataStart + 188 < raw.size &&
                            (raw[dataStart + 188].toInt() and 0xFF) == 0x47)
                    )
            ) {
                return dataStart to chunkLen
            }

            pos = dataStart + chunkLen + 4
        }

        // 2. Fallback: find 188-byte MPEG-TS sync header and trim trailing PNG IEND + CRC
        val syncOff = findTsSyncOffset(raw)
        if (syncOff >= 0) {
            var end = raw.size
            // Strip trailing 12-byte IEND + 4-byte chunk CRC if present
            if (end - syncOff >= 16 &&
                (raw[end - 8].toInt() and 0xFF) == 0x49 &&
                (raw[end - 7].toInt() and 0xFF) == 0x45 &&
                (raw[end - 6].toInt() and 0xFF) == 0x4E &&
                (raw[end - 5].toInt() and 0xFF) == 0x44
            ) {
                end -= 12
                if ((end - syncOff) % 188 == 4) {
                    end -= 4
                }
            }
            val aligned = ((end - syncOff) / 188) * 188
            if (aligned >= 188) return syncOff to aligned
        }

        return 0 to raw.size
    }

    private fun rewriteM3u8(body: String, baseUrl: String, entry: RouteEntry): String {
        val out = StringBuilder(body.length + 1024)
        val uriAttrRegex = Regex("URI=\"([^\"]+)\"")
        var nextIsVariant = false
        val isMasterPlaylist = body.contains("#EXT-X-STREAM-INF", ignoreCase = true)

        val lines = body.replace("\r\n", "\n").split('\n')
        for ((idx, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                if (idx < lines.lastIndex) out.append('\n')
                continue
            }

            if (line.startsWith("#")) {
                val rewrittenTag = if (line.contains("URI=\"")) {
                    val isPlaylistTag = line.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                        line.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
                    uriAttrRegex.replace(line) { m ->
                        val resolved = resolveHttpUrl(baseUrl, m.groupValues[1])
                        if (resolved != null) {
                            val proxied = if (isPlaylistTag) {
                                registerPlaylist(resolved, entry.unwrapPngTs, entry.referer, entry.origin, entry.userAgent)
                            } else {
                                registerSegment(resolved, false, entry.referer, entry.origin, entry.userAgent)
                            }
                            "URI=\"${proxied ?: resolved}\""
                        } else {
                            m.value
                        }
                    }
                } else {
                    line
                }
                out.append(rewrittenTag)
                nextIsVariant = line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)
            } else {
                val resolved = resolveHttpUrl(baseUrl, line)
                if (resolved != null) {
                    val isSubPlaylist = nextIsVariant ||
                        (isMasterPlaylist && !resolved.contains(".ts", ignoreCase = true)) ||
                        resolved.contains(".m3u8", ignoreCase = true)
                    val proxied = if (isSubPlaylist) {
                        registerPlaylist(resolved, entry.unwrapPngTs, entry.referer, entry.origin, entry.userAgent)
                    } else {
                        registerSegment(resolved, entry.unwrapPngTs, entry.referer, entry.origin, entry.userAgent)
                    }
                    out.append(proxied ?: resolved)
                } else {
                    out.append(line)
                }
                nextIsVariant = false
            }

            if (idx < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }
}

/**
 * Server HTTP nội bộ 127.0.0.1 (LRU 16 mục) giải nén .zip (SubDL) & .gz (OpenSubtitles) về UTF-8 thuần cho ExoPlayer.
 */
private object VidnetSubServer {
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
            worker.name = "Vidnet-SubServer"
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
 * Bộ tìm & giải nén phụ đề song song cho Vidnet (OpenSubtitles + SubDL):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio v3 fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (API + keyless qua subdl.com + giải nén ZIP).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object VidnetSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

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
            s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet") -> "vi"
            s == "en" || s == "eng" || s.contains("english") -> "en"
            else -> s
        }
    }

    fun submitAll(
        pool: ExecutorService,
        client: OkHttpClient,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<Future<List<SubCandidate>>> {
        ClipboardLogger.logAndCopy(
            "SUBS",
            "Tìm song song 2 VI + 1 EN (OpenSubs & SubDL) | imdb=${imdbId ?: "-"} tmdb=${tmdbId ?: "-"} title=${title ?: "-"}"
        )
        return listOf(
            pool.submit(Callable<List<SubCandidate>> { fromOpenSubtitlesQuota(client, imdbId, tmdbId, title, season, episode, isTv, "vie", TARGET_OS_VI) }),
            pool.submit(Callable<List<SubCandidate>> { fromOpenSubtitlesQuota(client, imdbId, tmdbId, title, season, episode, isTv, "eng", TARGET_OS_EN) }),
            pool.submit(Callable<List<SubCandidate>> { fromSubDLQuota(client, imdbId, tmdbId, title, year, season, episode, isTv) })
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

    private fun httpGetBytes(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        return runCatching {
            val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
            headers.forEach { (k, v) -> rb.header(k, v) }
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                readBoundedBytes(body.byteStream(), MAX_ARCHIVE_BYTES)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun httpGetText(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetBytes(client, url, headers)?.toString(Charsets.UTF_8)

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
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String? {
        val raw = httpGetBytes(client, url, headers) ?: return null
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
            return VidnetSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                VidnetSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
        return VidnetSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    fun resolveMetaFromTmdb(
        client: OkHttpClient,
        tmdbId: String?,
        title: String?,
        isTv: Boolean
    ): Triple<String?, String?, Int?> {
        val kind = if (isTv) "tv" else "movie"
        if (!tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() }) {
            val urls = listOf(
                "$TMDB_BASE_URL/$kind/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids",
                "https://api.tmdb.org/3/$kind/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids",
                "https://api.themoviedb.org/3/$kind/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids"
            )
            for (u in urls) {
                val txt = httpGetText(client, u, mapOf("Accept" to "application/json")) ?: continue
                val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                if (obj.has("status_code")) continue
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
        client: OkHttpClient,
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
        val effImdb = imdbId?.takeIf { it.isNotBlank() } ?: resolveMetaFromTmdb(client, tmdbId, title, isTv).first
        val out = ArrayList<SubCandidate>(quota)

        val imdbDigits = effImdb?.removePrefix("tt")?.trim()?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
        if (!imdbDigits.isNullOrBlank()) {
            val cleanDigits = imdbDigits.trimStart('0').ifEmpty { imdbDigits }
            val restUrls = if (season != null && episode != null) {
                listOf(
                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanDigits/season-$season/sublanguageid-$osLang",
                    "https://rest.opensubtitles.org/search/imdbid-$cleanDigits/sublanguageid-$osLang"
                )
            } else {
                listOf("https://rest.opensubtitles.org/search/imdbid-$cleanDigits/sublanguageid-$osLang")
            }
            for (restUrl in restUrls) {
                if (out.size >= quota) break
                val jsonText = httpGetText(client, restUrl, mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent"))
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
                    val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(client, stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(client, gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 150 - idx))
                }
            }
        }

        if (out.size < quota && !effImdb.isNullOrBlank()) {
            val mediaKey = if (season != null && episode != null) "series/$effImdb:$season:$episode" else "movie/$effImdb"
            val jsonText = httpGetText(client, "https://opensubtitles-v3.strem.io/subtitles/$mediaKey.json")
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
                        val hosted = extractAndHostSubtitle(client, url, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                        val idx = out.size + 1
                        out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 130 - idx))
                    }
                }
            }
        }

        return out
    }

    private fun fromSubDLQuota(
        client: OkHttpClient,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> {
        val out = ArrayList<SubCandidate>(TARGET_SD_VI + TARGET_SD_EN)
        val resolved = if (imdbId.isNullOrBlank() || title.isNullOrBlank()) resolveMetaFromTmdb(client, tmdbId, title, isTv) else Triple(imdbId, title, year)
        val effImdb = imdbId?.takeIf { it.isNotBlank() } ?: resolved.first
        val effTitle = title?.takeIf { it.isNotBlank() } ?: resolved.second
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
            val jsonText = httpGetText(client, "https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}")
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
                        val hosted = extractAndHostSubtitle(client, full, mapOf("Referer" to "https://subdl.com/"), season, episode, "SubDL") ?: continue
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

        val pageBase = resolveSubDLPageUrl(client, effImdb, effTitle, effYear, isTv) ?: return out
        val cleanBase = pageBase.trimEnd('/')
        var viCount = 0
        for (dl in scrapeSubDLLangLinks(client, "$cleanBase/vietnamese", episode)) {
            if (viCount >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(client, dl, mapOf("Referer" to "$cleanBase/vietnamese"), season, episode, "SubDL") ?: continue
            viCount++
            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 140 - viCount))
        }
        var enCount = 0
        for (dl in scrapeSubDLLangLinks(client, "$cleanBase/english", episode)) {
            if (enCount >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(client, dl, mapOf("Referer" to "$cleanBase/english"), season, episode, "SubDL") ?: continue
            enCount++
            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 90 - enCount))
        }
        return out
    }

    private fun resolveSubDLPageUrl(
        client: OkHttpClient,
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
            val html = httpGetText(client, "https://subdl.com/search/$encoded") ?: continue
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

    private fun scrapeSubDLLangLinks(client: OkHttpClient, pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(client, pageUrl) ?: return emptyList()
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

class VidnetProvider : MainAPI() {
    override var mainUrl = VIDROCK_BASE_URL
    override var name = "Vidnet"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending Today",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular TV Shows"
    )

    private val tmdbHosts = listOf(
        TMDB_BASE_URL,
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private data class VnCachedMeta(val imdbId: String, val title: String, val year: Int?)

    private val imdbCache = ConcurrentHashMap<Int, String>()
    private val metaCache = ConcurrentHashMap<Int, VnCachedMeta>()

    private val subHttpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val blockedWebViewDomains = listOf(
        "acscdn.com",
        "aclib",
        "rapidadexchange.com",
        "youradexchange.com",
        "adexchangerapid.com",
        "usrpubtrck.com",
        "histats.com",
        "stats.vidrock.to",
        "sbx-2dl.pages.dev",
        "disable-devtool",
        "googletagmanager.com",
        "google-analytics.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "popads.net",
        "onclickads.net",
        "propellerads.com",
        "popcash.net",
        "adsterra.com",
        "adcash.com",
        "rtmark.net"
    )

    private fun imageUrl(path: String?, size: String = "w500"): String? {
        if (path.isNullOrBlank() || path == "null") return null
        return "https://wsrv.nl/?url=image.tmdb.org/t/p/$size$path"
    }

    private suspend fun tmdbGet(path: String): JSONObject {
        var lastError: Exception? = null
        val separator = if (path.contains("?")) "&" else "?"

        for (host in tmdbHosts) {
            try {
                val response = app.get(
                    "$host$path${separator}api_key=$TMDB_API_KEY",
                    headers = mapOf("User-Agent" to userAgent),
                    timeout = 10L
                )

                if (response.code == 200) {
                    val body = response.text
                    if (body.trimStart().startsWith("{")) return JSONObject(body)
                }

                lastError = IllegalStateException("TMDB HTTP ${response.code}: $host")
            } catch (e: Exception) {
                rethrowIfCancellation(e)
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("TMDB request failed")
    }

    private fun searchResponse(
        item: JSONObject,
        forcedType: String? = null
    ): SearchResponse? {
        val type = forcedType ?: item.optString("media_type")
        if (type != "movie" && type != "tv") return null

        val id = item.optInt("id", 0)
        if (id <= 0) return null

        val title = if (type == "movie") {
            item.optString("title", item.optString("original_title"))
        } else {
            item.optString("name", item.optString("original_name"))
        }.trim()

        if (title.isBlank()) return null

        return newMovieSearchResponse(
            title,
            vnDetailUrl(type, id),
            if (type == "tv") TvType.TvSeries else TvType.Movie
        ) {
            posterUrl = imageUrl(item.optString("poster_path"))
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        return try {
            val json = tmdbGet("${request.data}?page=$page")
            val results = json.optJSONArray("results")
                ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)

            val fallbackType = when {
                request.data.startsWith("/movie") -> "movie"
                request.data.startsWith("/tv") -> "tv"
                else -> null
            }

            val items = ArrayList<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                searchResponse(item, fallbackType)?.let(items::add)
            }

            newHomePageResponse(
                request.name,
                items.distinctBy { it.url },
                hasNext = page < json.optInt("total_pages", 1)
            )
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ClipboardLogger.logAndCopy("getMainPage", e.stackTraceToString())
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val json = tmdbGet("/search/multi?query=$encoded")
            val results = json.optJSONArray("results") ?: return emptyList()

            val output = ArrayList<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                searchResponse(item)?.let(output::add)
            }

            output.distinctBy { it.url }
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ClipboardLogger.logAndCopy("search", e.stackTraceToString())
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseVnRef(url) ?: run {
            ClipboardLogger.logAndCopy("load", "Invalid provider URL/data: $url")
            return null
        }

        return try {
            val json = tmdbGet("/${ref.type}/${ref.id}?append_to_response=external_ids")
            if (json.has("status_code")) {
                throw IllegalStateException(json.optString("status_message"))
            }

            val imdbId = json.optString("imdb_id", "").ifBlank {
                json.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
            }
            if (imdbId.startsWith("tt")) {
                imdbCache[ref.id] = imdbId
            }

            val title = if (ref.type == "movie") {
                json.optString("title", json.optString("original_title"))
            } else {
                json.optString("name", json.optString("original_name"))
            }.ifBlank { "Unknown title" }

            val overview = json.optString("overview").takeIf { it.isNotBlank() }
            val poster = imageUrl(json.optString("poster_path"))
            val date = if (ref.type == "movie") {
                json.optString("release_date")
            } else {
                json.optString("first_air_date")
            }
            val year = date.take(4).toIntOrNull()
            metaCache[ref.id] = VnCachedMeta(imdbId = imdbId, title = title, year = year)
            val canonicalUrl = vnDetailUrl(ref.type, ref.id)

            if (ref.type == "movie") {
                newMovieLoadResponse(
                    title,
                    canonicalUrl,
                    TvType.Movie,
                    "vidnet:movie:${ref.id}"
                ) {
                    posterUrl = poster
                    plot = overview
                    this.year = year
                }
            } else {
                val episodes = ArrayList<Episode>()
                val seasonCount = json.optInt("number_of_seasons", 0)

                for (seasonNumber in 1..seasonCount) {
                    try {
                        val seasonJson = tmdbGet("/tv/${ref.id}/season/$seasonNumber")
                        val episodeArray = seasonJson.optJSONArray("episodes") ?: continue

                        for (i in 0 until episodeArray.length()) {
                            val episodeJson = episodeArray.optJSONObject(i) ?: continue
                            val season = episodeJson.optInt("season_number", seasonNumber)
                            val episode = episodeJson.optInt("episode_number", i + 1)
                            val episodeName = episodeJson.optString("name")
                                .ifBlank { "Episode $episode" }

                            episodes.add(
                                newEpisode("vidnet:tv:${ref.id}:$season:$episode") {
                                    name = episodeName
                                    this.season = season
                                    this.episode = episode
                                    description = episodeJson.optString("overview")
                                        .takeIf { it.isNotBlank() }
                                    posterUrl = imageUrl(
                                        episodeJson.optString("still_path"),
                                        "w500"
                                    )
                                }
                            )
                        }
                    } catch (e: Exception) {
                        rethrowIfCancellation(e)
                        ClipboardLogger.logAndCopy(
                            "Season $seasonNumber",
                            e.message ?: "Unable to load season"
                        )
                    }
                }

                newTvSeriesLoadResponse(
                    title,
                    canonicalUrl,
                    TvType.TvSeries,
                    episodes
                ) {
                    posterUrl = poster
                    plot = overview
                    this.year = year
                }
            }
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ClipboardLogger.logAndCopy("load detail", e.stackTraceToString())
            null
        }
    }

    // =========================================================================
    // Subtitles (Vidrock sub.vdrk.site v2 + v1, plus parallel OpenSubtitles & SubDL)
    // =========================================================================

    private fun appendSubExtFragment(url: String, formatHint: String = "vtt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass")) {
            return url
        }
        val cleanExt = if (formatHint.equals("srt", ignoreCase = true)) "srt" else "vtt"
        return "$url#file.$cleanExt"
    }

    private fun parseVidrockSubItem(
        obj: JSONObject,
        fallbackLang: String,
        baseUrl: String
    ): Pair<String, String>? {
        val rawUrl = obj.optString("url").ifBlank { obj.optString("file") }
        val resolved = resolveHttpUrl(baseUrl, rawUrl) ?: return null
        val label = obj.optString("label")
            .ifBlank { obj.optString("language") }
            .ifBlank { obj.optString("lang") }
            .ifBlank { fallbackLang }
            .trim()
        return label to appendSubExtFragment(resolved, "vtt")
    }

    private suspend fun fetchVidrockSubtitles(ref: VnMediaRef): List<Pair<String, String>> {
        val path = if (ref.type == "tv") {
            "tv/${ref.id}/${ref.season}/${ref.episode}"
        } else {
            "movie/${ref.id}"
        }
        val collected = mutableListOf<Pair<String, String>>()

        for (ver in listOf("v2", "v1")) {
            val apiUrl = "$VIDROCK_SUB_URL/$ver/$path"
            runCatching {
                val body = app.get(
                    apiUrl,
                    headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to "$VIDROCK_BASE_URL/",
                        "Origin" to VIDROCK_BASE_URL
                    ),
                    timeout = 8L
                ).text.trim()

                if (body.startsWith("[")) {
                    val arr = JSONArray(body)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        parseVidrockSubItem(o, "Subtitle", apiUrl)?.let(collected::add)
                    }
                } else if (body.startsWith("{")) {
                    val root = JSONObject(body)
                    val arrayKeys = listOf("subtitles", "data", "results", "items", "list")
                    var foundArray = false
                    for (k in arrayKeys) {
                        val arr = root.optJSONArray(k) ?: continue
                        foundArray = true
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            parseVidrockSubItem(o, "Subtitle", apiUrl)?.let(collected::add)
                        }
                    }
                    if (!foundArray) {
                        val keys = root.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val o = root.optJSONObject(k) ?: continue
                            parseVidrockSubItem(o, k, apiUrl)?.let(collected::add)
                        }
                    }
                }
            }.onFailure { rethrowIfCancellation(it) }
        }
        return collected
    }

    // =========================================================================
    // Vidrock API Fetching & AES-GCM Decryption
    // =========================================================================

    private fun parseVidrockApiJson(rawJson: String): List<VnDecryptedSource> {
        val text = rawJson.trim()
        if (!text.startsWith("{")) return emptyList()
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<VnDecryptedSource>()

        val keys = obj.keys()
        while (keys.hasNext()) {
            val srvName = keys.next()
            val entry = obj.optJSONObject(srvName) ?: continue
            val encUrl = entry.optString("url", "").trim()
            if (encUrl.isBlank()) continue

            val decUrl = VidrockCrypto.decryptUrl(encUrl)
            if (decUrl.isNullOrBlank()) {
                ClipboardLogger.logAndCopy("Decrypt Fail ($srvName)", "Không giải mã được URL")
                continue
            }

            val language = entry.optString("language", "Original audio").ifBlank { "Original audio" }
            val flag = entry.optString("flag", "")
            val type = entry.optString("type", "").lowercase()
            out.add(VnDecryptedSource(srvName, decUrl, language, flag, type))
        }
        return out
    }

    private suspend fun fetchVidrockApiSources(ref: VnMediaRef): List<VnDecryptedSource> {
        val path = if (ref.type == "tv") {
            "tv/${ref.id}/${ref.season}/${ref.episode}"
        } else {
            "movie/${ref.id}"
        }
        val apiUrl = "$VIDROCK_BASE_URL/api/$path"
        val hdrs = mapOf(
            "User-Agent" to userAgent,
            "Referer" to "$VIDROCK_BASE_URL/",
            "Origin" to VIDROCK_BASE_URL,
            "Accept" to "application/json,text/plain,*/*",
            "Cache-Control" to "no-cache"
        )

        for (attempt in 0 until 3) {
            val resp = runCatching {
                app.get(apiUrl, headers = hdrs, timeout = 12L)
            }.onFailure { rethrowIfCancellation(it) }.getOrNull()

            if (resp != null) {
                if (resp.code in 200..299) {
                    val list = parseVidrockApiJson(resp.text)
                    ClipboardLogger.logAndCopy(
                        "Vidrock API",
                        "HTTP ${resp.code} -> giải mã ${list.size} server: ${list.joinToString { it.serverName }}"
                    )
                    if (list.isNotEmpty()) return list
                    break
                } else {
                    ClipboardLogger.logAndCopy("Vidrock API Retry", "Attempt ${attempt + 1}: HTTP ${resp.code}")
                    if (resp.code != 429 && resp.code < 500) break
                }
            }
            if (attempt < 2) {
                java.lang.Thread.sleep(600L * (attempt + 1))
            }
        }
        return emptyList()
    }

    // =========================================================================
    // Stream Probe (MP4 / JSON-Quality / M3U8 + PNG-TS First-Segment Check)
    // =========================================================================

    private enum class SegKind { CLEAN_TS, PNG_TS, INVALID }

    private fun isLikelyValidM3u8(body: String): Boolean {
        val firstNonEmpty = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return false
        if (!firstNonEmpty.startsWith("#EXTM3U", ignoreCase = true)) return false
        if (body.contains("<html", ignoreCase = true) ||
            body.contains("500 Internal Server Error", ignoreCase = true)
        ) {
            return false
        }
        return true
    }

    private fun mapQuality(res: Int): Int {
        return when {
            res >= 2160 -> Qualities.P2160.value
            res >= 1440 -> Qualities.P1440.value
            res >= 1080 -> Qualities.P1080.value
            res >= 720 -> Qualities.P720.value
            res >= 480 -> Qualities.P480.value
            res >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun inspectFirstSegmentBlocking(segUrl: String, hdrs: Map<String, String>): Pair<SegKind, String> {
        var current = segUrl
        for (hop in 0..3) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    requestMethod = "GET"
                    for ((k, v) in hdrs) setRequestProperty(k, v)
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val loc = conn.getHeaderField("Location")?.trim()
                    if (!loc.isNullOrBlank()) {
                        current = resolveHttpUrl(current, loc) ?: loc
                        continue
                    }
                }
                if (code !in 200..299) {
                    return SegKind.INVALID to "Seg HTTP $code"
                }

                val ct = conn.contentType.orEmpty()
                val contentLenHeader = conn.contentLength
                val buf = ByteArray(4096)
                var totalRead = 0
                conn.inputStream.use { inp ->
                    while (totalRead < buf.size) {
                        val r = inp.read(buf, totalRead, buf.size - totalRead)
                        if (r <= 0) break
                        totalRead += r
                    }
                }

                if (totalRead < 256) {
                    return SegKind.INVALID to "Placeholder body ($totalRead bytes, ct=$ct)"
                }

                val headStr = runCatching { String(buf, 0, minOf(128, totalRead), Charsets.UTF_8) }.getOrDefault("")
                if (headStr.contains("<html", ignoreCase = true) || headStr.contains("<!doctype", ignoreCase = true)) {
                    return SegKind.INVALID to "HTML error in segment"
                }

                val startsWithPng = totalRead >= 8 &&
                    (buf[0].toInt() and 0xFF) == 0x89 &&
                    (buf[1].toInt() and 0xFF) == 0x50 &&
                    (buf[2].toInt() and 0xFF) == 0x4E &&
                    (buf[3].toInt() and 0xFF) == 0x47

                if (startsWithPng || ct.contains("image/", ignoreCase = true)) {
                    val sync = VidnetHlsProxy.findTsSyncOffset(buf, totalRead)
                    val hasTsDa = headStr.contains("tsDa")
                    if (sync >= 0 || (hasTsDa && (contentLenHeader < 0 || contentLenHeader > 1024))) {
                        return SegKind.PNG_TS to "PNG-wrapped TS (sync=$sync, ct=$ct)"
                    }
                    return SegKind.INVALID to "Non-video PNG/Image (bytes=$totalRead, ct=$ct)"
                }

                return SegKind.CLEAN_TS to "Clean segment (HTTP $code, ct=$ct)"
            } catch (e: Exception) {
                return SegKind.INVALID to "Seg err: ${e.message}"
            } finally {
                conn?.disconnect()
            }
        }
        return SegKind.INVALID to "Too many redirects"
    }

    private suspend fun probeAndEmitVidrockSource(
        src: VnDecryptedSource,
        emittedUrls: HashSet<String>,
        callback: (ExtractorLink) -> Unit,
        qualityHint: Int = Qualities.P1080.value
    ): Boolean {
        val hdrs = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Referer" to "$VIDROCK_BASE_URL/",
            "Origin" to VIDROCK_BASE_URL
        )

        val displayLabel = buildString {
            append("Vidnet • ${src.serverName}")
            if (src.language.isNotBlank() && !src.language.equals("English", ignoreCase = true) &&
                !src.language.equals("Original audio", ignoreCase = true)
            ) {
                append(" (${src.language})")
            }
        }

        val isMp4Hint = src.type == "mp4" ||
            Regex("""\.(mp4|mkv|webm)(?:$|[?#])""", RegexOption.IGNORE_CASE).containsMatchIn(src.url)

        if (isMp4Hint) {
            val probeResp = runCatching {
                app.get(src.url, headers = hdrs + ("Range" to "bytes=0-1023"), timeout = 10L)
            }.onFailure { rethrowIfCancellation(it) }.getOrNull()

            if (probeResp != null && probeResp.code in 200..299) {
                val head = probeResp.text.take(200).trimStart()
                if (!head.startsWith("<!doctype", ignoreCase = true) && !head.startsWith("<html", ignoreCase = true)) {
                    if (emittedUrls.add(src.url)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "$displayLabel (MP4)",
                                url = src.url,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = "$VIDROCK_BASE_URL/"
                                this.quality = qualityHint
                                this.headers = hdrs
                            }
                        )
                        ClipboardLogger.logAndCopy("Live (${src.serverName})", "MP4 HTTP ${probeResp.code} -> ${src.url.take(150)}")
                        return true
                    }
                }
            }
            ClipboardLogger.logAndCopy("Dead (${src.serverName})", "MP4 HTTP ${probeResp?.code ?: "err"} -> ${src.url.take(150)}")
            return false
        }

        val resp = runCatching {
            app.get(src.url, headers = hdrs, timeout = 10L)
        }.onFailure { rethrowIfCancellation(it) }.getOrNull() ?: run {
            ClipboardLogger.logAndCopy("Dead (${src.serverName})", "Timeout/Error -> ${src.url.take(150)}")
            return false
        }

        if (resp.code !in 200..299) {
            ClipboardLogger.logAndCopy("Dead (${src.serverName})", "HTTP ${resp.code} -> ${src.url.take(150)}")
            return false
        }

        val body = resp.text.trim()

        // Case 1: Vidrock JSON quality array (`[{"resolution": 1080, "url": "..."}, ...]`)
        if (body.startsWith("[")) {
            val arr = runCatching { JSONArray(body) }.getOrNull()
            if (arr != null && arr.length() > 0) {
                val items = (0 until arr.length())
                    .mapNotNull { arr.optJSONObject(it) }
                    .mapNotNull { o ->
                        val res = o.optInt("resolution", 0)
                        val qUrl = resolveHttpUrl(src.url, o.optString("url")) ?: return@mapNotNull null
                        res to qUrl
                    }
                    .sortedByDescending { it.first }

                var subEmitted = 0
                for ((res, qUrl) in items) {
                    val ok = probeAndEmitVidrockSource(
                        VnDecryptedSource(
                            serverName = "${src.serverName} ${if (res > 0) "${res}p" else ""}".trim(),
                            url = qUrl,
                            language = src.language,
                            flag = src.flag,
                            type = if (qUrl.contains(".m3u8", ignoreCase = true)) "hls" else "mp4"
                        ),
                        emittedUrls,
                        callback,
                        if (res > 0) mapQuality(res) else Qualities.P1080.value
                    )
                    if (ok) subEmitted++
                }
                return subEmitted > 0
            }
        }

        // Case 2: M3U8 playlist validation
        if (!isLikelyValidM3u8(body)) {
            ClipboardLogger.logAndCopy("Dead (${src.serverName})", "Invalid M3U8 HTTP ${resp.code} -> ${body.take(140)}")
            return false
        }

        // Follow master playlist down to child media playlist so we can inspect first segment
        var mediaUrl = src.url
        var mediaBody = body
        if (body.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val childLine = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
            val resolvedChild = resolveHttpUrl(src.url, childLine)
            if (resolvedChild != null) {
                val childResp = runCatching {
                    app.get(resolvedChild, headers = hdrs, timeout = 10L)
                }.onFailure { rethrowIfCancellation(it) }.getOrNull()
                if (childResp != null && childResp.code in 200..299 && isLikelyValidM3u8(childResp.text)) {
                    mediaUrl = resolvedChild
                    mediaBody = childResp.text
                }
            }
        }

        // Probe first segment to catch 70-byte placeholder PNGs & detect PNG-wrapped MPEG-TS
        val firstSegLine = mediaBody.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        val firstSegUrl = resolveHttpUrl(mediaUrl, firstSegLine)
        var unwrapPng = false
        if (firstSegUrl != null) {
            val (segKind, segNote) = inspectFirstSegmentBlocking(firstSegUrl, hdrs)
            if (segKind == SegKind.INVALID) {
                ClipboardLogger.logAndCopy("Dead (${src.serverName})", "$segNote -> ${src.url.take(120)}")
                return false
            }
            unwrapPng = (segKind == SegKind.PNG_TS)
            ClipboardLogger.logAndCopy("Probe (${src.serverName})", segNote)
        }

        val finalUrl: String
        val finalHeaders: Map<String, String>
        val modeTag: String
        if (unwrapPng) {
            finalUrl = VidnetHlsProxy.registerPlaylist(
                targetUrl = src.url,
                unwrapPngTs = true,
                referer = "$VIDROCK_BASE_URL/",
                origin = VIDROCK_BASE_URL,
                userAgent = userAgent
            ) ?: src.url
            finalHeaders = mapOf("User-Agent" to userAgent)
            modeTag = "HLS-PngProxy"
        } else {
            finalUrl = if (src.url.contains(".m3u8", ignoreCase = true)) src.url else "${src.url}#file.m3u8"
            finalHeaders = hdrs
            modeTag = "HLS"
        }

        if (emittedUrls.add(finalUrl)) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$displayLabel (HLS)",
                    url = finalUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$VIDROCK_BASE_URL/"
                    this.quality = qualityHint
                    this.headers = finalHeaders
                }
            )
            ClipboardLogger.logAndCopy("Live (${src.serverName})", "$modeTag HTTP ${resp.code} -> ${finalUrl.take(150)}")
            return true
        }
        return false
    }

    // =========================================================================
    // Attached Off-Screen WebView Fallback (Strictly Vidrock-only)
    // =========================================================================

    private data class VnWebSniffResult(
        val capturedStreams: List<String>,
        val capturedSubs: List<String>,
        val observedRequests: List<String>
    )

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffVidrockFallback(
        pageUrl: String,
        timeoutMs: Long = 30_000L
    ): VnWebSniffResult {
        return suspendCoroutine { continuation ->
            val activity = try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            }
            val appCtx = activity?.applicationContext ?: activity ?: runCatching {
                val at = Class.forName("android.app.ActivityThread")
                at.getMethod("currentApplication").invoke(null) as? Context
            }.getOrNull()

            if (appCtx == null) {
                continuation.resume(VnWebSniffResult(emptyList(), emptyList(), emptyList()))
                return@suspendCoroutine
            }

            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                val webView = try {
                    WebView(appCtx)
                } catch (_: Exception) {
                    continuation.resume(VnWebSniffResult(emptyList(), emptyList(), emptyList()))
                    return@post
                }

                var finished = false
                var graceScheduled = false
                val w = 1080
                val h = 1920

                val capturedStreams = linkedSetOf<String>()
                val capturedSubs = linkedSetOf<String>()
                val observedRequests = linkedSetOf<String>()

                val streamRegex = Regex("""(?i)(\.m3u8(?:$|[?#])|\.mp4(?:$|[?#])|\.mpd(?:$|[?#])|bigtits\.m3u8|master\.m3u8|master\.txt)""")
                val assetIgnoreRegex = Regex("""(?i)\.(?:css|js|png|jpe?g|gif|svg|ico|woff2?|ttf|wasm|ts)(?:$|[?#])""")
                val subRegex = Regex("""(?i)\.(?:vtt|srt)(?:$|[?#])""")

                var timeoutTask: Runnable? = null
                var graceTask: Runnable? = null

                fun complete() {
                    if (finished) return
                    finished = true
                    timeoutTask?.let(mainHandler::removeCallbacks)
                    graceTask?.let(mainHandler::removeCallbacks)

                    val streams = synchronized(capturedStreams) { capturedStreams.toList() }
                    val subs = synchronized(capturedSubs) { capturedSubs.toList() }
                    val reqs = synchronized(observedRequests) { observedRequests.toList() }

                    try {
                        webView.stopLoading()
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView.destroy()
                    } catch (_: Exception) { }

                    continuation.resume(VnWebSniffResult(streams, subs, reqs))
                }

                fun scheduleGraceFinish() {
                    if (finished || graceScheduled) return
                    graceScheduled = true
                    graceTask = Runnable { complete() }
                    mainHandler.postDelayed(graceTask!!, 1800L)
                }

                timeoutTask = Runnable { complete() }

                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = userAgent
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false

                        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean = true
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http://") && !u.startsWith("https://")) return null

                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            val isMedia = !assetIgnoreRegex.containsMatchIn(u) && streamRegex.containsMatchIn(u)
                            if (isMedia || !u.contains("/seg/")) {
                                synchronized(observedRequests) {
                                    if (observedRequests.size < 80) observedRequests.add(u.take(200))
                                }
                            }

                            if (subRegex.containsMatchIn(u)) {
                                synchronized(capturedSubs) {
                                    if (capturedSubs.size < 20) capturedSubs.add(u)
                                }
                            }

                            if (isMedia) {
                                synchronized(capturedStreams) {
                                    if (capturedStreams.size < 15) capturedStreams.add(u)
                                }
                                mainHandler.post { scheduleGraceFinish() }
                            }
                            return null
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) { }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) { }
                    }

                    webView.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    webView.layout(0, 0, w, h)
                    webView.translationX = -4000f
                    try {
                        activity?.addContentView(webView, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) { }

                    timeoutTask?.let { mainHandler.postDelayed(it, timeoutMs) }
                    webView.loadUrl(pageUrl, mapOf("User-Agent" to userAgent, "Referer" to "$VIDROCK_BASE_URL/"))
                } catch (_: Exception) {
                    complete()
                }
            }
        }
    }

    // =========================================================================
    // loadLinks (Strictly Vidrock.net-only)
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        ClipboardLogger.clear()
        ClipboardLogger.logAndCopy("Start", "Vidnet loadLinks: $data (casting=$isCasting)")

        val ref = parseVnRef(data) ?: run {
            ClipboardLogger.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
            return false
        }

        if (ref.type == "tv" && (ref.season == null || ref.episode == null)) {
            ClipboardLogger.logAndCopy("Error", "TV series cần season và episode: $data")
            return false
        }

        val subPool = Executors.newFixedThreadPool(3)
        var emitted = 0
        var subCount = 0
        val emittedUrls = HashSet<String>()
        val seenSubs = HashSet<String>()

        try {
            val cachedMeta = metaCache[ref.id]
            var imdbId = cachedMeta?.imdbId?.takeIf { it.isNotBlank() } ?: imdbCache[ref.id].orEmpty()
            var metaTitle = cachedMeta?.title?.takeIf { it.isNotBlank() }
            var metaYear = cachedMeta?.year

            if (imdbId.isBlank() || metaTitle.isNullOrBlank()) {
                val resolved = VidnetSubtitles.resolveMetaFromTmdb(
                    subHttpClient,
                    ref.id.toString(),
                    metaTitle,
                    ref.type == "tv"
                )
                if (imdbId.isBlank() && !resolved.first.isNullOrBlank()) {
                    imdbId = resolved.first.orEmpty()
                }
                if (metaTitle.isNullOrBlank()) metaTitle = resolved.second
                if (metaYear == null) metaYear = resolved.third
                if (imdbId.startsWith("tt")) imdbCache[ref.id] = imdbId
            }

            // 1. Chạy song song OpenSubtitles (2 VI + 1 EN) & SubDL (2 VI + 1 EN) ngay từ đầu
            val extSubFutures = VidnetSubtitles.submitAll(
                subPool,
                subHttpClient,
                imdbId.takeIf { it.isNotBlank() },
                ref.id.toString(),
                metaTitle,
                metaYear,
                ref.season,
                ref.episode,
                ref.type == "tv"
            )

            // 2. Lấy phụ đề gốc Vidrock + các server stream Vidrock.net (không dùng server backup ngoài)
            val vidrockSubs = fetchVidrockSubtitles(ref)
            val apiSources = fetchVidrockApiSources(ref)

            // 3. Gom & sắp xếp phụ đề: Tiếng Việt (OpenSubs/SubDL + Vidrock) -> English -> ngôn ngữ khác
            val extSubs = VidnetSubtitles.collectAndSort(extSubFutures)
            for (sub in extSubs.filter { it.langCode == "vi" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for ((lbl, url) in vidrockSubs.filter { VidnetSubtitles.isVietnameseLabel(it.first) }) {
                if (seenSubs.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }
            for (sub in extSubs.filter { it.langCode == "en" }) {
                if (seenSubs.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for ((lbl, url) in vidrockSubs.filter { VidnetSubtitles.isEnglishLabel(it.first) }.take(2)) {
                if (seenSubs.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }
            val langCounts = HashMap<String, Int>()
            for ((lbl, url) in vidrockSubs.filter { !VidnetSubtitles.isVietnameseLabel(it.first) && !VidnetSubtitles.isEnglishLabel(it.first) }) {
                if (!seenSubs.add(url)) continue
                val normLang = lbl.lowercase().replace(Regex("""[\d\s\-_().:]+"""), "").take(10)
                val cnt = langCounts[normLang] ?: 0
                if (cnt >= 5) continue
                langCounts[normLang] = cnt + 1
                subtitleCallback.invoke(SubtitleFile(lbl, url))
                subCount++
            }
            if (subCount > 0) {
                ClipboardLogger.logAndCopy("Subtitles", "Đã nạp $subCount phụ đề (OpenSubs/SubDL + Vidrock)")
            }

            // 4. Kiểm tra và phát các luồng Vidrock.net
            for (src in apiSources) {
                if (probeAndEmitVidrockSource(src, emittedUrls, callback)) {
                    emitted++
                }
            }

            // 5. Fallback WebView chỉ khi API Vidrock trả về 0 luồng sống (chỉ sniff trên vidrock.net)
            if (emitted == 0) {
                val embedUrl = if (ref.type == "movie") {
                    "$VIDROCK_BASE_URL/movie/${ref.id}"
                } else {
                    "$VIDROCK_BASE_URL/tv/${ref.id}/${ref.season}/${ref.episode}"
                }
                val remMs = (80_000L - (SystemClock.elapsedRealtime() - startMs)).coerceIn(15_000L, 30_000L)
                ClipboardLogger.logAndCopy("WebView Fallback", "Thử sniff Vidrock (${remMs / 1000}s): $embedUrl")
                val sniff = sniffVidrockFallback(embedUrl, remMs)

                for (subUrl in sniff.capturedSubs) {
                    val norm = appendSubExtFragment(resolveHttpUrl(embedUrl, subUrl) ?: subUrl, "vtt")
                    if (seenSubs.add(norm)) {
                        subtitleCallback.invoke(SubtitleFile("Vidnet • VTT", norm))
                        subCount++
                    }
                }

                var idx = 1
                for (streamUrl in sniff.capturedStreams) {
                    val src = VnDecryptedSource(
                        serverName = "WebView #$idx",
                        url = streamUrl,
                        language = "Original audio",
                        flag = "",
                        type = if (streamUrl.contains(".mp4", ignoreCase = true)) "mp4" else "hls"
                    )
                    if (probeAndEmitVidrockSource(src, emittedUrls, callback)) {
                        emitted++
                        idx++
                    }
                }
            }
        } catch (e: Exception) {
            rethrowIfCancellation(e)
            ClipboardLogger.logAndCopy("Exception", "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            subPool.shutdownNow()
        }

        ClipboardLogger.logAndCopy(
            if (emitted > 0) "Done" else "Failed",
            "Đã nạp $emitted luồng phát & $subCount phụ đề từ Vidnet."
        )
        return emitted > 0
    }
}
