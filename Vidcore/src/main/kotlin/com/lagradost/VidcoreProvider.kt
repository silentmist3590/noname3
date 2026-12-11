package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class VidcoreProvider : MainAPI() {
    override var mainUrl = "https://vidcore.org"
    override var name = "Vidcore"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    companion object {
        // Có thể dán sẵn API Key SubDL miễn phí (lấy tại https://subdl.com/panel/api)
        // Hoặc nhập trực tiếp trong mục Cài đặt Plugin (biểu tượng bánh răng) trên CloudStream
        private const val DEFAULT_SUBDL_API_KEY = ""
    }

    // User-Agent Chrome chuẩn
    private val ua =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    // TMDB Proxy + Fallback Hosts chống chặn DNS
    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )
    private var tmdbPrefer = 0

    private val tmdbKeys = listOf(
        "c3d997893bf55c01f39f821b53781547",
        "439c478a771f35c05022f9feabcca01c",
        "8476a7ab80ad76f0936744df0430e67c"
    )

    private val tmdbBearerToken =
        "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJiYmYxODFkOTRiMzk2MTg1ZDBhYmQ5NzA5M2ZkNDhlMCIsIm5iZiI6MTY5MjUzNzk2MS45MTgwMDAyLCJzdWIiOiI2NGUyMTQ2OTM3MTA5NzAxMWM1NDk3YjgiLCJzY29wZXMiOlsiYXBpX3JlYWQiXSwidmVyc2lvbiI6MX0.t4GsujVl9LceOrnPmx-WDdncTSAx60QBLAoaiuTCvXI"

    private val imdbCache = ConcurrentHashMap<Int, String>()

    // Chặn quảng cáo/popunder trên vidcore.org & player nhúng
    private val blockedWebViewDomains = listOf(
        "/ads/open-evasion.js", "/ads/bf/", "/ads/go.php", "/ads/tag.php",
        "1xbet-official.wiki", "afders.org", "adsco.re", "antiadblocksystems.com",
        "d3cod80thn7qnd.cloudfront.net", "kgkjwsubad.com", "ijysugjcq.com", "nzsmartfl.com",
        "effectivecpmnetwork.com", "reavy",
        "benchform.org", "apiguinee.org", "static.nresystems.com",
        "anemonytahua.com", "yxnjqmjye2e7778pio1.rest", "3hxoppqji4etwm1r4.cfd",
        "secutorlunts.cfd", "googletagmanager.com", "google-analytics.com",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
        "adsterra.com", "adcash.com", "rtmark.net", "histats.com",
        "acscdn.com", "disable-devtool"
    )

    private val httpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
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

    private suspend fun tmdbGet(path: String): JSONObject? {
        val sep = if (path.contains("?")) "&" else "?"
        for (k in tmdbHosts.indices) {
            val hi = (tmdbPrefer + k) % tmdbHosts.size
            val host = tmdbHosts[hi]

            for (apiKey in tmdbKeys) {
                val url = "$host$path${sep}api_key=$apiKey"
                val res = runCatching {
                    app.get(
                        url,
                        headers = mapOf(
                            "User-Agent" to ua,
                            "Accept" to "application/json"
                        ),
                        timeout = 10L
                    ).text
                }.getOrNull()

                if (!res.isNullOrBlank()) {
                    val json = runCatching { JSONObject(res) }.getOrNull()
                    if (json != null && !json.has("status_code")) {
                        tmdbPrefer = hi
                        return json
                    }
                    if (json?.optInt("status_code") == 34) return null
                }
            }

            val bearerRes = runCatching {
                app.get(
                    "$host$path",
                    headers = mapOf(
                        "User-Agent" to ua,
                        "Authorization" to "Bearer $tmdbBearerToken",
                        "Accept" to "application/json"
                    ),
                    timeout = 10L
                ).text
            }.getOrNull()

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
        val dataUrl = "vidcore:$type:$id"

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
        val items = mutableListOf<SearchResponse>()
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
        val items = mutableListOf<SearchResponse>()
        for (i in 0 until results.length()) {
            val obj = results.optJSONObject(i) ?: continue
            toSearchResponse(obj)?.let { items.add(it) }
        }
        return items
    }

    // =========================================================================
    // Load Details (Movie / TV Series) - Tương thích CloudStream 4.5.2 (No rating/score)
    // =========================================================================

    private data class MediaRef(val type: String, val tmdbId: Int, val season: Int?, val episode: Int?)

    private fun parseRef(input: String): MediaRef? {
        Regex("""vidcore:(movie|tv):(\d+)(?::(\d+):(\d+))?""").find(input)?.let { m ->
            val id = m.groupValues[2].toIntOrNull() ?: return null
            return MediaRef(
                type = m.groupValues[1],
                tmdbId = id,
                season = m.groupValues[3].toIntOrNull(),
                episode = m.groupValues[4].toIntOrNull()
            )
        }

        Regex("""/(?:embed/)?(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""").find(input)?.let { m ->
            val id = m.groupValues[2].toIntOrNull() ?: return null
            return MediaRef(
                type = m.groupValues[1],
                tmdbId = id,
                season = m.groupValues[3].toIntOrNull(),
                episode = m.groupValues[4].toIntOrNull()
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
                    episode = j.optInt("e", 0).takeIf { it > 0 }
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
        val year = parseYear(objDate(json, isTv))

        val genres = mutableListOf<String>()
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

        val canonical = "vidcore:${ref.type}:$tmdbId"

        if (!isTv) {
            val runtime = json.optInt("runtime", 0).takeIf { it > 0 }
            return newMovieLoadResponse(title, canonical, TvType.Movie, canonical) {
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
            val seasonNums = mutableListOf<Int>()
            for (i in 0 until seasonsJson.length()) {
                val s = seasonsJson.optJSONObject(i) ?: continue
                val sn = s.optInt("season_number", -1)
                val ec = s.optInt("episode_count", 0)
                if (sn > 0 && ec > 0) seasonNums.add(sn)
            }
            seasonNums.sort()

            val episodes = seasonNums.amap { sNum ->
                val list = mutableListOf<Episode>()
                runCatching {
                    val sJson = tmdbGet("/tv/$tmdbId/season/$sNum")
                    val epArray = sJson?.optJSONArray("episodes") ?: JSONArray()
                    for (ei in 0 until epArray.length()) {
                        val ep = epArray.optJSONObject(ei) ?: continue
                        val epNum = ep.optInt("episode_number", ei + 1)
                        val epName = ep.optString("name", "Episode $epNum")
                        val still = proxyImage(ep.optString("still_path", ""), "w300").ifBlank { null }
                        val epPlot = ep.optString("overview", "")
                        list.add(
                            newEpisode("vidcore:tv:$tmdbId:$sNum:$epNum") {
                                this.name = epName
                                this.season = sNum
                                this.episode = epNum
                                this.posterUrl = still
                                this.description = epPlot
                            }
                        )
                    }
                }
                list
            }.flatten()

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

    private fun objDate(json: JSONObject, isTv: Boolean): String =
        json.optString(if (isTv) "first_air_date" else "release_date", "")

    // =========================================================================
    // Subtitle List: OpenSubtitles & SubDL (Chỉ hiển thị danh sách, không tải sẵn)
    // =========================================================================

    private data class SubtitleCandidate(
        val source: String,
        val langLabel: String,
        val url: String,
        val releaseHint: String
    )

    private fun resolveAppContext(): Context? {
        VidcoreSubtitleStore.getAppContext()?.let { return it }
        CommonActivity.activity?.let { return it.applicationContext ?: it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val method = at.getMethod("currentApplication")
            method.invoke(null) as? Context
        }.getOrNull()
    }

    private fun resolveSubdlApiKey(ctx: Context?): String {
        val saved = ctx?.let {
            runCatching {
                it.getSharedPreferences(VidcoreSubtitleStore.PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(VidcoreSubtitleStore.KEY_SUBDL_API, "")?.trim() ?: ""
            }.getOrDefault("")
        } ?: ""
        return saved.ifBlank { DEFAULT_SUBDL_API_KEY.trim() }
    }

    private fun appendSubExtFragment(url: String, formatHint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass") || lower.contains(".ssa")) {
            return url
        }
        val cleanExt = when (formatHint.lowercase()) {
            "vtt", "webvtt" -> "vtt"
            "ass" -> "ass"
            "ssa" -> "ssa"
            else -> "srt"
        }
        return "$url#file.$cleanExt"
    }

    // Proxy HTTP nội bộ (chỉ tải & giải nén .zip SubDL khi người dùng thực sự chọn xem phụ đề đó)
    private object SubdlLoopbackProxy {
        data class Entry(
            val zipUrl: String,
            val isTv: Boolean,
            val season: Int?,
            val episode: Int?,
            val ua: String
        )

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

        fun register(
            zipUrl: String,
            isTv: Boolean,
            season: Int?,
            episode: Int?,
            ua: String
        ): String? {
            val p = ensureStarted()
            if (p <= 0) return null
            if (entries.size > 200) entries.clear()
            val token = seq.incrementAndGet().toString()
            entries[token] = Entry(
                zipUrl = zipUrl,
                isTv = isTv,
                season = season,
                episode = episode,
                ua = ua
            )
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
                val rawPath = parts.getOrNull(1) ?: ""
                val token = Regex("""/subdl/(\d+)\.srt""").find(rawPath)?.groupValues?.getOrNull(1)
                val entry = token?.let { entries[it] }

                val out = socket.getOutputStream()
                if (token == null || entry == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val resolved = memCache[token] ?: fetchAndUnzip(entry)?.also { res ->
                    if (memCache.size >= 12) memCache.clear()
                    memCache[token] = res
                }

                if (resolved == null) {
                    out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }

                val (mime, bytes) = resolved
                val header = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $mime\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(header.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    out.write(bytes)
                }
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

                val best = collected.sortedWith(
                    compareBy<Pair<String, ByteArray>>(
                        { if (entry.isTv && !matchesEpisodeHint(it.first, entry.season, entry.episode)) 1 else 0 },
                        {
                            val l = it.first.lowercase()
                            when {
                                l.endsWith(".srt") -> 0
                                l.endsWith(".vtt") -> 1
                                else -> 2
                            }
                        }
                    )
                ).first()

                val mime = if (best.first.lowercase().endsWith(".vtt")) {
                    "text/vtt; charset=utf-8"
                } else {
                    "application/x-subrip; charset=utf-8"
                }
                return mime to best.second
            }

            val head = zipBytes.take(150).toByteArray().toString(Charsets.UTF_8).trimStart()
            if (head.startsWith("<!doctype", ignoreCase = true) || head.startsWith("<html", ignoreCase = true)) {
                return null
            }
            val mime = if (head.contains("WEBVTT", ignoreCase = true)) {
                "text/vtt; charset=utf-8"
            } else {
                "application/x-subrip; charset=utf-8"
            }
            return mime to zipBytes
        }

        private fun matchesEpisodeHint(fileName: String, season: Int?, episode: Int?): Boolean {
            if (season == null || episode == null) return true
            val lower = fileName.lowercase()
            val s2 = season.toString().padStart(2, '0')
            val e2 = episode.toString().padStart(2, '0')
            return listOf(
                "s${s2}e${e2}", "s${season}e${e2}", "s${s2}e${episode}",
                "${season}x${e2}", "${s2}x${e2}", "episode.${e2}", "episode_${e2}", "ep${e2}"
            ).any { lower.contains(it) }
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
                            current = if (loc.startsWith("http", ignoreCase = true)) loc else URL(URL(current), loc).toString()
                            continue
                        }
                    }
                    if (code in 200..299) {
                        return conn.inputStream.use { it.readBytes() }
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
    }

    private suspend fun queryOpenSubtitlesRest(ref: MediaRef, imdbId: String): List<SubtitleCandidate> {
        if (imdbId.isBlank()) return emptyList()
        val cleanId = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
        val headers = mapOf(
            "User-Agent" to "trailers.to-UA",
            "X-User-Agent" to "trailers.to-UA"
        )

        return listOf("vie" to "Vietnamese", "eng" to "English").amap { (langCode, langFallback) ->
            val out = mutableListOf<SubtitleCandidate>()
            runCatching {
                val url = if (ref.type == "tv" && ref.season != null && ref.episode != null) {
                    "https://rest.opensubtitles.org/search/episode-${ref.episode}/imdbid-$cleanId/season-${ref.season}/sublanguageid-$langCode"
                } else {
                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$langCode"
                }
                val res = app.get(url, headers = headers, timeout = 8L).text.trim()
                if (!res.startsWith("[")) return@runCatching
                val arr = JSONArray(res)

                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedBy { obj ->
                        when (obj.optString("SubFormat", "").lowercase()) {
                            "srt", "vtt" -> 0
                            else -> 1
                        }
                    }

                for (item in items.take(6)) {
                    val rawLink = item.optString("SubDownloadLink", "").trim()
                    if (!rawLink.startsWith("http")) continue
                    val directLink = rawLink
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    val subFmt = item.optString("SubFormat", "srt")
                    val finalLink = appendSubExtFragment(directLink, subFmt)
                    val langName = item.optString("LanguageName", langFallback).trim()
                    val relName = item.optString("MovieReleaseName", "").trim()
                    out.add(
                        SubtitleCandidate(
                            source = "OpenSubtitles",
                            langLabel = langName,
                            url = finalLink,
                            releaseHint = relName
                        )
                    )
                }
            }
            out
        }.flatten()
    }

    private suspend fun queryOpenSubtitlesStremio(ref: MediaRef, imdbId: String): List<SubtitleCandidate> {
        if (imdbId.isBlank()) return emptyList()
        val url = if (ref.type == "tv") {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:$s:$e.json"
        } else {
            "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
        }

        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val text = app.get(url, headers = mapOf("User-Agent" to ua), timeout = 8L).text.trim()
            if (!text.startsWith("{")) return@runCatching
            val arr = JSONObject(text).optJSONArray("subtitles") ?: return@runCatching

            val viList = mutableListOf<SubtitleCandidate>()
            val enList = mutableListOf<SubtitleCandidate>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val subUrl = obj.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val l = obj.optString("lang", "").lowercase()
                val rel = obj.optString("releaseGroup", "").ifBlank {
                    obj.optString("movieReleaseName", "")
                }.trim()
                val finalUrl = appendSubExtFragment(subUrl, "srt")
                when {
                    l == "vie" || l == "vi" -> if (viList.size < 5) {
                        viList.add(SubtitleCandidate("OpenSubtitles-V3", "Vietnamese", finalUrl, rel))
                    }
                    l == "eng" || l == "en" -> if (enList.size < 5) {
                        enList.add(SubtitleCandidate("OpenSubtitles-V3", "English", finalUrl, rel))
                    }
                }
            }
            out.addAll(viList)
            out.addAll(enList)
        }
        return out
    }

    private suspend fun querySubdl(ref: MediaRef, imdbId: String, apiKey: String): List<SubtitleCandidate> {
        if (apiKey.isBlank()) return emptyList()
        val encKey = URLEncoder.encode(apiKey, "UTF-8")
        val idParam = if (imdbId.startsWith("tt")) {
            "imdb_id=${URLEncoder.encode(imdbId, "UTF-8")}"
        } else {
            "tmdb_id=${ref.tmdbId}"
        }
        val queryUrl = if (ref.type == "tv") {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=tv&season_number=$s&episode_number=$e&languages=VI,EN"
        } else {
            "https://api.subdl.com/api/v1/subtitles?api_key=$encKey&$idParam&type=movie&languages=VI,EN"
        }

        val out = mutableListOf<SubtitleCandidate>()
        runCatching {
            val resp = app.get(
                queryUrl,
                headers = mapOf("User-Agent" to ua, "Accept" to "application/json"),
                timeout = 10L
            )
            if (resp.code !in 200..299) {
                ClipboardLogger.logAndCopy("SubDL", "HTTP ${resp.code}: ${resp.text.take(150)}")
                return@runCatching
            }
            val json = JSONObject(resp.text)
            if (!json.optBoolean("status", false)) {
                ClipboardLogger.logAndCopy("SubDL", "API status=false: ${json.optString("error")}")
                return@runCatching
            }
            val subs = json.optJSONArray("subtitles") ?: return@runCatching

            val viItems = mutableListOf<JSONObject>()
            val enItems = mutableListOf<JSONObject>()
            for (i in 0 until subs.length()) {
                val obj = subs.optJSONObject(i) ?: continue
                val l = obj.optString("language", "").lowercase()
                if (l.contains("vietnam") || l == "vi" || l == "vie") {
                    viItems.add(obj)
                } else if (l.contains("english") || l == "en" || l == "eng") {
                    enItems.add(obj)
                }
            }

            // Ưu tiên bản không Hearing Impaired trước
            val sortedVi = viItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(5)
            val sortedEn = enItems.sortedBy { if (it.optBoolean("hi", false)) 1 else 0 }.take(5)

            for ((langName, list) in listOf("Vietnamese" to sortedVi, "English" to sortedEn)) {
                for (item in list) {
                    val rawPath = item.optString("url", "").trim()
                    if (rawPath.isBlank()) continue
                    val fullZipUrl = when {
                        rawPath.startsWith("http", ignoreCase = true) -> rawPath
                        rawPath.startsWith("/") -> "https://dl.subdl.com$rawPath"
                        else -> "https://dl.subdl.com/$rawPath"
                    }
                    // Đăng ký link qua proxy nội bộ (chỉ giải nén khi người dùng bấm chọn sub)
                    val proxyUrl = SubdlLoopbackProxy.register(
                        fullZipUrl,
                        ref.type == "tv",
                        ref.season,
                        ref.episode,
                        ua
                    ) ?: continue
                    val release = item.optString("release_name", "").ifBlank {
                        item.optString("name", "")
                    }.trim()
                    out.add(
                        SubtitleCandidate(
                            source = "SubDL",
                            langLabel = langName,
                            url = proxyUrl,
                            releaseHint = release
                        )
                    )
                }
            }
        }.onFailure { ex ->
            ClipboardLogger.logAndCopy("SubDL Err", "${ex.message}")
        }
        return out
    }

    private suspend fun fetchSubtitleList(
        ref: MediaRef,
        imdbId: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ): Int {
        val ctx = resolveAppContext()
        val subdlKey = resolveSubdlApiKey(ctx)

        // Gọi song song OpenSubtitles REST + OpenSubtitles V3 + SubDL API
        val candidates = listOf(0, 1, 2).amap { idx ->
            when (idx) {
                0 -> queryOpenSubtitlesRest(ref, imdbId)
                1 -> queryOpenSubtitlesStremio(ref, imdbId)
                else -> querySubdl(ref, imdbId, subdlKey)
            }
        }.flatten()

        val seenUrls = HashSet<String>()
        var count = 0
        for (cand in candidates) {
            if (!seenUrls.add(cand.url)) continue
            val label = "${cand.langLabel} • ${cand.source}" +
                (if (cand.releaseHint.isNotBlank()) " (${cand.releaseHint.take(28)})" else "")
            subtitleCallback.invoke(SubtitleFile(label, cand.url))
            count++
        }

        val srcInfo = if (subdlKey.isNotBlank()) "OpenSubtitles + SubDL" else "OpenSubtitles"
        ClipboardLogger.logAndCopy("Subtitles", "Đã nạp danh sách $count phụ đề ($srcInfo)")
        return count
    }

    // =========================================================================
    // Proxy HTTP nội bộ 127.0.0.1 khắc phục lỗi ExoPlayer 2001 & 2004
    // =========================================================================

    private object VidcoreLocalProxy {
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
        var defaultReferer: String = "https://vidcore.org/"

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

        private val hostWinningMode = ConcurrentHashMap<String, Int>()
        private val loggedErrKeys = Collections.synchronizedSet(LinkedHashSet<String>())

        fun clearRuntimeLogs() {
            loggedErrKeys.clear()
            hostWinningMode.clear()
        }

        fun ensureClients(primary: OkHttpClient) {
            if (clients.isNotEmpty()) return
            val streamingMain = primary.newBuilder()
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val http11Fallback = primary.newBuilder()
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
                .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            clients = listOf(streamingMain, http11Fallback)
        }

        fun seedPlaylist(requestUrl: String, finalUrl: String, bytes: ByteArray) {
            if (bytes.isEmpty() || bytes.size > 2_097_152) return
            val txt = stripBomAndLeading(String(bytes, Charsets.UTF_8))
            if (!txt.startsWith("#EXTM3U") && !txt.contains("<MPD", ignoreCase = true)) return
            val isStaticOrVod = txt.contains("#EXT-X-STREAM-INF", true) ||
                txt.contains("#EXT-X-ENDLIST", true) ||
                txt.contains("<MPD", true)
            val ttl = if (isStaticOrVod) VOD_PLAYLIST_CACHE_TTL_MS else PLAYLIST_CACHE_TTL_MS
            val cleanReq = requestUrl.substringBefore('#')
            val cleanFin = finalUrl.substringBefore('#').ifBlank { cleanReq }
            val entry = CachedPlaylist(System.currentTimeMillis(), ttl, cleanFin, bytes)
            synchronized(playlistCache) {
                playlistCache[cleanReq] = entry
                if (cleanFin != cleanReq) {
                    playlistCache[cleanFin] = entry
                }
            }
        }

        private fun logProxyFail(tag: String, code: Int, url: String, detail: String = "") {
            val key = "$tag:$code:${url.take(96)}"
            if (loggedErrKeys.size < 8 && loggedErrKeys.add(key)) {
                val extra = if (detail.isNotBlank()) " ($detail)" else ""
                ClipboardLogger.logAndCopy("ProxyErr", "$tag HTTP $code$extra -> ${url.take(120)}")
            }
        }

        fun ensureStarted(): Int = synchronized(this) {
            server?.let { if (!it.isClosed) return it.localPort }
            return runCatching {
                val s = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
                val exec = Executors.newFixedThreadPool(6) { r ->
                    Thread(r, "Vidcore-LocalProxy").apply { isDaemon = true }
                }
                server = s
                pool = exec
                Thread {
                    while (!s.isClosed) {
                        try {
                            val c = s.accept()
                            exec.execute { handle(c) }
                        } catch (_: Throwable) {
                            if (s.isClosed) break
                        }
                    }
                }.apply {
                    name = "Vidcore-ProxyAccept"
                    isDaemon = true
                    start()
                }
                s.localPort
            }.getOrDefault(-1)
        }

        fun registerHeaders(headers: Map<String, String>): String {
            val key = "h${headerCounter.incrementAndGet()}"
            synchronized(headerStore) {
                headerStore[key] = headers.toMap()
            }
            return key
        }

        private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

        private fun isPlaylistUrl(u: String): Boolean {
            val lower = u.substringBefore('?').substringBefore('#').lowercase()
            return lower.endsWith(".m3u8") ||
                lower.endsWith("master.txt") ||
                lower.endsWith("playlist.txt") ||
                lower.contains("chunklist")
        }

        fun wrap(
            url: String,
            playlist: Boolean = isPlaylistUrl(url),
            ref: String = defaultReferer,
            hk: String = "",
            raw: Boolean = false
        ): String {
            val p = ensureStarted()
            if (p <= 0) return url
            val cleanUrl = url.substringBefore('#')
            val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
            val rawPart = if (raw) "&raw=1" else ""
            return "http://127.0.0.1:$p/" + (if (playlist) "p.m3u8" else "seg") + "?u=" + enc(cleanUrl) + "&r=" + enc(ref) + hkPart + rawPart
        }

        fun wrapDash(url: String, ref: String = defaultReferer, hk: String = ""): String {
            val p = ensureStarted()
            if (p <= 0) return url
            val cleanUrl = url.substringBefore('#')
            val hkPart = if (hk.isNotBlank()) "&hk=${enc(hk)}" else ""
            return "http://127.0.0.1:$p/p.mpd?u=" + enc(cleanUrl) + "&r=" + enc(ref) + hkPart
        }

        private fun abs(base: String, u: String): String {
            val cleanBase = base.substringBefore('#')
            val clean = u.trim().replace("\\/", "/").replace(" ", "%20")
            if (clean.startsWith("http", ignoreCase = true)) return clean
            if (clean.startsWith("//")) return "https:$clean"
            val resolved = runCatching { URI(cleanBase).resolve(clean).toString() }.getOrNull()
            if (!resolved.isNullOrBlank() && resolved.startsWith("http", ignoreCase = true)) return resolved
            val origin = Regex("""^(https?://[^/]+)""").find(cleanBase)?.groupValues?.getOrNull(1) ?: return clean
            return if (clean.startsWith("/")) origin + clean else cleanBase.substringBeforeLast('/') + "/" + clean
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
            val baseRe = Regex("""(<BaseURL[^>]*>)([^<]+)(</BaseURL>)""", RegexOption.IGNORE_CASE)
            return baseRe.replace(cleanXml) { m ->
                val absBase = abs(finalUrl, m.groupValues[2].trim())
                "${m.groupValues[1]}$absBase${m.groupValues[3]}"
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

        private fun isDisallowedBrowserHeader(name: String): Boolean {
            val low = name.lowercase()
            return low == "accept-encoding" ||
                low == "host" ||
                low == "connection" ||
                low == "content-length" ||
                low == "range" ||
                low == "if-modified-since" ||
                low == "if-none-match" ||
                low == "x-requested-with" ||
                low == "upgrade-insecure-requests" ||
                low.startsWith("sec-fetch-") ||
                low.startsWith("sec-ch-ua")
        }

        private fun hostOf(url: String): String =
            runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

        private fun buildSanitizedHeaders(
            url: String,
            stored: Map<String, String>?,
            ref: String,
            rangeHeader: String?
        ): Map<String, String> {
            val reqHeaders = LinkedHashMap<String, String>()
            reqHeaders["User-Agent"] = ua
            if (ref.startsWith("http")) reqHeaders["Referer"] = ref
            val urlHost = hostOf(url)
            val refHost = hostOf(ref)

            stored?.forEach { (k, v) ->
                if (v.isBlank() || isDisallowedBrowserHeader(k)) return@forEach
                if (k.equals("Cookie", ignoreCase = true) && urlHost.isNotBlank() && refHost.isNotBlank() && urlHost != refHost) {
                    return@forEach
                }
                reqHeaders[k] = v
            }

            if (reqHeaders.keys.none { it.equals("Accept", ignoreCase = true) }) {
                reqHeaders["Accept"] = "*/*"
            }

            val dynamicCookie = runCatching { CookieManager.getInstance().getCookie(url) ?: "" }.getOrDefault("")
            if (dynamicCookie.isNotEmpty()) {
                reqHeaders["Cookie"] = dynamicCookie
            }

            if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
                reqHeaders["Range"] = rangeHeader
            }
            return reqHeaders
        }

        private fun executeUpstream(
            url: String,
            baseHeaders: Map<String, String>,
            method: String,
            rangeHeader: String?
        ): okhttp3.Response? {
            val activeClients = clients.ifEmpty { listOf(app.baseClient) }
            val urlHost = hostOf(url)
            val targetOrigin = Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
            val effUa = baseHeaders["User-Agent"]?.takeIf { it.isNotBlank() } ?: ua
            val effRef = baseHeaders["Referer"]?.takeIf { it.startsWith("http") }
            val refOrigin = effRef?.let {
                Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)
            }
            val dynamicCookie = runCatching { CookieManager.getInstance().getCookie(url) ?: "" }.getOrDefault("")

            fun addRange(m: LinkedHashMap<String, String>): LinkedHashMap<String, String> {
                if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
                    m["Range"] = rangeHeader
                }
                return m
            }

            val rawModes = ArrayList<Pair<Int, Map<String, String>>>(5)
            rawModes.add(0 to baseHeaders)
            if (refOrigin != null) {
                rawModes.add(1 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", "$refOrigin/")
                    put("Origin", refOrigin)
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            if (effRef != null) {
                rawModes.add(2 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", effRef)
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            if (targetOrigin != null) {
                rawModes.add(3 to addRange(LinkedHashMap<String, String>().apply {
                    put("User-Agent", effUa)
                    put("Accept", "*/*")
                    put("Referer", "$targetOrigin/")
                    if (dynamicCookie.isNotEmpty()) put("Cookie", dynamicCookie)
                }))
            }
            rawModes.add(4 to addRange(LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                put("Accept", "*/*")
            }))

            val preferredMode = if (urlHost.isNotBlank()) hostWinningMode[urlHost] else null
            val orderedModes = if (preferredMode != null) {
                rawModes.sortedBy { if (it.first == preferredMode) 0 else 1 }
            } else {
                rawModes
            }

            var lastResp: okhttp3.Response? = null
            var lastErr = ""
            val retryableCodes = setOf(400, 401, 403, 406, 412, 429)
            val seenHdrMaps = HashSet<Map<String, String>>()

            for ((modeId, hdrSet) in orderedModes) {
                if (!seenHdrMaps.add(hdrSet)) continue
                for (client in activeClients) {
                    lastResp?.close()
                    lastResp = null
                    val callResult = runCatching {
                        val rb = Request.Builder().url(url)
                        if (method == "HEAD") rb.head() else rb.get()
                        hdrSet.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                        client.newCall(rb.build()).execute()
                    }
                    val resp = callResult.getOrNull()
                    if (resp != null) {
                        if (resp.code in 200..399) {
                            if (urlHost.isNotBlank()) hostWinningMode[urlHost] = modeId
                            return resp
                        }
                        lastResp = resp
                        if (resp.code !in retryableCodes) break
                    } else {
                        lastErr = callResult.exceptionOrNull()?.let { "${it.javaClass.simpleName}:${it.message}" }.orEmpty()
                    }
                }
                if (lastResp != null && lastResp.code !in retryableCodes) break
            }
            if (lastResp == null && lastErr.isNotBlank()) {
                logProxyFail("NET", 0, url, lastErr.take(80))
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
                val target = p["u"]?.takeIf { it.startsWith("http") } ?: run {
                    logProxyFail("BAD_URL", 400, raw)
                    out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val isLikelyM3u8 = raw.startsWith("/p.m3u8")
                val isLikelyMpd = raw.startsWith("/p.mpd")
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

                val effMethod = if (method == "HEAD" && !isManifest) "HEAD" else "GET"
                val effRange = if (isManifest) null else reqRange
                val reqHeaders = buildSanitizedHeaders(target, stored, ref, effRange)
                upstream = executeUpstream(target, reqHeaders, effMethod, effRange)
                if (upstream == null) {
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
                    (rCode == 206 || rContentLen > MAX_STREAM_IN_MEMORY || method == "HEAD" || isRawBin)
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

    // =========================================================================
    // WebView Sniffer chuyên biệt cho vidcore.org -> iframe #player (vidzen.fun)
    // =========================================================================

    private data class ProbeOutcome(
        val linkType: ExtractorLinkType?,
        val statusCode: Int,
        val workingHeaders: Map<String, String>,
        val finalUrl: String = "",
        val manifestBytes: ByteArray = ByteArray(0)
    )

    private data class VerifiedSniffResult(
        val url: String,
        val finalUrl: String,
        val linkType: ExtractorLinkType,
        val statusCode: Int,
        val workingHeaders: Map<String, String>,
        val manifestBytes: ByteArray,
        val subs: List<String>
    )

    private fun extractOrigin(url: String): String =
        Regex("""^(https?://[^/?#]+)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1) ?: ""

    private fun extractAttr(attrs: String, name: String): String? {
        val m = Regex("""\b$name\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(attrs)
            ?: return null
        return (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim().takeIf { it.isNotEmpty() }
    }

    private fun unwrapVidcoreEmbedBlocking(embedUrl: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(embedUrl)
                .header("User-Agent", ua)
                .header("Referer", "$mainUrl/")
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            val html = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                resp.body?.string().orEmpty()
            }
            if (html.isBlank()) return@runCatching null

            val iframeRegex = Regex("""<iframe\b([^>]+)>""", RegexOption.IGNORE_CASE)
            var fallbackSrc: String? = null
            for (m in iframeRegex.findAll(html)) {
                val attrs = m.groupValues[1]
                val rawSrc = extractAttr(attrs, "src") ?: continue
                val absSrc = when {
                    rawSrc.startsWith("http", ignoreCase = true) -> rawSrc
                    rawSrc.startsWith("//") -> "https:$rawSrc"
                    rawSrc.startsWith("/") -> "$mainUrl$rawSrc"
                    else -> "$mainUrl/$rawSrc"
                }
                if (blockedWebViewDomains.any { absSrc.contains(it, ignoreCase = true) }) continue
                val idAttr = extractAttr(attrs, "id")
                if (idAttr.equals("player", ignoreCase = true)) {
                    return@runCatching absSrc
                }
                if (fallbackSrc == null && !absSrc.contains("ads", ignoreCase = true)) {
                    fallbackSrc = absSrc
                }
            }
            fallbackSrc
        }.getOrNull()
    }

    private fun buildHeaderCandidates(
        capturedHeaders: Map<String, String>,
        targetOrigin: String
    ): List<Map<String, String>> {
        val cleaned = LinkedHashMap<String, String>()
        capturedHeaders.forEach { (k, v) ->
            val low = k.lowercase()
            if (low != "host" &&
                low != "content-length" &&
                low != "accept-encoding" &&
                low != "connection" &&
                !low.startsWith("sec-fetch-") &&
                !low.startsWith("sec-ch-ua") &&
                v.isNotBlank()
            ) {
                cleaned[k] = v
            }
        }
        cleaned["User-Agent"] = ua
        if (cleaned.keys.none { it.equals("Accept", ignoreCase = true) }) {
            cleaned["Accept"] = "*/*"
        }

        val list = ArrayList<Map<String, String>>(5)
        list.add(LinkedHashMap(cleaned))

        if (targetOrigin.startsWith("http")) {
            list.add(LinkedHashMap(cleaned).apply {
                put("Referer", "$targetOrigin/")
                put("Origin", targetOrigin)
            })
            list.add(LinkedHashMap(cleaned).apply {
                put("Referer", "$targetOrigin/")
                keys.removeAll { it.equals("Origin", ignoreCase = true) }
            })
        }

        list.add(LinkedHashMap(cleaned).apply {
            put("Referer", "$mainUrl/")
            put("Origin", mainUrl)
        })

        list.add(LinkedHashMap(cleaned).apply {
            keys.removeAll { it.equals("Referer", ignoreCase = true) || it.equals("Origin", ignoreCase = true) }
        })

        return list.distinct()
    }

    private fun probeStreamBlocking(
        rawUrl: String,
        headerCandidates: List<Map<String, String>>
    ): ProbeOutcome {
        val isMp4 = Regex("""\.mp4(\?|$|#)""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
        var lastCode = 0

        for (baseHdrs in headerCandidates) {
            val reqB = Request.Builder().url(rawUrl)
            baseHdrs.forEach { (k, v) -> reqB.header(k, v) }
            if (isMp4) reqB.header("Range", "bytes=0-1023")

            val outcome = runCatching {
                httpClient.newCall(reqB.build()).execute().use { resp ->
                    lastCode = resp.code
                    if (!resp.isSuccessful) return@use null
                    val finalUrl = resp.request.url.toString()
                    val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                    val cl = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                    val peekBytes = runCatching { resp.peekBody(4096).bytes() }.getOrNull() ?: ByteArray(0)
                    val snippet = String(peekBytes, Charsets.UTF_8).removePrefix("\uFEFF").trimStart()

                    if (isMp4) {
                        if (snippet.startsWith("<!doctype", ignoreCase = true) ||
                            snippet.startsWith("<html", ignoreCase = true) ||
                            snippet.startsWith("{")
                        ) {
                            return@use null
                        }
                        ProbeOutcome(ExtractorLinkType.VIDEO, lastCode, baseHdrs, finalUrl)
                    } else {
                        val detected = when {
                            snippet.contains("#EXTM3U") || ct.contains("mpegurl") -> ExtractorLinkType.M3U8
                            snippet.contains("<MPD", ignoreCase = true) || ct.contains("dash+xml") -> ExtractorLinkType.DASH
                            snippet.startsWith("<!doctype", ignoreCase = true) ||
                                snippet.startsWith("<html", ignoreCase = true) ||
                                snippet.startsWith("{") -> null
                            ct.startsWith("video/") -> ExtractorLinkType.VIDEO
                            rawUrl.contains(".mpd", ignoreCase = true) || rawUrl.contains("dash-mpd", ignoreCase = true) ->
                                ExtractorLinkType.DASH
                            rawUrl.contains(".m3u8", ignoreCase = true) ->
                                ExtractorLinkType.M3U8
                            else -> null
                        }
                        if (detected != null) {
                            val manifestBytes = if ((detected == ExtractorLinkType.M3U8 || detected == ExtractorLinkType.DASH) && cl <= 2_097_152L) {
                                runCatching { resp.body?.bytes() ?: ByteArray(0) }.getOrDefault(ByteArray(0))
                            } else {
                                ByteArray(0)
                            }
                            ProbeOutcome(detected, lastCode, baseHdrs, finalUrl, manifestBytes)
                        } else {
                            null
                        }
                    }
                }
            }.getOrNull()

            if (outcome != null) return outcome
        }
        return ProbeOutcome(null, lastCode, headerCandidates.firstOrNull() ?: emptyMap())
    }

    private fun qualityFromHeight(height: Int?): Int = when {
        height == null -> Qualities.Unknown.value
        height >= 2100 -> Qualities.P2160.value
        height >= 1400 -> Qualities.P1440.value
        height >= 1000 -> Qualities.P1080.value
        height >= 700 -> Qualities.P720.value
        height >= 450 -> Qualities.P480.value
        height >= 340 -> Qualities.P360.value
        height >= 220 -> Qualities.P240.value
        else -> Qualities.P144.value
    }

    private fun absStreamUrl(base: String, rel: String): String {
        val cleanBase = base.substringBefore('#')
        val cleanRel = rel.trim().replace("\\/", "/")
        if (cleanRel.startsWith("http", ignoreCase = true)) return cleanRel
        if (cleanRel.startsWith("//")) return "https:$cleanRel"
        return runCatching { URI(cleanBase).resolve(cleanRel).toString() }.getOrElse {
            val origin = extractOrigin(cleanBase)
            if (cleanRel.startsWith("/")) origin + cleanRel else cleanBase.substringBeforeLast('/') + "/" + cleanRel
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffVidcoreStream(
        pageUrl: String,
        refererUrl: String?,
        seenRequests: MutableList<String>,
        probeFailures: MutableList<String>,
        timeoutMs: Long = 24_000L
    ): VerifiedSniffResult? {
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
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val capturedSubs = Collections.synchronizedSet(LinkedHashSet<String>())
                    val probedUrls = Collections.synchronizedSet(HashSet<String>())
                    val targetOrigin = extractOrigin(pageUrl).ifBlank { mainUrl }
                    val targetHost = URI(pageUrl).host.orEmpty()

                    fun finish(res: VerifiedSniffResult?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) { }
                        cont.resume(res)
                    }

                    val streamRegex = Regex(
                        """\.(m3u8|mpd|mp4)(\?|$|#)|master\.txt|/playlist(\?|$|/)|/manifest(\?|$|/)|/dash-mpd(\?|$)|/hls/|/m3u8|/proxy\?url=|mime=video|/api/stream/""",
                        RegexOption.IGNORE_CASE
                    )
                    val segmentOrAssetRegex = Regex(
                        """\.(ts|m4s|aac|mp3|js|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf)(\?|$)|/assets/|/blank\.mp4""",
                        RegexOption.IGNORE_CASE
                    )
                    val subRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)

                    fun triggerProbe(streamUrl: String, rawHeaders: Map<String, String>) {
                        if (finished.get()) return
                        val cleanUrl = streamUrl.trim()
                        if (!cleanUrl.startsWith("http", ignoreCase = true)) return
                        if (blockedWebViewDomains.any { cleanUrl.contains(it, ignoreCase = true) }) return
                        if (!probedUrls.add(cleanUrl)) return

                        val capturedHdrs = HashMap<String, String>()
                        rawHeaders.forEach { (k, v) -> capturedHdrs[k] = v }
                        val cookie = runCatching { CookieManager.getInstance().getCookie(cleanUrl) ?: "" }.getOrDefault("")
                        if (cookie.isNotEmpty() && capturedHdrs.keys.none { it.equals("Cookie", ignoreCase = true) }) {
                            capturedHdrs["Cookie"] = cookie
                        }

                        Thread {
                            if (finished.get()) return@Thread
                            val candidates = buildHeaderCandidates(capturedHdrs, targetOrigin)
                            val outcome = probeStreamBlocking(cleanUrl, candidates)
                            if (finished.get()) return@Thread

                            val detectedType = outcome.linkType
                            if (detectedType != null) {
                                val subsSnapshot = synchronized(capturedSubs) { capturedSubs.toList() }
                                val verified = VerifiedSniffResult(
                                    url = cleanUrl,
                                    finalUrl = outcome.finalUrl.ifBlank { cleanUrl },
                                    linkType = detectedType,
                                    statusCode = outcome.statusCode,
                                    workingHeaders = outcome.workingHeaders,
                                    manifestBytes = outcome.manifestBytes,
                                    subs = subsSnapshot
                                )
                                handler.post { finish(verified) }
                            } else {
                                synchronized(probeFailures) {
                                    if (probeFailures.size < 10) {
                                        probeFailures.add("HTTP ${outcome.statusCode} -> ${cleanUrl.take(120)}")
                                    }
                                }
                            }
                        }.apply { isDaemon = true }.start()
                    }

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    val antiPopAndHookJs = """
                        (function(){
                            try {
                                localStorage.setItem('shown_at', String(Date.now()));
                                window.open = function(){ return {closed:false, focus:function(){}, close:function(){}, blur:function(){}}; };
                            } catch(e){}
                            try {
                                document.querySelectorAll('iframe').forEach(function(el){
                                    var s = (el.src || '').toLowerCase();
                                    if (s.indexOf('1xbet') !== -1 || s.indexOf('adsco') !== -1 || el.id !== 'player' && s.indexOf('vidzen') === -1 && s.indexOf('cloudflare') === -1) {
                                        if ((el.style && el.style.zIndex && parseInt(el.style.zIndex, 10) > 9999) || s.indexOf('ads') !== -1) {
                                            el.remove();
                                        }
                                    }
                                });
                                document.querySelectorAll('a[target="_blank"]').forEach(function(el){
                                    el.style.pointerEvents = 'none';
                                    el.remove();
                                });
                            } catch(e){}
                            if (!window.__vcHooked) {
                                window.__vcHooked = true;
                                var inspectText = function(txt) {
                                    if (!txt || typeof txt !== 'string' || txt.length > 300000) return;
                                    var m = txt.match(/https?:\/\/[^\s"'<>\\]+(?:\.m3u8|\.mpd|\.mp4|master\.txt)[^\s"'<>\\]*/gi);
                                    if (m) {
                                        for (var i = 0; i < m.length && i < 6; i++) {
                                            console.log('VIDCORE_HOOK_STREAM:' + m[i].replace(/\\\//g, '/'));
                                        }
                                    }
                                    var sm = txt.match(/https?:\/\/[^\s"'<>\\]+\.(?:vtt|srt)[^\s"'<>\\]*/gi);
                                    if (sm) {
                                        for (var j = 0; j < sm.length && j < 10; j++) {
                                            console.log('VIDCORE_HOOK_SUB:' + sm[j].replace(/\\\//g, '/'));
                                        }
                                    }
                                };
                                var origFetch = window.fetch;
                                if (origFetch) {
                                    window.fetch = async function() {
                                        var r = await origFetch.apply(this, arguments);
                                        try { r.clone().text().then(inspectText).catch(function(){}); } catch(e){}
                                        return r;
                                    };
                                }
                                var origSend = XMLHttpRequest.prototype.send;
                                XMLHttpRequest.prototype.send = function() {
                                    this.addEventListener('load', function() {
                                        try { inspectText(this.responseText); } catch(e){}
                                    });
                                    return origSend.apply(this, arguments);
                                };
                            }
                            try {
                                var sels = ['#bigPlay', '.jw-icon-display', '.jw-display-icon-container', '.jw-bigplay',
                                    '.plyr__control--overlaid', '[data-plyr="play"]', '.vjs-big-play-button',
                                    '.art-state', 'button[aria-label*="Play" i]', '[class*="play-btn" i]',
                                    '[class*="playButton" i]', '.play-button', '#play-button'];
                                for (var k = 0; k < sels.length; k++) {
                                    var els = document.querySelectorAll(sels[k]);
                                    for (var j = 0; j < els.length; j++) { try { els[j].click(); } catch(e){} }
                                }
                                var v = document.querySelector('video');
                                if (v) {
                                    if (v.currentSrc && v.currentSrc.indexOf('http') === 0) {
                                        console.log('VIDCORE_HOOK_STREAM:' + v.currentSrc);
                                    }
                                    if (v.paused) {
                                        v.muted = true;
                                        var p = v.play();
                                        if (p && p.catch) p.catch(function(){});
                                    }
                                }
                            } catch(e){}
                        })();
                    """.trimIndent()

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false

                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            val msg = consoleMessage?.message() ?: return super.onConsoleMessage(consoleMessage)
                            when {
                                msg.startsWith("VIDCORE_HOOK_STREAM:") -> {
                                    val su = msg.removePrefix("VIDCORE_HOOK_STREAM:").trim()
                                    if (su.startsWith("http") && !segmentOrAssetRegex.containsMatchIn(su)) {
                                        triggerProbe(su, mapOf("Referer" to "$targetOrigin/", "Origin" to targetOrigin))
                                    }
                                    return true
                                }
                                msg.startsWith("VIDCORE_HOOK_SUB:") -> {
                                    val subUrl = msg.removePrefix("VIDCORE_HOOK_SUB:").trim()
                                    if (subUrl.startsWith("http") && !subUrl.contains("thumbnails.vtt", true)) {
                                        capturedSubs.add(subUrl)
                                    }
                                    return true
                                }
                            }
                            return super.onConsoleMessage(consoleMessage)
                        }
                    }

                    var taps = 0
                    fun tap() {
                        if (finished.get()) return
                        taps++
                        try {
                            wv.evaluateJavascript(antiPopAndHookJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle()
                            u.recycle()
                        } catch (_: Exception) { }
                        if (taps < 18) handler.postDelayed({ tap() }, 1_300)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            if (finished.get()) return null
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http", ignoreCase = true)) return null

                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            if (!segmentOrAssetRegex.containsMatchIn(u) && seenRequests.size < 100) {
                                seenRequests.add(u.take(200))
                            }

                            if (subRegex.containsMatchIn(u) && !u.contains("thumbnails.vtt", ignoreCase = true)) {
                                capturedSubs.add(u)
                            }

                            if (streamRegex.containsMatchIn(u) && !segmentOrAssetRegex.containsMatchIn(u)) {
                                triggerProbe(u, request.requestHeaders ?: emptyMap())
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return true
                            }
                            if (request.isForMainFrame) {
                                val allowMain = u.contains("vidcore.org", ignoreCase = true) ||
                                    u.contains("vidzen.fun", ignoreCase = true) ||
                                    (targetHost.isNotBlank() && u.contains(targetHost, ignoreCase = true)) ||
                                    u.contains("challenges.cloudflare.com", ignoreCase = true)
                                return !allowMain
                            }
                            return false
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            try {
                                wv.evaluateJavascript(antiPopAndHookJs, null)
                            } catch (_: Exception) { }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            try {
                                wv.evaluateJavascript(antiPopAndHookJs, null)
                            } catch (_: Exception) { }
                            handler.postDelayed({ tap() }, 900)
                        }
                    }

                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) { }

                    handler.postDelayed({ finish(null) }, timeoutMs)
                    if (!refererUrl.isNullOrBlank()) {
                        wv.loadUrl(pageUrl, mapOf("Referer" to refererUrl))
                    } else {
                        wv.loadUrl(pageUrl)
                    }
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(null)
                }
            }
        }
    }

    // =========================================================================
    // loadLinks (Chỉ lấy luồng từ vidcore.org -> player nhúng)
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        VidcoreLocalProxy.clearRuntimeLogs()
        ClipboardLogger.logAndCopy("Start", "Vidcore loadLinks: $data")

        val ref = parseRef(data) ?: run {
            ClipboardLogger.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
            return false
        }

        // 1. Nạp danh sách phụ đề (OpenSubtitles + SubDL) - không tải sẵn
        var imdbId = imdbCache[ref.tmdbId] ?: ""
        if (imdbId.isBlank()) {
            val details = tmdbGet("/${ref.type}/${ref.tmdbId}?append_to_response=external_ids")
            imdbId = details?.optString("imdb_id", "")?.ifBlank {
                details.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
            } ?: ""
            if (imdbId.startsWith("tt")) {
                imdbCache[ref.tmdbId] = imdbId
            }
        }
        var subCount = fetchSubtitleList(ref, imdbId, subtitleCallback)
        val seenSubUrls = HashSet<String>()

        // 2. Bóc tách iframe #player (vd: vidzen.fun) để tránh lớp quảng cáo/overlay của vidcore.org
        val embedUrl = if (ref.type == "tv") {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "$mainUrl/embed/tv/${ref.tmdbId}/$s/$e?autoplay=true"
        } else {
            "$mainUrl/embed/movie/${ref.tmdbId}?autoplay=true"
        }

        val innerPlayerUrl = unwrapVidcoreEmbedBlocking(embedUrl)

        var emittedLinks = 0
        try {
            val seenReqs = mutableListOf<String>()
            val probeFailures = mutableListOf<String>()
            var sniffed: VerifiedSniffResult? = null

            if (!innerPlayerUrl.isNullOrBlank()) {
                ClipboardLogger.logAndCopy("Vidcore", "Sniff player trực tiếp: $innerPlayerUrl")
                sniffed = sniffVidcoreStream(innerPlayerUrl, null, seenReqs, probeFailures, timeoutMs = 24_000L)
            }

            if (sniffed == null) {
                ClipboardLogger.logAndCopy("Vidcore", "Sniff embed: $embedUrl")
                sniffed = sniffVidcoreStream(embedUrl, "$mainUrl/", seenReqs, probeFailures, timeoutMs = 22_000L)
            }

            if (sniffed == null) {
                val sampleReqs = seenReqs.distinct().take(10).joinToString("\n")
                val failInfo = if (probeFailures.isNotEmpty()) "\nProbe dead:\n${probeFailures.joinToString("\n")}" else ""
                ClipboardLogger.logAndCopy(
                    "Miss",
                    "Không tìm thấy luồng sống từ vidcore.org (${seenReqs.size} reqs)$failInfo\nSample:\n$sampleReqs"
                )
            } else {
                for (subUrl in sniffed.subs) {
                    if (seenSubUrls.add(subUrl)) {
                        subtitleCallback.invoke(SubtitleFile("Vidcore • WebVTT", subUrl))
                        subCount++
                    }
                }

                val rawUrl = sniffed.url
                val resolvedBaseUrl = sniffed.finalUrl.ifBlank { rawUrl }
                val detectedType = sniffed.linkType
                val formatLabel = when (detectedType) {
                    ExtractorLinkType.DASH -> "DASH"
                    ExtractorLinkType.M3U8 -> "HLS"
                    else -> "MP4"
                }
                val usedReferer = sniffed.workingHeaders["Referer"]
                    ?: sniffed.workingHeaders["referer"]
                    ?: extractOrigin(resolvedBaseUrl).ifBlank { mainUrl }.let { "$it/" }

                VidcoreLocalProxy.ensureClients(httpClient)
                VidcoreLocalProxy.ua = ua
                VidcoreLocalProxy.defaultReferer = usedReferer
                if (sniffed.manifestBytes.isNotEmpty()) {
                    VidcoreLocalProxy.seedPlaylist(rawUrl, resolvedBaseUrl, sniffed.manifestBytes)
                }
                val proxyPort = VidcoreLocalProxy.ensureStarted()
                val hk = VidcoreLocalProxy.registerHeaders(sniffed.workingHeaders)

                if (proxyPort > 0) {
                    when (detectedType) {
                        ExtractorLinkType.M3U8 -> {
                            val manifestText = if (sniffed.manifestBytes.isNotEmpty()) {
                                String(sniffed.manifestBytes, Charsets.UTF_8)
                            } else {
                                ""
                            }
                            val hasVariants = manifestText.contains("#EXT-X-STREAM-INF", ignoreCase = true)
                            val hasAudio = manifestText.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

                            if (!hasAudio && hasVariants) {
                                val lines = manifestText.replace("\r\n", "\n").lines()
                                val variants = ArrayList<Pair<Int?, String>>(6)
                                val seenVarUrls = HashSet<String>()
                                for (i in lines.indices) {
                                    if (variants.size >= 6) break
                                    if (!lines[i].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
                                    val uri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                                    val absVarUrl = absStreamUrl(resolvedBaseUrl, uri)
                                    if (!seenVarUrls.add(absVarUrl)) continue
                                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(lines[i])?.groupValues?.get(1)?.toIntOrNull()
                                    variants.add(height to absVarUrl)
                                }
                                for ((height, varUrl) in variants.sortedByDescending { it.first ?: 0 }) {
                                    val qLabel = height?.let { "${it}p" } ?: "HD"
                                    val proxiedVar = VidcoreLocalProxy.wrap(varUrl, playlist = true, ref = usedReferer, hk = hk)
                                    callback.invoke(
                                        newExtractorLink(
                                            source = this.name,
                                            name = "Vidcore • $qLabel (Proxy)",
                                            url = proxiedVar,
                                            type = ExtractorLinkType.M3U8
                                        ) {
                                            this.referer = ""
                                            this.quality = qualityFromHeight(height)
                                            this.headers = emptyMap()
                                        }
                                    )
                                    emittedLinks++
                                }
                            }

                            val proxiedMaster = VidcoreLocalProxy.wrap(rawUrl, playlist = true, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = if (hasVariants) "Vidcore • Auto (Proxy)" else "Vidcore • HLS (Proxy)",
                                    url = proxiedMaster,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }

                        ExtractorLinkType.DASH -> {
                            val proxiedDash = VidcoreLocalProxy.wrapDash(rawUrl, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = "Vidcore • DASH (Proxy)",
                                    url = proxiedDash,
                                    type = ExtractorLinkType.DASH
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }

                        else -> {
                            val proxiedVideo = VidcoreLocalProxy.wrap(rawUrl, playlist = false, ref = usedReferer, hk = hk)
                            callback.invoke(
                                newExtractorLink(
                                    source = this.name,
                                    name = "Vidcore • MP4 (Proxy)",
                                    url = proxiedVideo,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = ""
                                    this.quality = Qualities.P1080.value
                                    this.headers = emptyMap()
                                }
                            )
                            emittedLinks++
                        }
                    }
                } else {
                    val finalUrl = when (detectedType) {
                        ExtractorLinkType.M3U8 ->
                            if (rawUrl.contains(".m3u8", ignoreCase = true)) rawUrl else "$rawUrl#file.m3u8"
                        ExtractorLinkType.DASH ->
                            if (rawUrl.contains(".mpd", ignoreCase = true)) rawUrl else "$rawUrl#file.mpd"
                        else -> rawUrl
                    }

                    if (detectedType == ExtractorLinkType.M3U8) {
                        val m3u8Links = try {
                            M3u8Helper.generateM3u8(
                                source = this.name,
                                streamUrl = finalUrl,
                                referer = usedReferer,
                                headers = sniffed.workingHeaders
                            )
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (m3u8Links.size > 1 || (m3u8Links.size == 1 && m3u8Links[0].quality != Qualities.Unknown.value)) {
                            m3u8Links.forEach { link ->
                                callback.invoke(link)
                                emittedLinks++
                            }
                        }
                    }

                    if (emittedLinks == 0) {
                        callback.invoke(
                            newExtractorLink(
                                source = this.name,
                                name = "Vidcore • Auto ($formatLabel)",
                                url = finalUrl,
                                type = detectedType
                            ) {
                                this.referer = usedReferer
                                this.quality = Qualities.P1080.value
                                this.headers = sniffed.workingHeaders
                            }
                        )
                        emittedLinks++
                    }
                }

                ClipboardLogger.logAndCopy(
                    "Live",
                    "HTTP ${sniffed.statusCode} ($formatLabel x$emittedLinks${if (proxyPort > 0) " Proxy" else ""}) -> ${rawUrl.take(120)}"
                )
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("Err", "${e.message}")
        }

        ClipboardLogger.logAndCopy(
            if (emittedLinks > 0) "Done" else "Failed",
            "Đã nạp $emittedLinks luồng phát & $subCount phụ đề."
        )
        return emittedLinks > 0
    }
}
