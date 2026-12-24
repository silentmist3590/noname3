package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Element

class EigaProvider : MainAPI() {
    override var mainUrl = "https://pinkueiga.net"
    override var name = "Eiga"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/movies?page=" to "Movies",
        "/tv-series?page=" to "TV-Series",
        "/top/week?page=" to "Top - Week",
        "/top?page=" to "Top - All time",
        "/top/imdb?page=" to "Top - IMDb",
        "/top/tmdb?page=" to "Top - TMDB"
    )

    private val ua = "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"

    private data class LinkData(
        @JsonProperty("eps") val eps: List<Long> = emptyList(),
        @JsonProperty("slug") val slug: String = "",
        @JsonProperty("title") val title: String = "",
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("imdb") val imdb: String? = null,
        @JsonProperty("tmdb") val tmdb: String? = null,
        @JsonProperty("season") val season: Int? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("series") val series: Boolean = false
    )

    private data class Sources(
        @JsonProperty("sources") val sources: List<Src>? = null,
        @JsonProperty("backup") val backup: String? = null,
        @JsonProperty("subs") val subs: List<Sub>? = null,
        @JsonProperty("tracks") val tracks: List<Sub>? = null
    )
    private data class Src(@JsonProperty("file") val file: String? = null)
    private data class Sub(
        @JsonProperty("file") val file: String? = null,
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("label") val label: String? = null,
        @JsonProperty("lang") val lang: String? = null
    )
    private data class SearchResp(@JsonProperty("results") val results: List<SearchItem>? = null)
    private data class SearchItem(
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("thumb") val thumb: String? = null,
        @JsonProperty("year") val year: Int? = null,
        @JsonProperty("format") val format: String? = null
    )

    private fun abs(u: String?): String? {
        if (u.isNullOrBlank()) return null
        return when {
            u.startsWith("http") -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> mainUrl + u
            else -> "$mainUrl/$u"
        }
    }

    private fun slugOf(url: String) = url.substringAfter(mainUrl).trim('/').substringBefore("?").substringAfter("watch/")

    private fun Element.toCard(): SearchResponse? {
        val href = attr("href").ifBlank { return null }
        val title = selectFirst(".card-title")?.text()?.ifBlank { null } ?: return null
        val poster = abs(selectFirst("img")?.attr("src"))
        val sub = selectFirst(".card-sub")?.text().orEmpty()
        val year = Regex("""\d{4}""").find(sub)?.value?.toIntOrNull()
        val isTv = sub.contains("TV", true) || selectFirst(".chip-format")?.text()?.contains("TV", true) == true
        val url = abs(href) ?: return null
        return if (isTv) newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster; this.year = year }
        else newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster; this.year = year }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        return try {
            val url = mainUrl + request.data + page.toString()
            val doc = app.get(url, headers = mapOf("User-Agent" to ua)).document
            val items = doc.select("a.card").mapNotNull { it.toCard() }.distinctBy { it.url }
            val hasNext = items.isNotEmpty() && doc.select(".pager a").any { it.text().contains("Next", true) }
            ClipboardLogger.log("Home", "${request.name} p$page -> ${items.size} hasNext=$hasNext")
            newHomePageResponse(request.name, items, hasNext)
        } catch (t: Throwable) {
            ClipboardLogger.log("Home", "loi: $t")
            null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val res = app.get("$mainUrl/_ajax/search?q=" + java.net.URLEncoder.encode(query, "UTF-8"),
                headers = mapOf("User-Agent" to ua, "X-Requested-With" to "XMLHttpRequest")).text
            parseJson<SearchResp>(res).results.orEmpty().mapNotNull { r ->
                val slug = r.slug ?: return@mapNotNull null
                val title = r.title ?: return@mapNotNull null
                val url = "$mainUrl/$slug"
                val poster = abs(r.thumb)
                if (r.format.equals("TV", true)) newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster; year = r.year }
                else newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster; year = r.year }
            }
        } catch (t: Throwable) {
            ClipboardLogger.log("Search", "loi: $t")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val slug = slugOf(url)
            val pageUrl = "$mainUrl/$slug"
            val doc = app.get(pageUrl, headers = mapOf("User-Agent" to ua)).document
            val watch = app.get("$mainUrl/watch/$slug", headers = mapOf("User-Agent" to ua)).document

            val rawTitle = doc.selectFirst("h1")?.text()?.ifBlank { null }
                ?: watch.selectFirst(".js-fav")?.attr("data-title")?.ifBlank { null }
                ?: doc.title().removePrefix("Watch ").substringBefore(" — ")
            val title = rawTitle.replace(Regex("""\s*\(\d{4}\)\s*$"""), "").trim()
            val fav = watch.selectFirst(".js-fav")
            val year = fav?.attr("data-year")?.toIntOrNull()
                ?: Regex("""\((\d{4})\)""").find(doc.title())?.groupValues?.get(1)?.toIntOrNull()
            val isSeries = fav?.attr("data-format")?.contains("TV", true) == true
            val poster = abs(doc.selectFirst("meta[property=og:image]")?.attr("content"))
            val plot = doc.selectFirst("#tab-overview p")?.text()
            val imdb = Regex("""imdb\.com/title/(tt\d+)""").find(doc.html())?.groupValues?.get(1)
                ?: Regex("""imdb\.com/title/(tt\d+)""").find(watch.html())?.groupValues?.get(1)
            val tmdb = Regex("""themoviedb\.org/(?:movie|tv)/(\d+)""").find(doc.html())?.groupValues?.get(1)
                ?: Regex("""themoviedb\.org/(?:movie|tv)/(\d+)""").find(watch.html())?.groupValues?.get(1)
            val recs = doc.select("#related a.card").mapNotNull { it.toCard() }

            // gom cac server theo (mua, tap)
            data class Ep(val ss: Int, val no: Int, val name: String, val ids: MutableList<Long>)
            val map = LinkedHashMap<Pair<Int, Int>, Ep>()
            for (b in watch.select(".epbtn")) {
                val id = b.attr("data-ep").toLongOrNull() ?: continue
                val ss = b.attr("data-ss").toIntOrNull() ?: 1
                val no = b.attr("data-no").toIntOrNull() ?: 1
                val nm = b.attr("data-name").ifBlank { "Episode $no" }
                map.getOrPut(ss to no) { Ep(ss, no, nm, mutableListOf()) }.ids.add(id)
            }
            ClipboardLogger.log("Load", "$slug series=$isSeries eps=${map.size} imdb=$imdb tmdb=$tmdb")

            fun data(ep: Ep?) = LinkData(
                eps = ep?.ids ?: emptyList(), slug = slug, title = title, year = year,
                imdb = imdb, tmdb = tmdb, season = ep?.ss, episode = ep?.no, series = isSeries
            ).toJson()

            if (isSeries) {
                val episodes = map.values.map { e ->
                    newEpisode(data(e)) { name = e.name; season = e.ss; episode = e.no }
                }
                newTvSeriesLoadResponse(title, pageUrl, TvType.TvSeries, episodes) {
                    posterUrl = poster; this.year = year; this.plot = plot; recommendations = recs
                }
            } else {
                val all = map.values.flatMap { it.ids }.distinct()
                newMovieLoadResponse(title, pageUrl, TvType.Movie,
                    LinkData(eps = all, slug = slug, title = title, year = year, imdb = imdb, tmdb = tmdb).toJson()) {
                    posterUrl = poster; this.year = year; this.plot = plot; recommendations = recs
                }
            }
        } catch (t: Throwable) {
            ClipboardLogger.log("Load", "loi: $t")
            ClipboardLogger.copy()
            null
        }
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        var firstUrl: String? = null
        var onlineSubs = 0
        var viSubFound = false
        val viRegex = Regex("vietnam|viet|^vi$", RegexOption.IGNORE_CASE)
        val subCb: (SubtitleFile) -> Unit = { s ->
            onlineSubs++
            if (viRegex.containsMatchIn(s.lang)) viSubFound = true
            subtitleCallback(s)
        }
        try {
            val d = parseJson<LinkData>(data)
            val ref = "$mainUrl/"
            for ((i, id) in d.eps.withIndex()) {
                try {
                    val res = app.get("$mainUrl/api/v1/episodes/$id/sources?slug=${d.slug}",
                        headers = mapOf("User-Agent" to ua, "Referer" to ref)).text
                    val s = parseJson<Sources>(res)
                    ClipboardLogger.log("Links", "ep=$id src=${s.sources?.size} backup=${!s.backup.isNullOrBlank()}")
                    s.sources.orEmpty().mapNotNull { it.file }.forEach { f ->
                        val u = if (Regex("""\.(m3u8)(\?|$)""").containsMatchIn(f)) f else f.trimEnd('/') + "/index.m3u8"
                        if (firstUrl == null) firstUrl = u
                        callback(newExtractorLink(name, "$name Server ${i + 1}", u, ExtractorLinkType.M3U8) {
                            referer = ref
                            quality = Qualities.Unknown.value
                            headers = mapOf("User-Agent" to ua, "Referer" to ref)
                        })
                        found = true
                    }
                    (s.subs.orEmpty() + s.tracks.orEmpty()).forEach { t ->
                        val u = abs(t.file ?: t.url) ?: return@forEach
                        subCb(SubtitleFile(t.label ?: t.lang ?: "Site", u))
                    }
                    val b = s.backup
                    if (!b.isNullOrBlank()) {
                        try { if (loadExtractor(b, ref, subtitleCallback, callback)) found = true }
                        catch (t: Throwable) { ClipboardLogger.log("Links", "backup loi: $t") }
                    }
                } catch (t: Throwable) {
                    ClipboardLogger.log("Links", "ep=$id loi: $t")
                }
            }

            // WebView fallback neu API khong co nguon
            if (!found) {
                try {
                    ClipboardLogger.log("Links", "WebView fallback")
                    val r = app.get("$mainUrl/watch/${d.slug}",
                        interceptor = WebViewResolver(Regex("""\.m3u8"""), timeout = 20_000L))
                    val u = r.url
                    if (u.contains(".m3u8")) {
                        callback(newExtractorLink(name, "$name WebView", u, ExtractorLinkType.M3U8) { referer = ref })
                        found = true
                    }
                } catch (t: Throwable) { ClipboardLogger.log("Links", "WebView loi: $t") }
            }

            // Phu de OpenSubtitles + SubDL (toi da 8s, khong chan viec phat)
            withTimeoutOrNull(8000L) {
                SubtitleFetcher.fetch(
                    SubtitleFetcher.Query(d.imdb, d.tmdb, d.title, d.year, d.season, d.episode, d.series),
                    subCb
                )
            }

            // Phu de AI da tao (luu san) + tu tao neu chua co phu de nao
            try {
                val ctx = AutoSub.appContext ?: com.lagradost.cloudstream3.CommonActivity.activity?.applicationContext
                val fu = firstUrl
                ClipboardLogger.log("AutoSub", "ctx=${ctx != null} url=${fu != null} onlineSubs=$onlineSubs viSub=$viSubFound groq=${AutoSub.enabled()}")
                if (ctx != null && fu != null) {
                    val key = (d.slug + if (d.series) "_s${d.season}e${d.episode}" else "")
                        .replace(Regex("[^A-Za-z0-9_-]"), "_")
                    AutoSub.cached(ctx, key).forEach { (code, label, bytes) ->
                        val u = LocalSubServer.publish("${key}_$code.srt", bytes)
                        subtitleCallback(SubtitleFile(label, u))
                    }
                    // Chi bo qua AI khi DA co phu de VIET NAM online; phu de ngon ngu khac
                    // (vd. chi co tieng Anh) khong duoc tinh la "da co sub", vi muc tieu
                    // chinh la luon co it nhat 1 sub Viet.
                    if (!AutoSub.isDone(ctx, key) &&
                        (AutoSub.ALWAYS_GENERATE || AutoSub.wasStarted(ctx, key) || !viSubFound)
                    ) {
                        AutoSub.start(ctx, key, d.title, fu, mapOf("User-Agent" to ua, "Referer" to ref))
                    }
                }
            } catch (t: Throwable) { ClipboardLogger.log("AutoSub", "khoi dong loi: $t") }
        } catch (t: Throwable) {
            ClipboardLogger.log("Links", "loi: $t")
        }
        ClipboardLogger.copy()
        return found
    }
}
