package com.lagradost.cloudstream3.plugins.vidnext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import java.net.URLEncoder
import org.json.JSONObject

data class VidNextData(
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val isSeries: Boolean = false,
    val season: Int? = null,
    val episode: Int? = null
) {
    fun toJsonString(): String = JSONObject().apply {
        tmdbId?.let { put("tmdbId", it) }
        imdbId?.let { put("imdbId", it) }
        put("isSeries", isSeries)
        season?.let { put("season", it) }
        episode?.let { put("episode", it) }
    }.toString()

    companion object {
        fun fromJson(raw: String): VidNextData? = runCatching {
            val obj = JSONObject(raw)
            VidNextData(
                tmdbId = obj.optString("tmdbId").takeIf { it.isNotBlank() },
                imdbId = obj.optString("imdbId").takeIf { it.isNotBlank() },
                isSeries = obj.optBoolean("isSeries", false),
                season = if (obj.has("season")) obj.optInt("season") else null,
                episode = if (obj.has("episode")) obj.optInt("episode") else null
            )
        }.getOrNull()
    }
}

class VidNextProProvider : MainAPI() {
    override var mainUrl = "https://vidnext.pro"
    override var name = "VidNextPro"
    override val hasMainPage = true
    override var lang = "vi"
    override val instantLinkLoading = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val cinemetaBase = "https://v3-cinemeta.strem.io"
    private val cfKiller = CloudflareKiller()

