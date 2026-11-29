package com.lagradost

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder

/**
 * Plugin EroticMV (nội dung 18+).
 *
 * LƯU Ý: bản này viết "đoán cấu trúc" vì mình không truy cập được eroticmv.com (chặn bot).
 * Phần liệt kê/tìm kiếm dùng heuristic chung cho giao diện WordPress; phần lấy link quét nhiều kiểu
 * (iframe, <video>/<source>, jwplayer "file:", .m3u8/.mp4 trong script, DooPlay ajax, data-*).
 * Khi lỗi, log (kèm đoạn HTML) tự copy vào clipboard để chỉnh selector chính xác.
 */
class EroticMvProvider : MainAPI() {
    override var mainUrl = "https://eroticmv.com"
    override var name = "EroticMV"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.NSFW)

    private val cfKiller = CloudflareKiller()
    private val ua = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private val headers get() = mapOf("User-Agent" to ua)

    /** Thêm chuyên mục thật sau khi xem site, ví dụ "$mainUrl/category/xxx/" to "Tên". */
    override val mainPage = mainPageOf(
        "$mainUrl/" to "Mới nhất",
    )

    // ------------------------------------------------------------------ helpers

    private val skipPath = Regex(
        """/(category|categories|tag|tags|page|author|wp-|feed|contact|about|dmca|privacy|terms|login|register|search|genre|genres)(/|-|$)""",
        RegexOption.IGNORE_CASE
    )

    private suspend fun getDoc(url: String, referer: String? = "$mainUrl/"): Document? = try {
        val res = app.get(url, headers = headers, referer = referer, interceptor = cfKiller)
        EmvLog.log("http", "GET $url -> ${res.code}, ${res.text.length}b")
        if (res.code in listOf(403, 429, 451, 503)) {
            EmvLog.error("http", "HTTP ${res.code} cho $url (Cloudflare/chặn khu vực?). Đầu trang: ${res.text.take(300)}")
        }
        res.document
    } catch (e: Exception) {
        EmvLog.error("http", "GET $url thất bại", e)
        null
    }

    private fun Element.cardImage(): String? {
        val img = selectFirst("img") ?: return null
        val u = listOf("data-src", "data-lazy-src", "data-original", "data-lazy", "src")
            .firstNotNullOfOrNull { k -> img.attr(k).takeIf { it.isNotBlank() && !it.startsWith("data:") } }
        return u?.let { fixUrlNull(it) }
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val seen = HashSet<String>()
        val out = mutableListOf<SearchResponse>()
        for (a in doc.select("a[href]:has(img)")) {
            if (a.parents().any { it.tagName() in setOf("header", "footer", "nav") }) continue
            val href = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (path.length < 3 || skipPath.containsMatchIn(path) || href.contains("#")) continue
            if (!seen.add(href)) continue
            val title = (a.attr("title").takeIf { it.isNotBlank() }
                ?: a.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.parent()?.selectFirst("h1,h2,h3,h4,.title,.entry-title")?.text()
                ?: a.text()).trim()
            if (title.isBlank()) continue
            out += newMovieSearchResponse(title, href, TvType.NSFW) { this.posterUrl = a.cardImage() }
        }
        return out
    }

    private fun cleanTitle(t: String): String =
        t.replace(Regex("""\s*[-–|]\s*[^-–|]*(eroticmv|erotic mv)[^-–|]*$""", RegexOption.IGNORE_CASE), "").trim()

    /** Tên dùng để tìm phụ đề: bỏ [..], (..), 4K/1080p/MV/Official... */
    private fun subtitleQuery(t: String): String =
        cleanTitle(t)
            .replace(Regex("""[\[\(].*?[\]\)]"""), " ")
            .replace(Regex("""(?i)\b(4k|2160p|1080p|720p|480p|fhd|uhd|hd|mv|official|music video|uncensored)\b"""), " ")
            .replace(Regex("""\s+"""), " ").trim()

    // ------------------------------------------------------------------ main page / search

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data.trimEnd('/') + "/page/$page/"
        val doc = getDoc(url)
        val list = doc?.let { parseCards(it) }.orEmpty()
        if (list.isEmpty()) {
            EmvLog.error("main", "Không đọc được thẻ phim từ $url. HTML: ${doc?.body()?.html()?.take(800)}")
        }
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = getDoc("$mainUrl/?s=$q") ?: return emptyList()
        val list = parseCards(doc)
        if (list.isEmpty()) EmvLog.log("search", "Không có kết quả cho '$query'")
        return list
    }

    // ------------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse? {
        val doc = getDoc(url) ?: return null
        val title = cleanTitle(
            doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("h1")?.text() ?: doc.title()
        )
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?.let { fixUrlNull(it) }
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst(".entry-content p, .description p, .post-content p")?.text()
        val tags = doc.select("a[rel=tag]").map { it.text() }.filter { it.isNotBlank() }.distinct()
        val recs = parseCards(doc).filter { it.url != url }.take(12)
        if (title.isBlank()) {
            EmvLog.error("load", "Không đọc được tiêu đề của $url")
            return null
        }
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.recommendations = recs
        }
    }

    // ------------------------------------------------------------------ links

    private fun qualityFrom(text: String?): Int {
        val t = text ?: return Qualities.Unknown.value
        Regex("""(\d{3,4})\s*[pP]""").find(t)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return when {
            Regex("""(?i)4k|uhd|2160""").containsMatchIn(t) -> 2160
            Regex("""(?i)fhd|full\s*hd""").containsMatchIn(t) -> 1080
            Regex("""(?i)\bhd\b""").containsMatchIn(t) -> 720
            Regex("""(?i)\bsd\b""").containsMatchIn(t) -> 480
            else -> Qualities.Unknown.value
        }
    }

    private fun langOf(label: String?, code: String?): String? {
        val c = code?.trim()?.lowercase()?.take(2)?.takeIf { it.length == 2 }
        if (c != null) return c
        val l = label?.lowercase() ?: return null
        return when {
            "viet" in l || "việt" in l || l.startsWith("vi") -> "vi"
            "eng" in l -> "en"
            else -> null
        }
    }

    private inner class Collector(
        val subCb: (SubtitleFile) -> Unit,
        val linkCb: (ExtractorLink) -> Unit
    ) {
        val seen = HashSet<String>()
        val seenSubs = HashSet<String>()
        val siteSubLangs = HashSet<String>()
        var links = 0
        var servers = 0

        val cb: (ExtractorLink) -> Unit = {
            links++
            linkCb(it)
        }

        fun isMedia(u: String) = Regex("""(?i)\.(m3u8|mp4|mkv|webm)(\?|$)""").containsMatchIn(u)

        fun addSub(rawUrl: String, label: String?, code: String?) {
            val u = fixUrlNull(rawUrl) ?: return
            if (!seenSubs.add(u)) return
            val l = langOf(label, code)
            if (l != null) siteSubLangs += l
            runCatching { subCb(SubtitleFile(label ?: code ?: "Subtitle", u)) }
        }

        suspend fun emitMedia(rawUrl: String, referer: String, label: String, quality: Int?) {
            val u = rawUrl.replace("\\/", "/").replace("&amp;", "&")
            if (!seen.add(u)) return
            val origin = runCatching { URI(referer).let { "${it.scheme}://${it.host}" } }.getOrDefault(mainUrl)
            val q = quality ?: qualityFrom(label + " " + u)
            if (u.contains(".m3u8", true)) {
                val gen = M3u8Helper.generateM3u8(
                    source = "$name $label".trim(), streamUrl = u, referer = referer,
                    headers = mapOf("Origin" to origin, "User-Agent" to ua)
                )
                if (gen.isNotEmpty()) gen.forEach { cb(it) }
                else cb(newExtractorLink("$name $label".trim(), "$name $label".trim(), u, ExtractorLinkType.M3U8) {
                    this.referer = referer; this.quality = q; this.headers = mapOf("User-Agent" to ua)
                })
            } else {
                val qn = if (q != Qualities.Unknown.value) " ${q}p" else ""
                cb(newExtractorLink("$name $label".trim(), "$name $label$qn".trim(), u, ExtractorLinkType.VIDEO) {
                    this.referer = referer; this.quality = q; this.headers = mapOf("User-Agent" to ua)
                })
            }
        }

        /** Quét văn bản/HTML: jwplayer "file", <source>, <track>, link .m3u8/.mp4 trần */
        suspend fun scan(rawText: String, referer: String, label: String) {
            val t = rawText.replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=")
            val html = Jsoup.parse(t, referer)

            for (s in html.select("source[src], video[src]")) {
                val lbl = listOf("size", "label", "res", "title", "data-res").firstNotNullOfOrNull { s.attr(it).takeIf { v -> v.isNotBlank() } }
                emitMedia(s.attr("abs:src").ifBlank { s.attr("src") }, referer, label, qualityFrom(lbl).takeIf { lbl != null })
            }
            for (tr in html.select("track[src]")) {
                val kind = tr.attr("kind")
                if (kind.isBlank() || kind in listOf("subtitles", "captions")) {
                    addSub(tr.attr("abs:src").ifBlank { tr.attr("src") }, tr.attr("label").ifBlank { null }, tr.attr("srclang").ifBlank { null })
                }
            }
            // jwplayer: file:"...", label:"720p"
            for (m in Regex("""["']?file["']?\s*:\s*["'](https?://[^"']+)["']""").findAll(t)) {
                val url = m.groupValues[1]
                val tail = t.substring(m.range.last, minOf(t.length, m.range.last + 200))
                val lbl = Regex("""["']?label["']?\s*:\s*["']([^"']+)["']""").find(tail)?.groupValues?.get(1)
                if (Regex("""(?i)\.(vtt|srt|ass)(\?|$)""").containsMatchIn(url)) addSub(url, lbl, null)
                else if (isMedia(url) || url.contains("m3u8", true)) emitMedia(url, referer, label, lbl?.let { qualityFrom(it) })
            }
            // tracks: [{file:"x.vtt", label:"Vietnamese"}]
            for (m in Regex("""["']((?:https?:)?//[^"']+\.(?:vtt|srt|ass))["']""", RegexOption.IGNORE_CASE).findAll(t)) {
                val tail = t.substring(maxOf(0, m.range.first - 120), minOf(t.length, m.range.last + 120))
                val lbl = Regex("""["']?label["']?\s*:\s*["']([^"']+)["']""").find(tail)?.groupValues?.get(1)
                addSub(m.groupValues[1], lbl, null)
            }
            // link trần
            for (m in Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|mkv|webm)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).findAll(t)) {
                emitMedia(m.value, referer, label, null)
            }
        }

        suspend fun handleEmbed(rawUrl: String, referer: String, depth: Int, label: String) {
            val u = (fixUrlNull(rawUrl) ?: return).replace("&amp;", "&")
            if (!u.startsWith("http")) return
            if (isMedia(u)) {
                emitMedia(u, referer, label, null)
                return
            }
            if (!seen.add(u)) return
            servers++
            EmvLog.log("links", "embed[$depth] $label -> $u")
            val handled = try {
                loadExtractor(u, referer, subCb, cb)
            } catch (e: Exception) {
                EmvLog.log("links", "loadExtractor lỗi: $e")
                false
            }
            if (!handled && depth < 2) {
                try {
                    val r = app.get(u, referer = referer, headers = headers)
                    scan(r.text, u, label)
                    for (f in r.document.select("iframe[src], iframe[data-src]")) {
                        handleEmbed(f.attr("abs:src").ifBlank { f.attr("abs:data-src") }, u, depth + 1, label)
                    }
                } catch (e: Exception) {
                    EmvLog.log("links", "mở embed lỗi $u: $e")
                }
            }
        }
    }

    private fun decodeMaybeBase64(v: String): String {
        if (v.startsWith("http") || v.startsWith("//") || v.contains("<iframe")) return v
        if (!Regex("""^[A-Za-z0-9+/=]{20,}$""").matches(v)) return v
        return runCatching { String(Base64.decode(v, Base64.DEFAULT)) }.getOrDefault(v)
    }

    private fun extractSrc(html: String): String? =
        Regex("""src=["']([^"']+)["']""").find(html)?.groupValues?.get(1)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = try {
            app.get(data, headers = headers, referer = "$mainUrl/", interceptor = cfKiller)
        } catch (e: Exception) {
            EmvLog.error("links", "Không mở được $data", e)
            return false
        }
        val doc = res.document
        val c = Collector(subtitleCallback, callback)
        val pageTitle = cleanTitle(
            doc.selectFirst("meta[property=og:title]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("h1")?.text() ?: doc.title()
        )

        // 1) quét chính trang (video/source/track/jwplayer/link trần)
        c.scan(res.text, data, "")

        // 2) DooPlay: danh sách server qua admin-ajax
        for (li in doc.select("li[data-post][data-nume]")) {
            val label = li.text().ifBlank { "Server ${li.attr("data-nume")}" }
            try {
                val r = app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    data = mapOf(
                        "action" to "doo_player_ajax",
                        "post" to li.attr("data-post"),
                        "nume" to li.attr("data-nume"),
                        "type" to li.attr("data-type").ifBlank { "movie" }
                    ),
                    referer = data,
                    headers = headers + mapOf("X-Requested-With" to "XMLHttpRequest"),
                    interceptor = cfKiller
                )
                val embed = Regex(""""embed_url"\s*:\s*"([^"]+)"""").find(r.text)?.groupValues?.get(1)
                    ?.replace("\\/", "/")?.replace("\\\"", "\"")
                val url = embed?.let { if (it.contains("<iframe")) extractSrc(it) else it }
                if (url != null) c.handleEmbed(url, data, 0, label)
            } catch (e: Exception) {
                EmvLog.log("links", "doo_player_ajax lỗi: $e")
            }
        }

        // 3) iframe có sẵn trong trang
        for ((i, f) in doc.select("iframe").withIndex()) {
            val src = listOf("src", "data-src", "data-lazy-src", "data-litespeed-src")
                .firstNotNullOfOrNull { f.attr(it).takeIf { v -> v.isNotBlank() } } ?: continue
            c.handleEmbed(src, data, 0, "Server ${i + 1}")
        }

        // 4) nút/tab server dùng data-*  (có thể là link hoặc base64)
        val attrs = listOf("data-embed", "data-url", "data-link", "data-video", "data-iframe", "data-player", "data-src")
        for ((i, el) in doc.select("[data-embed],[data-url],[data-link],[data-video],[data-iframe],[data-player]").withIndex()) {
            if (el.tagName() in setOf("iframe", "img")) continue
            val raw = attrs.firstNotNullOfOrNull { el.attr(it).takeIf { v -> v.isNotBlank() } } ?: continue
            val decoded = decodeMaybeBase64(raw)
            val url = if (decoded.contains("<iframe")) extractSrc(decoded) else decoded
            if (url != null) c.handleEmbed(url, data, 0, el.text().ifBlank { "Server ${i + 1}" })
        }

        EmvLog.log("links", "tìm thấy ${c.links} link, ${c.servers} embed, phụ đề trang: ${c.siteSubLangs}")

        // 5) phụ đề tự động (vi trước, en sau)
        val q = subtitleQuery(pageTitle)
        if (q.isNotBlank()) {
            try {
                EmvSubs.fetch(q, null, null, null, c.siteSubLangs, subtitleCallback)
            } catch (e: Exception) {
                EmvLog.log("subs", "lỗi tải phụ đề: $e")
            }
        }

        if (c.links == 0) {
            val iframes = doc.select("iframe").joinToString(" | ") { it.outerHtml().take(160) }
            EmvLog.error(
                "links",
                "Không bắt được link nào cho $data. iframe: $iframes. HTML (đoạn đầu body): ${doc.body().html().take(1200)}"
            )
        }
        return c.links > 0
    }
}
