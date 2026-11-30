package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/** Lưu cấu hình Relay/Proxy & API phụ đề trong SharedPreferences của máy. */
object EmvPrefs {
    var ctx: Context? = null
    const val FILE = "emv_plugin"
    const val KEY_RELAY_URL = "emv_relay_url"
    const val KEY_PROXY_ADDR = "emv_proxy_addr"
    const val KEY_SUBDL_API = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    const val KEY_LANGS = "langs"

    fun init(context: Context) {
        ctx = context.applicationContext ?: context
    }

    fun getAppContext(): Context? =
        ctx ?: CommonActivity.activity?.let { it.applicationContext ?: it }

    fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun showSettings(c: Context) {
        val p = prefs(c)
        val pad = (16 * c.resources.displayMetrics.density).toInt()
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val fields = LinkedHashMap<String, EditText>()

        val info = TextView(c).apply {
            text = "Cấu hình EroticMV (eroticmv.com):\n" +
                "• Tự động trích xuất link VidoRev Base64 HLS/MP4 & vượt Cloudflare 403 bằng WebView.\n" +
                "• Tự động nạp 02 phụ đề Việt + 01 phụ đề Anh từ OpenSubtitles (không cần key) & SubDL."
            textSize = 12.5f
            setPadding(0, 0, 0, pad / 2)
        }
        box.addView(info)

        fun add(label: String, key: String, hintText: String, secret: Boolean = false, def: String = "") {
            box.addView(TextView(c).apply {
                text = label
                textSize = 13f
                setPadding(0, pad / 3, 0, 0)
            })
            val et = EditText(c).apply {
                hint = hintText
                setText(p.getString(key, def))
                isSingleLine = true
                if (secret) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                }
            }
            fields[key] = et
            box.addView(et)
        }

        add("Relay / Worker URL (tùy chọn khi bị chặn mạng):", KEY_RELAY_URL, "VD: https://my-relay.workers.dev/?url=")
        add("HTTP / SOCKS5 Proxy (host:port, tùy chọn):", KEY_PROXY_ADDR, "VD: 127.0.0.1:1080 hoặc socks://127.0.0.1:1080")
        add("SubDL API key (tùy chọn - subdl.com/panel/api):", KEY_SUBDL_API, "Dán SubDL API key...", secret = true)
        add("Ngôn ngữ phụ đề ưu tiên:", KEY_LANGS, "vi,en", def = "vi,en")

        AlertDialog.Builder(c)
            .setTitle("Cài đặt EroticMV (Proxy & Phụ đề)")
            .setView(ScrollView(c).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                val ed = p.edit()
                fields.forEach { (k, v) -> ed.putString(k, v.text.toString().trim()) }
                ed.apply()
                Toast.makeText(c, "Đã lưu cài đặt EroticMV", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }
}

/**
 * Tự động nạp 02 phụ đề Tiếng Việt + 01 phụ đề Tiếng Anh từ OpenSubtitles (REST + V3 Stremio) và SubDL.
 * Không bắt buộc nhập API key OpenSubtitles.
 */
object EmvSubs {
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )
    private val tmdbKeys = listOf(
        "c3d997893bf55c01f39f821b53781547",
        "439c478a771f35c05022f9feabcca01c",
        "8476a7ab80ad76f0936744df0430e67c"
    )
    @Volatile
    private var tmdbPrefer = 0
    private val imdbCache = ConcurrentHashMap<String, String>()

    private data class SubCandidate(
        val source: String,
        val langCode: String,
        val url: String,
        val releaseHint: String,
        val isHi: Boolean = false
    )

    private fun appendExtFragment(url: String, fmt: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass") || lower.contains(".ssa")) {
            return url
        }
        val cleanExt = when (fmt.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$cleanExt"
    }

