package com.lagradost

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.SubtitleHelper
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URLEncoder
import java.util.zip.ZipInputStream

/** Lưu cấu hình (API key, ngôn ngữ) trong SharedPreferences của máy — không nằm trong mã nguồn. */
object EmvPrefs {
    var ctx: Context? = null
    private const val FILE = "emv_plugin"

    fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun showSettings(c: Context) {
        val p = prefs(c)
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val fields = LinkedHashMap<String, EditText>()
        fun add(label: String, key: String, secret: Boolean = false, def: String = "") {
            box.addView(TextView(c).apply { text = label; setPadding(0, 24, 0, 0) })
            val et = EditText(c).apply {
                setText(p.getString(key, def))
                setSingleLine(true)
                if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            fields[key] = et
            box.addView(et)
        }
        add("Ngôn ngữ phụ đề muốn tải (mã 2 chữ, cách nhau dấu phẩy)", "langs", def = "vi,en")
        add("SubDL API key (subdl.com → API)", "subdl_key", secret = true)
        add("OpenSubtitles API key (opensubtitles.com → API consumers)", "os_key", secret = true)
        add("OpenSubtitles username", "os_user")
        add("OpenSubtitles password", "os_pass", secret = true)

        AlertDialog.Builder(c)
            .setTitle("EroticMV – phụ đề tự động")
            .setView(ScrollView(c).apply { addView(box) })
            .setPositiveButton("Lưu") { _, _ ->
                val ed = p.edit()
                fields.forEach { (k, v) -> ed.putString(k, v.text.toString().trim()) }
                ed.apply()
                EmvSubs.resetToken()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }
}

/**
 * Tự tải phụ đề từ OpenSubtitles (API v1, link .srt trực tiếp) và SubDL (file .zip -> giải nén -> file:// trong cache).
 * Chỉ chạy khi đã nhập key trong cài đặt của plugin.
 */
object EmvSubs {
    private val mapper = jacksonObjectMapper()
    private const val UA = "CloudStream-EroticMV v1.0"
    private var osToken: String? = null

    fun resetToken() {
        osToken = null
    }

    private fun langName(code: String): String =
        SubtitleHelper.fromTwoLettersToLanguage(code) ?: code.uppercase()

    suspend fun fetch(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?,
        haveLangs: Set<String>,
        callback: (SubtitleFile) -> Unit
    ) {
        val c = EmvPrefs.ctx ?: return
        val p = EmvPrefs.prefs(c)
        val langs = (p.getString("langs", "vi,en") ?: "vi,en")
            .split(",").map { it.trim().lowercase().take(2) }.filter { it.isNotEmpty() }.distinct()
        val want = langs.filter { it !in haveLangs }
        if (want.isEmpty()) {
            EmvLog.log("subs", "Tubi đã có đủ phụ đề cho $langs, bỏ qua tải ngoài")
            return
        }
        val subdlKey = p.getString("subdl_key", "").orEmpty()
        val osKey = p.getString("os_key", "").orEmpty()
        if (subdlKey.isBlank() && osKey.isBlank()) {
            EmvLog.log("subs", "Chưa nhập API key phụ đề (Extensions → bánh răng của EroticMV)")
            return
        }
        // Thứ tự theo cấu hình (mặc định vi trước en). Mỗi ngôn ngữ lấy 1 phụ đề: OpenSubtitles trước, không có thì SubDL.
        for (lang in want) {
            var got = false
            val cb: (SubtitleFile) -> Unit = { got = true; callback(it) }
            if (osKey.isNotBlank()) {
                try {
                    openSubtitles(osKey, p.getString("os_user", "").orEmpty(),
                        p.getString("os_pass", "").orEmpty(), title, year, season, episode, lang, cb)
                } catch (e: Exception) {
                    EmvLog.log("opensubtitles", "$lang lỗi: $e")
                }
            }
            if (!got && subdlKey.isNotBlank()) {
                try {
                    subdl(subdlKey, title, year, season, episode, lang, cb)
                } catch (e: Exception) {
                    EmvLog.log("subdl", "$lang lỗi: $e")
                }
            }
            if (!got) EmvLog.log("subs", "Không tìm thấy phụ đề '$lang' cho '$title'")
        }
    }

    // ------------------------------------------------------------------ OpenSubtitles

    private suspend fun osLogin(key: String, user: String, pass: String): String? {
        osToken?.let { return it }
        if (user.isBlank() || pass.isBlank()) {
            EmvLog.log("opensubtitles", "Thiếu username/password (cần để lấy link tải)")
            return null
        }
        val body = mapper.writeValueAsString(mapOf("username" to user, "password" to pass))
            .toRequestBody("application/json".toMediaTypeOrNull())
        val res = app.post(
            "https://api.opensubtitles.com/api/v1/login",
            headers = mapOf("Api-Key" to key, "User-Agent" to UA, "Accept" to "application/json"),
            requestBody = body
        )
        EmvLog.log("opensubtitles", "login HTTP ${res.code}")
        val tok = mapper.readTree(res.text).get("token")?.asText()
        osToken = tok
        return tok
    }

    private suspend fun openSubtitles(
        key: String, user: String, pass: String,
        title: String, year: Int?, season: Int?, episode: Int?,
        lang: String, callback: (SubtitleFile) -> Unit
    ) {
        val token = osLogin(key, user, pass) ?: return
        // Tham số của OpenSubtitles phải viết thường và xếp theo thứ tự chữ cái
        val q = sortedMapOf<String, String>()
        q["languages"] = lang
        q["query"] = URLEncoder.encode(title, "UTF-8")
        if (season != null && episode != null) {
            q["type"] = "episode"
            q["season_number"] = season.toString()
            q["episode_number"] = episode.toString()
        } else {
            q["type"] = "movie"
            if (year != null) q["year"] = year.toString()
        }
        val url = "https://api.opensubtitles.com/api/v1/subtitles?" + q.entries.joinToString("&") { "${it.key}=${it.value}" }
        val res = app.get(url, headers = mapOf("Api-Key" to key, "User-Agent" to UA, "Accept" to "application/json"))
        EmvLog.log("opensubtitles", "search $lang HTTP ${res.code}: ${res.text.take(300)}")
        val data = mapper.readTree(res.text).get("data") ?: return
        val best = data.maxByOrNull { it.get("attributes")?.get("download_count")?.asInt() ?: 0 } ?: return
        val fileId = best.get("attributes")?.get("files")?.firstOrNull()?.get("file_id")?.asLong() ?: return

        val dBody = mapper.writeValueAsString(mapOf("file_id" to fileId, "sub_format" to "srt"))
            .toRequestBody("application/json".toMediaTypeOrNull())
        val dl = app.post(
            "https://api.opensubtitles.com/api/v1/download",
            headers = mapOf(
                "Api-Key" to key, "User-Agent" to UA, "Accept" to "application/json",
                "Authorization" to "Bearer $token"
            ),
            requestBody = dBody
        )
        EmvLog.log("opensubtitles", "download HTTP ${dl.code}: ${dl.text.take(200)}")
        val link = mapper.readTree(dl.text).get("link")?.asText() ?: return
        callback(newSubtitleFile("${langName(lang)} (OpenSubtitles)", link))
    }

    // ------------------------------------------------------------------ SubDL

    private suspend fun subdl(
        key: String, title: String, year: Int?, season: Int?, episode: Int?,
        lang: String, callback: (SubtitleFile) -> Unit
    ) {
        val isTv = season != null && episode != null
        val sb = StringBuilder("https://api.subdl.com/api/v1/subtitles?api_key=$key")
        sb.append("&film_name=").append(URLEncoder.encode(title, "UTF-8"))
        sb.append("&type=").append(if (isTv) "tv" else "movie")
        sb.append("&languages=").append(lang.uppercase())
        sb.append("&subs_per_page=15")
        if (year != null && !isTv) sb.append("&year=$year")
        if (isTv) sb.append("&season_number=$season&episode_number=$episode")
        val res = app.get(sb.toString(), headers = mapOf("User-Agent" to UA))
        EmvLog.log("subdl", "search $lang HTTP ${res.code}: ${res.text.take(300)}")
        val subs: JsonNode = mapper.readTree(res.text).get("subtitles") ?: return
        // ưu tiên đúng tập, sau đó đến gói cả mùa
        val pick = subs.firstOrNull { it.get("episode")?.asInt() == episode && episode != null }
            ?: subs.firstOrNull() ?: return
        val path = pick.get("url")?.asText() ?: return
        val local = zipToLocalSrt("https://dl.subdl.com$path", episode) ?: return
        callback(newSubtitleFile("${langName(lang)} (SubDL)", local))
    }

    private suspend fun zipToLocalSrt(zipUrl: String, episode: Int?): String? {
        val c = EmvPrefs.ctx ?: return null
        val bytes = app.get(zipUrl, headers = mapOf("User-Agent" to UA)).body.bytes()
        var chosenName: String? = null
        var chosen: ByteArray? = null
        ZipInputStream(bytes.inputStream()).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                val n = e.name
                if (!e.isDirectory && Regex("""(?i)\.(srt|vtt|ass|ssa)$""").containsMatchIn(n)) {
                    val data = zis.readBytes()
                    val matchesEp = episode != null &&
                        Regex("""(?i)(?:e|x|ep)\W?0*$episode(?!\d)""").containsMatchIn(n)
                    if (chosen == null || matchesEp) {
                        chosenName = n
                        chosen = data
                        if (matchesEp) break
                    }
                }
                e = zis.nextEntry
            }
        }
        val data = chosen ?: return null
        val ext = chosenName!!.substringAfterLast('.', "srt").lowercase()
        val dir = File(c.cacheDir, "emv_subs").apply { mkdirs() }
        val f = File(dir, "${kotlin.math.abs(zipUrl.hashCode())}_${episode ?: 0}.$ext")
        f.writeBytes(data)
        return Uri.fromFile(f).toString()
    }
}
