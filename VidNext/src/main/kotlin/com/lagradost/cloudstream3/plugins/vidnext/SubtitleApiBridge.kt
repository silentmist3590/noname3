package com.lagradost.cloudstream3.plugins.vidnext

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

object SubtitleApiBridge {
    private const val LANGUAGES = "vi,en"
    private const val OPENSUBTITLES_API_KEY = "OHFlEutMFovpvfcNEgdZ34pPIB2IptP6"
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"

    suspend fun fetchExternalSubtitles(
        tmdbOrImdbId: String,
        season: Int? = null,
        episode: Int? = null,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        fetchOpenSubtitles(tmdbOrImdbId, season, episode, subtitleCallback, onError)
        fetchSubDl(tmdbOrImdbId, season, episode, subtitleCallback, onError)
    }

    private suspend fun fetchOpenSubtitles(
        id: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        if (OPENSUBTITLES_API_KEY.isBlank()) return
        try {
            val isImdb = id.startsWith("tt")
            val queryParam = if (isImdb) "imdb_id=${id.removePrefix("tt")}" else "tmdb_id=$id"
            val epSuffix = if (season != null && episode != null) "&season_number=$season&episode_number=$episode" else ""
            val url = "https://api.opensubtitles.com/api/v1/subtitles?$queryParam&languages=$LANGUAGES$epSuffix"
            val headers = mapOf(
                "Api-Key" to OPENSUBTITLES_API_KEY,
                "User-Agent" to "CS4Plugin v1.0",
                "Accept" to "application/json"
            )
            val bodyText = app.get(url, headers = headers, timeout = 10L).text
            val json = JSONObject(bodyText)
            val data = json.optJSONArray("data") ?: return
            for (i in 0 until minOf(data.length(), 8)) {
                val attrs = data.getJSONObject(i).optJSONObject("attributes") ?: continue
                val lang = attrs.optString("language", "en")
                val release = attrs.optString("release", "OpenSub #${i + 1}")
                val files = attrs.optJSONArray("files")
                val fileId = files?.optJSONObject(0)?.optString("file_id") ?: continue
                val dlBody = "{\"file_id\":$fileId}"
                val dlRes = app.post(
                    "https://api.opensubtitles.com/api/v1/download",
                    headers = headers + ("Content-Type" to "application/json"),
                    requestBody = dlBody.toRequestBody("application/json".toMediaType()),
                    timeout = 8L
                ).text
                val link = JSONObject(dlRes).optString("link")
                if (link.isNotBlank()) {
                    subtitleCallback.invoke(SubtitleFile("OpenSub [$lang] $release", link))
                }
            }
        } catch (t: Throwable) {
            if (t.javaClass.name.contains("CancellationException")) throw t
            onError("OpenSubtitles", t)
        }
    }

    private suspend fun fetchSubDl(
        id: String,
        season: Int?,
        episode: Int?,
        subtitleCallback: (SubtitleFile) -> Unit,
        onError: (String, Throwable) -> Unit
    ) {
        if (SUBDL_API_KEY.isBlank()) return
        try {
            val isImdb = id.startsWith("tt")
            val idParam = if (isImdb) "imdb_id=$id" else "tmdb_id=$id"
            val epSuffix = if (season != null && episode != null) "&type=tv&season_number=$season&episode_number=$episode" else "&type=movie"
            val url = "https://api.subdl.com/api/v1/subtitles?api_key=$SUBDL_API_KEY&$idParam&languages=$LANGUAGES$epSuffix"
            val bodyText = app.get(url, timeout = 10L).text
            val json = JSONObject(bodyText)
            val subs = json.optJSONArray("subtitles") ?: return
            for (i in 0 until minOf(subs.length(), 8)) {
                val item = subs.getJSONObject(i)
                val lang = item.optString("lang", "en")
                val release = item.optString("release_name", "SubDL #${i + 1}")
                val rawUrl = item.optString("url")
                if (rawUrl.isNotBlank()) {
                    val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://dl.subdl.com$rawUrl"
                    subtitleCallback.invoke(SubtitleFile("SubDL [$lang] $release", fullUrl))
                }
            }
        } catch (t: Throwable) {
            if (t.javaClass.name.contains("CancellationException")) throw t
            onError("SubDL", t)
        }
    }
}