    private suspend fun tmdbGet(path: String): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        for (k in tmdbHosts.indices) {
            val hi = (tmdbPrefer + k) % tmdbHosts.size
            val host = tmdbHosts[hi]
            for (apiKey in tmdbKeys) {
                val txt = runCatching {
                    app.get(
                        "$host$path${sep}api_key=$apiKey",
                        headers = mapOf("User-Agent" to UA, "Accept" to "application/json"),
                        timeout = 8L
                    ).text
                }.getOrNull()
                if (!txt.isNullOrBlank()) {
                    val obj = runCatching { JSONObject(txt) }.getOrNull()
                    if (obj != null && !obj.has("status_code")) {
                        tmdbPrefer = hi
                        return obj
                    }
                }
            }
        }
        return null
    }

    private suspend fun findImdbViaTmdb(title: String, year: Int?): Pair<Int, String> {
        val q = title.trim()
        if (q.isBlank()) return 0 to ""
        val key = "$q:${year ?: 0}"
        imdbCache[key]?.let { return 0 to it }
        val enc = URLEncoder.encode(q, "UTF-8")
        val withYear = if (year != null && year > 1900) tmdbGet("/search/movie?query=$enc&year=$year") else null
        val tmdbId = (withYear?.optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0).let {
            if (it > 0) it
            else tmdbGet("/search/movie?query=$enc")?.optJSONArray("results")?.optJSONObject(0)?.optInt("id", 0) ?: 0
        }
        if (tmdbId <= 0) return 0 to ""
        val ext = tmdbGet("/movie/$tmdbId?append_to_response=external_ids")
        val imdbId = ext?.optString("imdb_id", "")?.ifBlank {
            ext.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
        }?.trim().orEmpty()
        if (imdbId.startsWith("tt")) imdbCache[key] = imdbId
        return tmdbId to imdbId
    }

    private object SubdlLoopbackProxy {
        data class Entry(val zipUrl: String, val ua: String)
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

        fun register(zipUrl: String, ua: String): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 200) entries.clear()
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(zipUrl, ua)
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
                val best = collected.sortedBy {
                    val l = it.first.lowercase()
                    when {
                        l.endsWith(".srt") -> 0
                        l.endsWith(".vtt") -> 1
                        else -> 2
                    }
                }.first()
                val mime = if (best.first.lowercase().endsWith(".vtt")) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
                return mime to best.second
            }
            val head = zipBytes.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<!doctype", true) || head.startsWith("<html", true)) return null
            val mime = if (head.contains("WEBVTT", true)) "text/vtt; charset=utf-8" else "application/x-subrip; charset=utf-8"
            return mime to zipBytes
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

    private suspend fun queryOpenSubRest(imdbId: String, title: String): List<SubCandidate> {
        val headers = mapOf("User-Agent" to "trailers.to-UA", "X-User-Agent" to "trailers.to-UA")
        val cleanId = if (imdbId.startsWith("tt")) imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") } else ""
        val encQ = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        return listOf("vie" to "vi", "eng" to "en").amap { (subLang, code) ->
            val out = mutableListOf<SubCandidate>()
            runCatching {
                val url = if (cleanId.isNotBlank()) {
                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$subLang"
                } else {
                    "https://rest.opensubtitles.org/search/query-$encQ/sublanguageid-$subLang"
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
                    val direct = rawLink
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    out.add(
                        SubCandidate(
                            "OpenSubtitles",
                            code,
                            appendExtFragment(direct, item.optString("SubFormat", "srt")),
                            item.optString("MovieReleaseName", "").trim(),
                            item.optString("SubHearingImpaired", "0") == "1"
                        )
                    )
                }
            }
            out
        }.flatten()
    }

    private suspend fun queryOpenSubStremio(imdbId: String): List<SubCandidate> {
        if (!imdbId.startsWith("tt")) return emptyList()
        val out = mutableListOf<SubCandidate>()
        runCatching {
            val txt = app.get(
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json",
                headers = mapOf("User-Agent" to UA),
                timeout = 8L
            ).text.trim()
            if (!txt.startsWith("{")) return@runCatching
            val arr = JSONObject(txt).optJSONArray("subtitles") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subUrl = obj.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val l = obj.optString("lang", "").lowercase()
                val rel = obj.optString("releaseGroup", obj.optString("movieReleaseName", "")).trim()
                when {
                    l == "vie" || l == "vi" -> out.add(SubCandidate("OpenSubtitles-V3", "vi", appendExtFragment(subUrl, "srt"), rel))
                    l == "eng" || l == "en" -> out.add(SubCandidate("OpenSubtitles-V3", "en", appendExtFragment(subUrl, "srt"), rel))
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
        apiKey: String
    ): List<SubCandidate> {
        if (apiKey.isBlank()) return emptyList()
        val encKey = URLEncoder.encode(apiKey, "UTF-8")
        val idParam = when {
            imdbId.startsWith("tt") -> "imdb_id=${URLEncoder.encode(imdbId, "UTF-8")}"
            tmdbId > 0 -> "tmdb_id=$tmdbId"
            else -> "film_name=${URLEncoder.encode(title, "UTF-8")}" + if (year != null) "&year=$year" else ""
        }
        val queryUrl = "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=movie&languages=VI,EN"
        val out = mutableListOf<SubCandidate>()
        runCatching {
            val resp = app.get(queryUrl, headers = mapOf("User-Agent" to UA, "Accept" to "application/json"), timeout = 10L)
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
            for ((code, list) in listOf(
                "vi" to viItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(3),
                "en" to enItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(2)
            )) {
                for (item in list) {
                    val rawPath = item.optString("url", "").trim()
                    if (rawPath.isBlank()) continue
                    val fullZipUrl = when {
                        rawPath.startsWith("http", true) -> rawPath
                        rawPath.startsWith("/") -> "https://dl.subdl.com$rawPath"
                        else -> "https://dl.subdl.com/$rawPath"
                    }
                    val proxyUrl = SubdlLoopbackProxy.register(fullZipUrl, UA) ?: continue
                    out.add(
                        SubCandidate(
                            "SubDL",
                            code,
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

    suspend fun fetchExact(
        imdbIdInput: String,
        title: String,
        year: Int?,
        callback: (SubtitleFile) -> Unit
    ): Int {
        var imdbId = imdbIdInput.trim().takeIf { it.startsWith("tt") } ?: ""
        var tmdbId = 0
        if (imdbId.isBlank() && title.isNotBlank()) {
            val pair = findImdbViaTmdb(title, year)
            tmdbId = pair.first
            imdbId = pair.second
        }
        val subdlKey = EmvPrefs.getAppContext()?.let {
            runCatching { EmvPrefs.prefs(it).getString(EmvPrefs.KEY_SUBDL_API, "")?.trim() ?: "" }.getOrDefault("")
        }.orEmpty()

        EmvLog.logAndCopy("SubLookup", "Title='$title' IMDb=${imdbId.ifBlank { "none" }} SubDL=${if (subdlKey.isNotBlank()) "ON" else "OFF"}")

        val rawCandidates = listOf(0, 1, 2).amap { idx ->
            when (idx) {
                0 -> queryOpenSubRest(imdbId, title)
                1 -> queryOpenSubStremio(imdbId)
                else -> querySubdl(tmdbId, imdbId, title, year, subdlKey)
            }
        }.flatten()

        val seenUrls = HashSet<String>()
        val deduped = rawCandidates.filter { seenUrls.add(it.url) }

        val viAll = deduped.filter { it.langCode == "vi" }.sortedBy { if (it.isHi) 1 else 0 }
        val selectedVi = mutableListOf<SubCandidate>()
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
            callback.invoke(SubtitleFile("Tiếng Việt #${idx + 1} • ${cand.source}$hint", cand.url))
            count++
        }
        for (cand in selectedEn) {
            val hint = if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(24)})" else ""
            callback.invoke(SubtitleFile("English #1 • ${cand.source}$hint", cand.url))
            count++
        }
        EmvLog.logAndCopy("Subtitles", "Đã tự động nạp ${selectedVi.size}/2 VI + ${selectedEn.size}/1 EN")
        return count
    }
}
