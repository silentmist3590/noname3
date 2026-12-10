package com.lagradost.cloudstream3.plugins.vidnext

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.widget.Toast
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

    private val pageHeaders = mapOf(
        "Referer" to "https://vidnext.pro/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36",
        "Origin" to "https://vidnext.pro",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7"
    )

    private val mediaUserAgent =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val customCookies = emptyMap<String, String>()

    private val activeCookies: Map<String, String>
        get() = customCookies.filterValues { it.isNotBlank() }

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
        val trace = StringBuilder()
        trace.appendLine("EmbedURL: $embedUrl")
        var emittedCount = 0
        var hasHttpFailure = false
        val capturedIframes = mutableListOf<String>()
        val capturedResources = mutableListOf<String>()
        val interceptedHeaders = linkedMapOf<String, String>()

        return try {
            val response = app.get(
                url = embedUrl,
                headers = pageHeaders,
                cookies = activeCookies,
                interceptor = cfKiller
            )
            trace.appendLine("GET embed -> HTTP ${response.code}, finalUrl=${response.url}, len=${response.text.length}")
            val normalizedHtml = response.text.replace("\\/", "/")
            if (normalizedHtml.length <= 2500) {
                trace.appendLine("EmbedHTML: $normalizedHtml")
            }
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
                val iframes = doc.select("iframe[src], iframe[data-src]")
                trace.appendLine("Nested iframes found: ${iframes.size}")
                iframes.forEach { iframe ->
                    val frameSrc = iframe.attr("src").ifBlank { iframe.attr("data-src") }
                    if (frameSrc.isNotBlank() && !frameSrc.startsWith("about:")) {
                        val absFrame = fixUrl(frameSrc)
                        if (!capturedIframes.contains(absFrame)) capturedIframes.add(absFrame)
                        trace.appendLine("Probing iframe: $absFrame")
                        runCatching {
                            val subRes = app.get(
                                url = absFrame,
                                headers = pageHeaders + ("Referer" to embedUrl),
                                cookies = activeCookies,
                                interceptor = cfKiller
                            )
                            trace.appendLine("Iframe HTTP ${subRes.code}, len=${subRes.text.length}")
                            val subHtml = subRes.text.replace("\\/", "/")
                            streamRegex.findAll(subHtml).forEach { m ->
                                if (!discoveredStreams.contains(m.value)) discoveredStreams += m.value
                            }
                        }.onFailure { err ->
                            trace.appendLine("Iframe error: ${err.message}")
                        }
                    }
                }
            }

            if (discoveredStreams.isEmpty()) {
                trace.appendLine("Running WebViewResolver on: $embedUrl")
                val resolver = WebViewResolver(
                    interceptUrl = Regex("\\.(m3u8|mp4|mpd)(\\?.*)?$", RegexOption.IGNORE_CASE),
                    additionalUrls = listOf(Regex("vidnext|stream|cdn|hls|manifest|playlist|master|api", RegexOption.IGNORE_CASE)),
                    userAgent = null,
                    useOkhttp = false,
                    script = "(function(){setTimeout(function(){var b=document.querySelector('video,.play,[class*=play],button');if(b)b.click();},600);var f=Array.from(document.querySelectorAll('iframe')).map(function(x){return 'IFRAME:'+(x.src||x.getAttribute('data-src')||'');});var r=(window.performance&&performance.getEntriesByType)?performance.getEntriesByType('resource').map(function(e){return 'RES:'+e.name;}):[];return f.concat(r).join('\\n');})();",
                    scriptCallback = { res ->
                        res.lines().map { it.trim() }.forEach { line ->
                            when {
                                line.startsWith("IFRAME:http") -> {
                                    val u = line.removePrefix("IFRAME:")
                                    if (!capturedIframes.contains(u)) capturedIframes.add(u)
                                }
                                line.startsWith("RES:http") -> {
                                    val u = line.removePrefix("RES:")
                                    if (!capturedResources.contains(u)) capturedResources.add(u)
                                }
                            }
                        }
                    },
                    timeout = 20_000L
                )
                val resolvedDoc = app.get(
                    url = embedUrl,
                    headers = pageHeaders,
                    cookies = activeCookies,
                    interceptor = resolver
                )
                val sniffedUrl = resolvedDoc.url
                val reqHeaders = resolvedDoc.okhttpResponse.request.headers
                for (i in 0 until reqHeaders.size) {
                    interceptedHeaders[reqHeaders.name(i)] = reqHeaders.value(i)
                }
                trace.appendLine("WebViewResolver URL: $sniffedUrl")
                trace.appendLine("WebView captured iframes: ${capturedIframes.joinToString()}")
                trace.appendLine("WebView resources (${capturedResources.size}): ${capturedResources.filter { !it.contains("palledanswer") && !it.contains("cloudflareinsights") }.take(10).joinToString()}")
                trace.appendLine("WebView intercepted req headers: $interceptedHeaders")
                if (sniffedUrl.isNotBlank() &&
                    sniffedUrl != embedUrl &&
                    !sniffedUrl.contains(".vtt", ignoreCase = true) &&
                    !sniffedUrl.contains(".srt", ignoreCase = true)
                ) {
                    discoveredStreams += sniffedUrl
                }
            }

            trace.appendLine("Discovered streams (${discoveredStreams.size}): ${discoveredStreams.joinToString()}")

            discoveredStreams.distinct().forEachIndexed { idx, streamUrl ->
                val label = serverHints.getOrElse(idx) { "$name Server #${idx + 1}" }
                val (workingReferer, workingHeaders, preflightCode) = resolveWorkingPlaybackHeaders(
                    streamUrl = streamUrl,
                    embedUrl = embedUrl,
                    capturedIframes = capturedIframes,
                    interceptedHeaders = interceptedHeaders,
                    trace = trace
                )
                if (preflightCode !in 200..299) {
                    hasHttpFailure = true
                }
                val cleanExtraHeaders = workingHeaders.filterKeys { !it.equals("Referer", ignoreCase = true) }
                if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                    emittedCount += emitM3u8WithQualities(
                        sourceLabel = label,
                        masterUrl = streamUrl,
                        refererUrl = workingReferer,
                        playbackHeaders = workingHeaders,
                        cleanExtraHeaders = cleanExtraHeaders,
                        callback = callback
                    )
                } else {
                    callback.invoke(
                        newExtractorLink(
                            source = label,
                            name = "$label [Direct]",
                            url = streamUrl,
                            type = if (streamUrl.contains(".mpd", true)) ExtractorLinkType.DASH else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = workingReferer
                            this.headers = cleanExtraHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    emittedCount++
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
                onError = { tag, err ->
                    trace.appendLine("Sub error [$tag]: ${err.message}")
                    copyErrorToClipboard(tag, err, embedUrl)
                }
            )

            trace.appendLine("Total emitted links: $emittedCount")
            copyLogToClipboard(
                tag = if (emittedCount == 0 || hasHttpFailure) "loadLinks_ERROR" else "loadLinks_OK",
                content = trace.toString(),
                showToastNotice = (emittedCount == 0 || hasHttpFailure)
            )

            emittedCount > 0
        } catch (t: Throwable) {
            trace.appendLine("Exception: ${t.message}")
            copyErrorToClipboard("loadLinks", t, trace.toString())
            throw ErrorLoadingException("VidNext LoadLinks failed: ${t.message}")
        }
    }

    private suspend fun resolveWorkingPlaybackHeaders(
        streamUrl: String,
        embedUrl: String,
        capturedIframes: List<String>,
        interceptedHeaders: Map<String, String>,
        trace: StringBuilder
    ): Triple<String, Map<String, String>, Int> {
        val candidates = mutableListOf<Pair<String, Map<String, String>>>()

        val interceptedRef = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value.orEmpty()
        val interceptedOrigin = interceptedHeaders.entries
            .firstOrNull { it.key.equals("Origin", ignoreCase = true) }?.value.orEmpty()
        val interceptedUa = interceptedHeaders.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value ?: mediaUserAgent
        if (interceptedHeaders.isNotEmpty()) {
            val fullMap = linkedMapOf<String, String>()
            interceptedHeaders.forEach { (k, v) ->
                if (v.isNotBlank() && !k.equals("Accept", ignoreCase = true)) {
                    fullMap[k] = v
                }
            }
            fullMap["Accept"] = "*/*"
            fullMap["Sec-Fetch-Site"] = "cross-site"
            fullMap["Sec-Fetch-Mode"] = "cors"
            fullMap["Sec-Fetch-Dest"] = "empty"
            candidates += interceptedRef to fullMap
        }
        if (interceptedRef.isNotBlank() || interceptedOrigin.isNotBlank()) {
            val map = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
            if (interceptedRef.isNotBlank()) map["Referer"] = interceptedRef
            if (interceptedOrigin.isNotBlank()) map["Origin"] = interceptedOrigin
            candidates += interceptedRef to map
        }

        capturedIframes.forEach { iframeUrl ->
            val iframeOrigin = Regex("https?://[^/]+").find(iframeUrl)?.value
            if (!iframeOrigin.isNullOrBlank()) {
                candidates += "$iframeOrigin/" to mapOf(
                    "User-Agent" to interceptedUa,
                    "Accept" to "*/*",
                    "Referer" to "$iframeOrigin/",
                    "Origin" to iframeOrigin
                )
            }
        }

        val streamOrigin = Regex("https?://[^/]+").find(streamUrl)?.value
        if (!streamOrigin.isNullOrBlank()) {
            candidates += "$streamOrigin/" to mapOf(
                "User-Agent" to interceptedUa,
                "Accept" to "*/*",
                "Referer" to "$streamOrigin/",
                "Origin" to streamOrigin
            )
        }
        candidates += "" to mapOf("User-Agent" to interceptedUa, "Accept" to "*/*")

        val wvCookie = runCatching { CookieManager.getInstance().getCookie(streamUrl) }.getOrNull().orEmpty()
        if (wvCookie.isNotBlank()) {
            trace.appendLine("WebView Cookie for stream host: ${wvCookie.take(80)}")
        }

        val isMp4 = streamUrl.contains(".mp4", ignoreCase = true)
        var lastCode = -1
        for ((ref, hdrs) in candidates.distinctBy { it.first + "|" + it.second["Origin"].orEmpty() + "|" + it.second.containsKey("Sec-Fetch-Site") }) {
            val reqHdrs = buildMap {
                putAll(hdrs)
                if (isMp4) put("Range", "bytes=0-511")
                if (wvCookie.isNotBlank()) put("Cookie", wvCookie)
            }
            val probe = runCatching {
                app.get(
                    url = streamUrl,
                    headers = reqHdrs,
                    cookies = activeCookies,
                    interceptor = cfKiller
                )
            }
            val res = probe.getOrNull()
            val code = res?.code ?: -1
            lastCode = code
            val srv = res?.headers?.get("server") ?: res?.headers?.get("Server") ?: ""
            trace.appendLine("Preflight [ref=${ref.ifBlank { "none" }} | org=${hdrs["Origin"].orEmpty()} | sec=${hdrs.containsKey("Sec-Fetch-Site")}] -> HTTP $code (srv=$srv)")
            if (code in 200..299) {
                return Triple(ref, if (wvCookie.isNotBlank()) hdrs + ("Cookie" to wvCookie) else hdrs, code)
            } else if (res != null && res.text.isNotBlank()) {
                trace.appendLine("  403/Err body: ${res.text.take(240).replace("\n", " ")}")
            }
        }
        val fallbackHeaders = linkedMapOf("User-Agent" to interceptedUa, "Accept" to "*/*")
        if (interceptedOrigin.isNotBlank()) fallbackHeaders["Origin"] = interceptedOrigin
        val fallbackRef = interceptedRef.ifBlank {
            capturedIframes.firstOrNull()?.let { Regex("https?://[^/]+").find(it)?.value?.plus("/") } ?: "$mainUrl/"
        }
        return Triple(fallbackRef, fallbackHeaders, lastCode)
    }

    private suspend fun emitM3u8WithQualities(
        sourceLabel: String,
        masterUrl: String,
        refererUrl: String,
        playbackHeaders: Map<String, String>,
        cleanExtraHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var count = 0
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = "$sourceLabel (Auto)",
                url = masterUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = refererUrl
                this.headers = cleanExtraHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        count++

        runCatching {
            val playlist = app.get(masterUrl, headers = playbackHeaders, cookies = activeCookies).text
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
                            this.headers = cleanExtraHeaders
                            this.quality = qualityVal
                        }
                    )
                    count++
                    pendingResHeight = null
                }
            }
        }
        return count
    }

    companion object {
        private const val LOG_TAG = "VidNextPro"

        @Volatile
        var appContext: Context? = null
    }

    private fun copyLogToClipboard(tag: String, content: String, showToastNotice: Boolean = false) {
        val report = "[CS4 VidNextPro] [$tag]\n$content"
        Log.d(LOG_TAG, report)
        val ctx = appContext ?: return
        Handler(Looper.getMainLooper()).post {
            runCatching {
                val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("CS4_Log", report))
                if (showToastNotice) {
                    Toast.makeText(ctx, "CS4: Đã copy log [$tag] vào Clipboard", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                Log.e(LOG_TAG, "Clipboard copy failed", err)
            }
        }
    }

    private fun copyErrorToClipboard(tag: String, error: Throwable, extra: String = "") {
        val report = buildString {
            appendLine("${error.message ?: "Unknown error"}")
            if (extra.isNotBlank()) appendLine("Context: $extra")
            appendLine(error.stackTraceToString())
        }
        Log.e(LOG_TAG, "[$tag] $report")
        copyLogToClipboard(tag, report, showToastNotice = true)
    }
}