    override val mainPage = mainPageOf(
        "$cinemetaBase/catalog/movie/top.json" to "Phim lẻ nổi bật",
        "$cinemetaBase/catalog/series/top.json" to "Phim bộ nổi bật",
        "$cinemetaBase/catalog/movie/year.json" to "Phim mới phát hành",
        "$cinemetaBase/catalog/series/imdbRating.json" to "Series đánh giá cao"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val skip = (page - 1) * 20
        val pagedUrl = if (page <= 1) request.data else request.data.replace(".json", "/skip=$skip.json")
        val json = JSONObject(app.get(pagedUrl).text)
        val metas = json.optJSONArray("metas") ?: return newHomePageResponse(request.name, emptyList(), false)
        val items = parseCinemetaList(metas)
        return newHomePageResponse(
            list = HomePageList(request.name, items),
            hasNext = items.size >= 20
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val clean = query.trim()
        if (clean.isBlank()) return emptyList()

        if (clean.all { it.isDigit() } || clean.startsWith("tt", ignoreCase = true)) {
            return listOf(
                newMovieSearchResponse(
                    name = "VidNext Direct #$clean",
                    url = "direct://movie/$clean",
                    type = TvType.Movie
                )
            )
        }

        val encoded = URLEncoder.encode(clean, "UTF-8").replace("+", "%20")
        val results = mutableListOf<SearchResponse>()
        listOf("movie", "series").forEach { mediaType ->
            runCatching {
                val json = JSONObject(app.get("$cinemetaBase/catalog/$mediaType/top/search=$encoded.json").text)
                json.optJSONArray("metas")?.let { results += parseCinemetaList(it) }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        return try {
            if (url.startsWith("direct://")) {
                val id = url.substringAfterLast("/")
                val payload = VidNextData(
                    tmdbId = id.takeIf { it.all(Char::isDigit) },
                    imdbId = id.takeIf { it.startsWith("tt", true) }
                ).toJsonString()
                return newMovieLoadResponse(
                    name = "VidNext #$id",
                    url = url,
                    type = TvType.Movie,
                    dataUrl = payload
                )
            }

            val isSeries = url.contains("/series/")
            val metaType = if (isSeries) "series" else "movie"
            val id = url.substringAfterLast("/").substringBefore(".json")
            val metaUrl = "$cinemetaBase/meta/$metaType/$id.json"
            val meta = JSONObject(app.get(metaUrl).text).getJSONObject("meta")

            val title = meta.optString("name", "VidNext Title")
            val poster = meta.optString("poster").takeIf { it.isNotBlank() }
            val backdrop = meta.optString("background").takeIf { it.isNotBlank() }
            val plot = meta.optString("description").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(meta.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val tmdbId = meta.optString("moviedb_id").takeIf { it.isNotBlank() && it != "0" }
            val imdbId = meta.optString("imdb_id").ifBlank { id }.takeIf { it.startsWith("tt") }

            if (isSeries) {
                val videos = meta.optJSONArray("videos")
                val episodes = buildList {
                    if (videos != null) {
                        for (i in 0 until videos.length()) {
                            val epObj = videos.getJSONObject(i)
                            val seasonNum = epObj.optInt("season", 1)
                            val epNum = epObj.optInt("episode", i + 1)
                            if (seasonNum <= 0) continue
                            val epData = VidNextData(
                                tmdbId = tmdbId,
                                imdbId = imdbId,
                                isSeries = true,
                                season = seasonNum,
                                episode = epNum
                            ).toJsonString()
                            add(
                                newEpisode(epData) {
                                    this.name = epObj.optString("title", "Episode $epNum")
                                    this.season = seasonNum
                                    this.episode = epNum
                                    this.posterUrl = epObj.optString("thumbnail").takeIf { it.isNotBlank() }
                                    this.description = epObj.optString("overview").takeIf { it.isNotBlank() }
                                }
                            )
                        }
                    }
                }.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))

                newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            } else {
                val movieData = VidNextData(
                    tmdbId = tmdbId,
                    imdbId = imdbId,
                    isSeries = false
                ).toJsonString()
                newMovieLoadResponse(title, url, TvType.Movie, movieData) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backdrop
                    this.plot = plot
                    this.year = year
                }
            }
        } catch (t: Throwable) {
            copyErrorToClipboard("load", t, url)
            throw ErrorLoadingException("CS4 Error (copied): ${t.message}")
        }
    }

    private fun parseCinemetaList(metas: org.json.JSONArray): List<SearchResponse> = buildList {
        for (i in 0 until metas.length()) {
            val item = metas.getJSONObject(i)
            val id = item.optString("id")
            val title = item.optString("name")
            if (id.isBlank() || title.isBlank()) continue
            val typeStr = item.optString("type", "movie")
            val isSeries = typeStr.equals("series", ignoreCase = true)
            val poster = item.optString("poster").takeIf { it.isNotBlank() }
            val year = Regex("(\\d{4})").find(item.optString("releaseInfo"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            val detailUrl = "$cinemetaBase/meta/$typeStr/$id.json"
            if (isSeries) {
                add(
                    newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            } else {
                add(
                    newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                        this.posterUrl = poster
                        this.year = year
                    }
                )
            }
        }
    }

    private val customHeaders = mapOf(
        "Referer" to "https://vidnext.pro/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Origin" to "https://vidnext.pro",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private val customCookies = mapOf(
        "cf_clearance" to ""
    )

    private val serverHints = listOf(
        "VidNext Primary (HLS Multi)",
        "Server Alpha (WebView Sniffer)",
        "Server Backup (MP4 / Direct)"
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = VidNextData.fromJson(data)
        val id = payload?.tmdbId?.takeIf { it.isNotBlank() }
            ?: payload?.imdbId?.takeIf { it.isNotBlank() }
            ?: Regex("/(?:movie|tv)/([^/?#-]+)").find(data)?.groupValues?.getOrNull(1)
            ?: "404378"
        val season = payload?.season
        val episode = payload?.episode
        val embedUrl = when {
            data.startsWith("http", ignoreCase = true) -> fixUrl(data)
            payload?.isSeries == true && season != null && episode != null -> "$mainUrl/tv/$id/$season/$episode"
            else -> "$mainUrl/movie/$id"
        }
        return extractFromVidNext(
            embedUrl = embedUrl,
            idForSubs = payload?.imdbId?.takeIf { it.isNotBlank() } ?: id,
            season = season,
            episode = episode,
            subtitleCallback = subtitleCallback,
            callback = callback
        )
    }

    private suspend fun extractFromVidNext(
        embedUrl: String,
        idForSubs: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val response = app.get(
                url = embedUrl,
                headers = customHeaders,
                cookies = customCookies,
                interceptor = cfKiller
            )
            val normalizedHtml = response.text.replace("\\/", "/")
            val doc = response.document

            val streamRegex = Regex(
                "https?://[^\\s\"'<>\\\\]+?\\.(?:m3u8|mp4|mpd)(?:\\?[^\\s\"'<>\\\\]*)?",
                RegexOption.IGNORE_CASE
            )
            val discoveredStreams = streamRegex.findAll(normalizedHtml)
                .map { it.value }
                .distinct()
                .toMutableList()

            if (discoveredStreams.isEmpty()) {
                doc.select("iframe[src], iframe[data-src]").forEach { iframe ->
                    val frameSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (frameSrc.isNotBlank() && !frameSrc.startsWith("about:")) {
                        val absFrame = fixUrl(frameSrc)
                        runCatching {
                            val subHtml = app.get(
                                url = absFrame,
                                headers = customHeaders + ("Referer" to embedUrl),
                                cookies = customCookies,
                                interceptor = cfKiller
                            ).text.replace("\\/", "/")
                            streamRegex.findAll(subHtml).forEach { m ->
                                if (!discoveredStreams.contains(m.value)) discoveredStreams += m.value
                            }
                        }
                    }
                }
            }

            if (discoveredStreams.isNotEmpty()) {
                discoveredStreams.forEachIndexed { idx, streamUrl ->
                    val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                    if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                        emitM3u8WithQualities(label, streamUrl, embedUrl, callback)
                    } else {
                        callback.invoke(
                            newExtractorLink(
                                source = label,
                                name = "$label [Direct]",
                                url = streamUrl,
                                type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                            ) {
                                this.referer = embedUrl
                                this.headers = customHeaders
                                this.quality = Qualities.Unknown.value
                            }
                        )
                    }
                }
            } else {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("\\.(m3u8|mp4|mpd|vtt|srt)", RegexOption.IGNORE_CASE),
                    additionalUrls = listOf(Regex("vidnext|stream|cdn|hls|sub", RegexOption.IGNORE_CASE)),
                    userAgent = customHeaders["User-Agent"],
                    useOkhttp = false,
                    timeout = 18_000L
                )
                val resolvedDoc = app.get(
                    url = embedUrl,
                    headers = customHeaders,
                    cookies = customCookies,
                    interceptor = resolver
                )
                val sniffedUrl = resolvedDoc.url
                if (sniffedUrl.contains(".m3u8", ignoreCase = true)) {
                    emitM3u8WithQualities(
                        sourceLabel = serverHints.firstOrNull() ?: name,
                        masterUrl = sniffedUrl,
                        refererUrl = embedUrl,
                        callback = callback
                    )
                } else if (sniffedUrl.contains(".mp4", ignoreCase = true) || sniffedUrl.contains(".mpd", ignoreCase = true)) {
                    callback.invoke(
                        newExtractorLink(
                            source = name,
                            name = "$name - WebView Direct",
                            url = sniffedUrl,
                            type = if (sniffedUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embedUrl
                            this.headers = customHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
            }

            doc.select("track[src], track[data-src]").forEach { track ->
                val subUrl = track.attr("src").ifBlank { track.attr("data-src") }
                val lang = track.attr("label").ifBlank { track.attr("srclang").ifBlank { "Web Sub" } }
                if (subUrl.isNotBlank()) {
                    subtitleCallback.invoke(SubtitleFile(lang, fixUrl(subUrl)))
                }
            }
            val subRegex = Regex("https?://[^\\s\"'<>\\\\]+?\\.(?:vtt|srt)(?:\\?[^\\s\"'<>\\\\]*)?", RegexOption.IGNORE_CASE)
            subRegex.findAll(normalizedHtml).map { it.value }.distinct().forEachIndexed { idx, subUrl ->
                subtitleCallback.invoke(SubtitleFile("Web Track #${idx + 1}", subUrl))
            }

            SubtitleApiBridge.fetchExternalSubtitles(
                tmdbOrImdbId = idForSubs,
                season = season,
                episode = episode,
                subtitleCallback = subtitleCallback,
                onError = { tag, err -> copyErrorToClipboard(tag, err, embedUrl) }
            )

            true
        } catch (t: Throwable) {
            copyErrorToClipboard("loadLinks", t, embedUrl)
            throw ErrorLoadingException("VidNext LoadLinks failed: ${t.message}")
        }
    }

    private suspend fun emitM3u8WithQualities(
        sourceLabel: String,
        masterUrl: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = refererUrl
                this.headers = customHeaders
                this.quality = Qualities.Unknown.value
            }
        )

        runCatching {
            val playlist = app.get(masterUrl, headers = customHeaders + ("Referer" to refererUrl)).text
            val lines = playlist.lines()
            var pendingResHeight: Int? = null
            val baseDir = masterUrl.substringBeforeLast('/')
            val hostRoot = Regex("https?://[^/]+").find(masterUrl)?.value ?: ""
            lines.forEach { rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("#EXT-X-STREAM-INF")) {
                    val res = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    pendingResHeight = res
                } else if (line.isNotEmpty() && !line.startsWith("#") && pendingResHeight != null) {
                    val variantUrl = when {
                        line.startsWith("http") -> line
                        line.startsWith("/") -> "$hostRoot$line"
                        else -> "$baseDir/$line"
                    }
                    val height = pendingResHeight!!
                    val qualityVal = when {
                        height >= 2160 -> Qualities.P2160.value
                        height >= 1440 -> Qualities.P1440.value
                        height >= 1080 -> Qualities.P1080.value
                        height >= 720 -> Qualities.P720.value
                        height >= 480 -> Qualities.P480.value
                        height >= 360 -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }
                    callback.invoke(
                        newExtractorLink(
                            source = sourceLabel,
                            name = "$sourceLabel ${height}p",
                            url = variantUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = refererUrl
                            this.headers = customHeaders
                            this.quality = qualityVal
                        }
                    )
                    pendingResHeight = null
                }
            }
        }
    }

    companion object {
        @Volatile
        var appContext: Context? = null
    }

    private fun copyErrorToClipboard(tag: String, error: Throwable, extra: String = "") {
        val report = buildString {
            appendLine("[CS4 VidNextPro] [$tag] ${error.message ?: "Unknown error"}")
            if (extra.isNotBlank()) appendLine("Context: $extra")
            appendLine(error.stackTraceToString())
        }
        try {
            val ctx = appContext ?: return
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("CS4_Error_Log", report))
        } catch (_: Throwable) {
            // Bỏ qua nếu đang chạy trên luồng nền không có Looper
        }
    }
}
