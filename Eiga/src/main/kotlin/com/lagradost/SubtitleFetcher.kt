package com.lagradost

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.eiga.BuildConfig
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Phu de tu OpenSubtitles (REST) va SubDL.
 * Key lay tu BuildConfig (dien boi build.gradle.kts tu bien moi truong / local.properties),
 * KHONG con hard-code trong file nay de tranh bi GitHub/Groq quet va thu hoi.
 */
object SubtitleFetcher {
    val OPENSUBTITLES_API_KEY: String get() = BuildConfig.OPENSUBTITLES_API_KEY
    val SUBDL_API_KEY: String get() = BuildConfig.SUBDL_API_KEY
    private const val OS_UA = "Eiga v1"
    // ma ngon ngu OpenSubtitles / SubDL
    private const val LANGS = "en,vi,ja,zh-CN,ko"
    private const val SUBDL_LANGS = "EN,VI,JA,ZH,KO"

    data class Query(
        val imdbId: String?,
        val tmdbId: String?,
        val title: String,
        val year: Int?,
        val season: Int?,
        val episode: Int?,
        val isSeries: Boolean
    )

    private data class OsList(@JsonProperty("data") val data: List<OsItem>? = null)
    private data class OsItem(@JsonProperty("attributes") val attributes: OsAttr? = null)
    private data class OsAttr(
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("release") val release: String? = null,
        @JsonProperty("files") val files: List<OsFile>? = null
    )
    private data class OsFile(@JsonProperty("file_id") val fileId: Long? = null)
    private data class OsDl(@JsonProperty("link") val link: String? = null)

    private data class SdResp(@JsonProperty("subtitles") val subtitles: List<SdSub>? = null)
    private data class SdSub(
        @JsonProperty("url") val url: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("release_name") val release: String? = null
    )

    private fun digits(s: String?) = s?.filter { it.isDigit() }?.trimStart('0').orEmpty()

    suspend fun fetch(q: Query, cb: (SubtitleFile) -> Unit) {
        try { fromSubDl(q, cb) } catch (t: Throwable) { ClipboardLogger.log("Subs", "SubDL loi: $t"); logError(t) }
        try { fromOpenSubs(q, cb) } catch (t: Throwable) { ClipboardLogger.log("Subs", "OpenSubs loi: $t"); logError(t) }
    }

    private suspend fun fromOpenSubs(q: Query, cb: (SubtitleFile) -> Unit) {
        if (OPENSUBTITLES_API_KEY.isBlank() || OPENSUBTITLES_API_KEY.startsWith("YOUR_")) { ClipboardLogger.log("Subs", "OpenSubs: chua co key"); return }
        val params = StringBuilder("languages=$LANGS&order_by=download_count")
        val imdb = digits(q.imdbId)
        if (imdb.isNotEmpty()) params.append("&imdb_id=$imdb")
        else if (!q.tmdbId.isNullOrBlank()) params.append("&tmdb_id=${q.tmdbId}")
        else params.append("&query=${java.net.URLEncoder.encode(q.title, "UTF-8")}")
        if (q.isSeries) {
            q.season?.let { params.append("&season_number=$it") }
            q.episode?.let { params.append("&episode_number=$it") }
        }
        val headers = mapOf("Api-Key" to OPENSUBTITLES_API_KEY, "User-Agent" to OS_UA, "Content-Type" to "application/json")
        val res = app.get("https://api.opensubtitles.com/api/v1/subtitles?$params", headers = headers).text
        val items = parseJson<OsList>(res).data.orEmpty().take(8)
        ClipboardLogger.log("Subs", "OpenSubs: ${items.size} ket qua")
        val seen = HashSet<String>()
        for (it in items) {
            val a = it.attributes ?: continue
            val lang = a.language ?: continue
            if (!seen.add(lang)) continue
            val fid = a.files?.firstOrNull()?.fileId ?: continue
            try {
                val body = mapOf("file_id" to fid, "sub_format" to "srt").toJson()
                val dlRes = app.post(
                    "https://api.opensubtitles.com/api/v1/download", headers = headers,
                    requestBody = body.toRequestBody("application/json".toMediaTypeOrNull())
                )
                // OpenSubtitles doi khi tra 503/429 HTML (qua tai / het quota free tier).
                // Kiem tra code truoc khi parse JSON de tranh exception rac log.
                if (dlRes.code !in 200..299) {
                    ClipboardLogger.log("Subs", "OpenSubs download: HTTP ${dlRes.code} (qua tai/het quota), bo qua ngon ngu $lang")
                    continue
                }
                val link = parseJson<OsDl>(dlRes.text).link ?: continue
                cb(SubtitleFile(langName(lang) + " (OpenSubtitles)", link))
            } catch (t: Throwable) { ClipboardLogger.log("Subs", "OpenSubs download loi: $t") }
        }
    }

    private suspend fun fromSubDl(q: Query, cb: (SubtitleFile) -> Unit) {
        if (SUBDL_API_KEY.isBlank() || SUBDL_API_KEY.startsWith("YOUR_")) { ClipboardLogger.log("Subs", "SubDL: chua co key"); return }
        val params = StringBuilder("api_key=$SUBDL_API_KEY&languages=$SUBDL_LANGS&subs_per_page=15")
        params.append(if (q.isSeries) "&type=tv" else "&type=movie")
        if (!q.imdbId.isNullOrBlank()) params.append("&imdb_id=${q.imdbId}")
        else if (!q.tmdbId.isNullOrBlank()) params.append("&tmdb_id=${q.tmdbId}")
        else params.append("&film_name=${java.net.URLEncoder.encode(q.title, "UTF-8")}")
        if (q.year != null) params.append("&year=${q.year}")
        if (q.isSeries) {
            q.season?.let { params.append("&season_number=$it") }
            q.episode?.let { params.append("&episode_number=$it") }
        }
        val res = app.get("https://api.subdl.com/api/v1/subtitles?$params").text
        val subs = parseJson<SdResp>(res).subtitles.orEmpty()
        ClipboardLogger.log("Subs", "SubDL: ${subs.size} ket qua")
        val seen = HashSet<String>()
        for (s in subs) {
            val url = s.url ?: continue
            val lang = s.language ?: s.lang ?: "?"
            if (!seen.add(lang)) continue
            try {
                val zip = app.get("https://dl.subdl.com$url").body.bytes()
                val local = unzipFirstSub(zip, "subdl_${System.nanoTime()}") ?: continue
                cb(SubtitleFile(langName(lang) + " (SubDL)", local))
            } catch (t: Throwable) { ClipboardLogger.log("Subs", "SubDL zip loi: $t") }
        }
    }

    private fun unzipFirstSub(zip: ByteArray, base: String): String? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                val n = e.name.lowercase()
                if (!e.isDirectory && (n.endsWith(".srt") || n.endsWith(".vtt"))) {
                    val bytes = zin.readBytes()
                    val text = String(bytes, Charsets.UTF_8).removePrefix("﻿")
                    val ext = if (n.endsWith(".vtt")) "vtt" else "srt"
                    return LocalSubServer.publish("$base.$ext", text.toByteArray(Charsets.UTF_8))
                }
                e = zin.nextEntry
            }
        }
        return null
    }

    private fun langName(code: String): String = when (code.lowercase().take(2)) {
        "en" -> "English"; "vi" -> "Vietnamese"; "ja" -> "Japanese"
        "zh" -> "Chinese"; "ko" -> "Korean"; else -> code
    }
}
