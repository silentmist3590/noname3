package com.lagradost

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.lagradost.cloudstream3.app
import com.lagradost.ko18.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Tự tạo phụ đề AI: tải audio từ HLS -> Groq Whisper (nhận dạng) -> Groq LLM (dịch) -> lưu file .srt.
 * File lưu ở bộ nhớ app (để lần sau dùng lại) và trong thư mục Download/18ko (để upload lên OpenSubtitles/SubDL).
 */
object AutoSub {
    /** Dán Groq API key vào đây (nếu đẩy repo công khai, Groq có thể tự thu hồi key). */
    val GROQ_API_KEY: String get() = BuildConfig.GROQ_API_KEY
    /** true = luôn tạo phụ đề AI, kể cả khi OpenSubtitles/SubDL đã có. */
    const val ALWAYS_GENERATE = false

    private const val STT_MODEL = "whisper-large-v3-turbo"
    private val LLM_PREFERRED = listOf(
        "llama-3.3-70b-versatile",
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b",
        "qwen/qwen3-32b",
        "meta-llama/llama-4-scout-17b-16e-instruct",
        "llama-3.1-8b-instant"
    )
   private val llmFailed = HashSet<String>()
    @Volatile private var llmModel: String? = null
    @Volatile private var groqKeyInvalid: Boolean = false
    private val TRANSLATE_LINE_RE = Regex("""^\s*(\d+)\s*[|.:)\-]\s*(.*)$""")

    private suspend fun translateWithGroqLlm(lines: List<String>, srcLang: String, target: String): List<String>? {
        if (!enabled() || groqKeyInvalid || lines.isEmpty()) return null
        val out = ArrayList<String>(lines.size)
        for (batch in lines.chunked(40)) {
            if (groqKeyInvalid) return null
            val prompt = "Translate these numbered subtitle lines from $srcLang to $target. " +
                "They are dialogue from a film; translate faithfully and naturally, keep each line short. " +
                "Reply with ONLY the lines in the format N|translation, same numbers, one per line, no commentary.\n\n" +
                batch.mapIndexed { i, s -> "${i + 1}|$s" }.joinToString("\n")
            var map: Map<Int, String>? = null
            for (attempt in 0 until 3) {
                if (groqKeyInvalid) return null
                val model = pickModel() ?: return null
                val json = groqMapper.writeValueAsString(
                    mapOf(
                        "model" to model,
                        "temperature" to 0.2,
                        "messages" to listOf(mapOf("role" to "user", "content" to prompt))
                    )
                )
                val resp = groqPost(
                    "https://api.groq.com/openai/v1/chat/completions",
                    json.toRequestBody("application/json".toMediaType())
                )
                if (resp == null) {
                    if (groqKeyInvalid) return null
                    llmFailed.add(model)
                    llmModel = null
                    continue
                }
                val content = try {
                    groqMapper.readValue(resp, ChatResp::class.java).choices?.firstOrNull()?.message?.content
                } catch (_: Throwable) { null }
                val parsed = HashMap<Int, String>()
                content?.lines()?.forEach { l ->
                    val m = TRANSLATE_LINE_RE.find(l)
                    if (m != null) m.groupValues[1].toIntOrNull()?.let { n -> parsed[n] = m.groupValues[2].trim() }
                }
                if (parsed.size >= (batch.size * 0.5).toInt().coerceAtLeast(1)) {
                    map = parsed
                    break
                }
                ClipboardLogger.log("AutoSub", "dich: model $model tra sai dinh dang (${parsed.size}/${batch.size}), thu model khac")
                llmFailed.add(model)
                llmModel = null
            }
            if (map == null) return null
            for ((i, s) in batch.withIndex()) out.add((map[i + 1] ?: s).replace('\n', ' '))
            delay(1200)
        }
        return out
    }

    /** Dịch file SRT/VTT ngoại ngữ (ko/ja/zh/...) sang Tiếng Việt: ưu tiên Groq LLM (giống Eiga), lỗi/401 tự fallback GTX/MyMemory. */
    suspend fun translateSrtWithGroqToVi(srtText: String, srcLang: String = "auto"): String {
        val cleaned = srtText.replace("\r\n", "\n").removePrefix("WEBVTT").trim()
        val blocks = cleaned.split(Regex("""\n{2,}"""))
        val indices = ArrayList<Int>()
        val rawTexts = ArrayList<String>()
        val parsed = blocks.map { it.lines().toMutableList() }

        for ((bi, lines) in parsed.withIndex()) {
            val timeIdx = lines.indexOfFirst { it.contains("-->") }
            if (timeIdx == -1 || timeIdx + 1 >= lines.size) continue
            val text = lines.subList(timeIdx + 1, lines.size)
                .joinToString(" ")
                .replace(Regex("""<[^>]+>"""), "")
                .trim()
            if (text.isBlank()) continue
            indices.add(bi)
            rawTexts.add(text)
        }
        if (rawTexts.isEmpty()) return srtText

        val srcName = when (toIsoLang(srcLang)) {
            "ko" -> "Korean"
            "ja" -> "Japanese"
            "zh-CN" -> "Chinese"
            "en" -> "English"
            else -> srcLang
        }

        val translated = translateWithGroqLlm(rawTexts, srcName, "Vietnamese")
            ?: translateFree(rawTexts, srcLang, "vi")
            ?: return srtText

        for ((i, bi) in indices.withIndex()) {
            val lines = parsed[bi]
            val timeIdx = lines.indexOfFirst { it.contains("-->") }
            if (timeIdx == -1) continue
            val timeLine = lines[timeIdx].replace(Regex("""(\d{2}:\d{2}:\d{2})\.(\d{3})"""), "$1,$2")
            val kept = ArrayList<String>()
            kept.add((i + 1).toString())
            kept.add(timeLine)
            kept.add(translated.getOrNull(i) ?: rawTexts[i])
            lines.clear()
            lines.addAll(kept)
        }
        return indices.joinToString("\n\n") { bi -> parsed[bi].joinToString("\n") }
    }

    /** Hỏi Groq xem tài khoản có model chat nào, chọn model phù hợp nhất. */
    private suspend fun pickModel(): String? {
        if (groqKeyInvalid) return null
        llmModel?.let { return it }
        try {
            val r = app.get(
                "https://api.groq.com/openai/v1/models",
                headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"),
                timeout = 30
            )
            if (r.code == 401 || r.code == 403) {
                groqKeyInvalid = true
                ClipboardLogger.log("AutoSub", "Groq ${r.code} khi lay models: kiem tra GROQ_API_KEY trong GitHub Secrets")
                return null
            }
            if (r.code !in 200..299) {
                ClipboardLogger.log("AutoSub", "models HTTP ${r.code}: ${r.text.take(160)}")
                return null
            }
            val ids = Regex(""""id"\s*:\s*"([^"]+)"""").findAll(r.text).map { it.groupValues[1] }.toList()
            ClipboardLogger.log("AutoSub", "models: ${ids.joinToString(",")}")
            val bad = Regex("whisper|guard|tts|orpheus|playai|allam|safeguard|embed", RegexOption.IGNORE_CASE)
            val ok = ids.filter { it !in llmFailed && !bad.containsMatchIn(it) }
            val m = LLM_PREFERRED.firstOrNull { it in ok } ?: ok.firstOrNull()
            llmModel = m
            ClipboardLogger.log("AutoSub", "model dich: $m")
            return m
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "lay danh sach model loi: $t")
            return null
        }
    }
    }

    private const val CHUNK_SECONDS = 240.0
    private val TARGETS = listOf("vi" to "Vietnamese")

    private val running = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var appContext: Context? = null

    fun enabled() = GROQ_API_KEY.isNotBlank() && !GROQ_API_KEY.startsWith("YOUR_")

    private fun dir(ctx: Context, key: String): File {
        val d = File(ctx.filesDir, "18ko_subs/$key").apply { mkdirs() }
        val ver = File(d, "ver")
        if (!ver.exists() || ver.readText() != "2") {
            d.listFiles()?.forEach { f -> if (!f.name.endsWith(".tsv") && f.name != "ver") f.delete() }
            ver.writeText("2")
        }
        return d
    }

    fun isDone(ctx: Context, key: String) = File(dir(ctx, key), "done").exists()
    fun wasStarted(ctx: Context, key: String) = File(dir(ctx, key), "started").exists()

    /** (tên file, nhãn, nội dung) của các phụ đề AI đã tạo. */
    fun cached(ctx: Context, key: String): List<Triple<String, String, ByteArray>> {
        val out = ArrayList<Triple<String, String, ByteArray>>()
        dir(ctx, key).listFiles()?.filter { it.name.endsWith(".srt") }?.sortedBy { it.name }?.forEach { f ->
            val code = f.name.removeSuffix(".srt")
            val label = when {
                code.startsWith("orig_") -> code.removePrefix("orig_") + " (AI)"
                else -> (TARGETS.firstOrNull { it.first == code }?.second ?: code) + " (AI)"
            }
            out.add(Triple(code, label, f.readBytes()))
        }
        return out
    }

    fun start(ctx: Context, key: String, title: String, playlistUrl: String, headers: Map<String, String>) {
        if (!enabled()) { ClipboardLogger.log("AutoSub", "chua co GROQ_API_KEY"); return }
        if (!running.add(key)) { ClipboardLogger.log("AutoSub", "$key dang chay"); return }
        ClipboardLogger.log("AutoSub", "bat dau $key")
        scope.launch {
            try {
                File(dir(ctx, key), "started").writeText("1")
                run(ctx, key, title, playlistUrl, headers)
            } catch (t: Throwable) {
                ClipboardLogger.log("AutoSub", "loi: $t")
            } finally {
                running.remove(key)
                ClipboardLogger.copy()
            }
        }
    }

    private class Seg(val url: String, val dur: Double)
    private class Line(val start: Double, val end: Double, val text: String)

    private suspend fun run(ctx: Context, key: String, title: String, playlistUrl: String, headers: Map<String, String>) {
        val d = dir(ctx, key)
        if (File(d, "done").exists()) return
        ClipboardLogger.log("AutoSub", "playlist: ${playlistUrl.take(80)}")
        val segs = loadSegments(playlistUrl, headers)
        if (segs.isEmpty()) { ClipboardLogger.log("AutoSub", "playlist rong"); return }

        // Chia chunk theo thời lượng
        val chunks = ArrayList<MutableList<Seg>>()
        val starts = ArrayList<Double>()
        var cur = ArrayList<Seg>()
        var acc = 0.0
        var t0 = 0.0
        for (s in segs) {
            if (cur.isNotEmpty() && acc >= CHUNK_SECONDS) {
                chunks.add(cur); starts.add(t0); t0 += acc; cur = ArrayList(); acc = 0.0
            }
            cur.add(s); acc += s.dur
        }
        if (cur.isNotEmpty()) { chunks.add(cur); starts.add(t0) }
        ClipboardLogger.log("AutoSub", "$key: ${segs.size} segment, ${chunks.size} chunk")

        for ((ci, chunk) in chunks.withIndex()) {
            val tsv = File(d, "c$ci.tsv")
            if (!tsv.exists()) {
                val audio = downloadAudio(chunk, headers)
                if (audio == null) { ClipboardLogger.log("AutoSub", "chunk $ci: khong tach duoc audio"); ClipboardLogger.copy(false); return }
                val wav = decodeToWav16k(audio.first, audio.second, d)
                if (wav == null) { ClipboardLogger.log("AutoSub", "chunk $ci: giai ma audio loi"); ClipboardLogger.copy(false); return }
                val tr = transcribe(wav)
                if (tr == null) { ClipboardLogger.log("AutoSub", "chunk $ci: Whisper loi"); ClipboardLogger.copy(false); return }
                val sb = StringBuilder("#lang\t${tr.first}\n")
                for (l in tr.second) {
                    sb.append(l.start + starts[ci]).append('\t').append(l.end + starts[ci]).append('\t')
                        .append(l.text.replace('\t', ' ').replace('\n', ' ')).append('\n')
                }
                tsv.writeText(sb.toString())
                ClipboardLogger.log("AutoSub", "chunk $ci: ${tr.second.size} cau (${tr.first})")
                ClipboardLogger.copy(false)
            }
            val (lang, lines) = readTsv(tsv)
            for ((code, name) in TARGETS) {
                val f = File(d, "c$ci.$code.tr")
                if (f.exists() || lines.isEmpty()) continue
                if (lang.startsWith(name.lowercase())) {
                    f.writeText(lines.joinToString("\n") { it.text })
                    continue
                }
                val tr = translate(lines.map { it.text }, lang, name)
                if (tr == null) {
                    ClipboardLogger.log("AutoSub", "chunk $ci: dich $name loi, dung (lan sau se tiep tuc)")
                    rebuild(d, chunks.size); ClipboardLogger.copy(false); return
                }
                f.writeText(tr.joinToString("\n"))
            }
            rebuild(d, chunks.size)
        }
        File(d, "done").writeText("1")
        // Lưu ra thư mục Download/18ko
        val safe = title.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().ifBlank { key }
        var savedCount = 0
        d.listFiles()?.filter { it.name.endsWith(".srt") }?.forEach { f ->
            val code = f.name.removeSuffix(".srt").removePrefix("orig_")
            export(ctx, "$safe [$key] $code.srt", f.readBytes())
            savedCount++
        }
        ClipboardLogger.log("AutoSub", "xong $key, da luu vao Download/18ko")
        notifyDone(title, savedCount)
    }

    private fun notifyDone(title: String, savedCount: Int) {
        try {
            val act = com.lagradost.cloudstream3.CommonActivity.activity ?: return
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(
                        act,
                        "18ko: đã tạo xong phụ đề cho \"$title\" ($savedCount file, đã lưu vào Download/18ko)",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    private fun readTsv(f: File): Pair<String, List<Line>> {
        var lang = "unknown"
        val out = ArrayList<Line>()
        f.readLines().forEach { ln ->
            if (ln.startsWith("#lang\t")) { lang = ln.substringAfter('\t').lowercase(); return@forEach }
            val p = ln.split('\t', limit = 3)
            if (p.size == 3) out.add(Line(p[0].toDoubleOrNull() ?: 0.0, p[1].toDoubleOrNull() ?: 0.0, p[2]))
        }
        return lang to out
    }

    private fun rebuild(d: File, n: Int) {
        val orig = StringBuilder()
        var idx = 1
        var lang = "unknown"
        val tr = TARGETS.associate { it.first to StringBuilder() }
        val tIdx = TARGETS.associate { it.first to 1 }.toMutableMap()
        for (ci in 0 until n) {
            val tsv = File(d, "c$ci.tsv")
            if (!tsv.exists()) break
            val (l, lines) = readTsv(tsv)
            if (lang == "unknown") lang = l
            for (ln in lines) { orig.append(srt(idx++, ln.start, ln.end, ln.text)) }
            for ((code, _) in TARGETS) {
                val f = File(d, "c$ci.$code.tr")
                if (!f.exists()) continue
                val texts = f.readText().split("\n")
                for ((i, ln) in lines.withIndex()) {
                    val k = tIdx[code]!!
                    tr[code]!!.append(srt(k, ln.start, ln.end, texts.getOrNull(i) ?: ln.text))
                    tIdx[code] = k + 1
                }
            }
        }
        val langName = lang.replaceFirstChar { it.uppercase() }
        if (orig.isNotEmpty()) File(d, "orig_$langName.srt").writeText(orig.toString())
        for ((code, sb) in tr) if (sb.isNotEmpty()) File(d, "$code.srt").writeText(sb.toString())
    }

    private fun ts(t: Double): String {
        val ms = (t * 1000).toLong().coerceAtLeast(0)
        return "%02d:%02d:%02d,%03d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
    }

    private fun srt(i: Int, s: Double, e: Double, text: String) =
        "$i\n${ts(s)} --> ${ts(if (e <= s) s + 1.5 else e)}\n${text.trim()}\n\n"

    // ---------- Playlist + Audio ----------
    private suspend fun loadSegments(url: String, headers: Map<String, String>, depth: Int = 0): List<Seg> {
        val text = app.get(url, headers = headers, timeout = 60).text
        val lines = text.lines()
        if (text.contains("#EXT-X-STREAM-INF") && depth < 2) {
            var best: String? = null
            var bw = Long.MAX_VALUE
            for ((i, l) in lines.withIndex()) {
                if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val b = Regex("""BANDWIDTH=(\d+)""").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE
                    val u = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    if (u != null && b <= bw) { bw = b; best = u.trim() }
                }
            }
            if (best != null) return loadSegments(java.net.URI(url).resolve(best).toString(), headers, depth + 1)
        }
        val out = ArrayList<Seg>()
        var dur = 4.0
        for (l in lines) {
            val t = l.trim()
            if (t.startsWith("#EXTINF:")) dur = t.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 4.0
            else if (t.isNotEmpty() && !t.startsWith("#")) {
                out.add(Seg(java.net.URI(url).resolve(t).toString(), dur))
            }
        }
        return out
    }

    /** Tải segment theo lô, chỉ giữ phần audio. Trả về (bytes ADTS/MP3, đuôi file). */
    private suspend fun downloadAudio(chunk: List<Seg>, headers: Map<String, String>): Pair<ByteArray, String>? {
        val all = ByteArrayOutputStream()
        var ext = "aac"
        for (batch in chunk.chunked(4)) {
            val res = coroutineScope {
                batch.map { s -> async { fetchAudio(s.url, headers) } }.awaitAll()
            }
            for (r in res) { if (r != null) { all.write(r.first); ext = r.second } }
        }
        return if (all.size() > 1000) all.toByteArray() to ext else null
    }

    private suspend fun fetchAudio(url: String, headers: Map<String, String>): Pair<ByteArray, String>? {
        repeat(4) {
            try {
                val b = app.get(url, headers = headers, timeout = 90).body.bytes()
                val r = demuxAudio(b)
                if (r != null) return r
                return null
            } catch (_: Throwable) { delay(1500) }
        }
        return null
    }

    /** Tách audio PES của một segment MPEG-TS. */
    private fun demuxAudio(ts: ByteArray): Pair<ByteArray, String>? {
        var o = -1
        var i = 0
        while (i + 376 < ts.size) {
            if (ts[i] == 0x47.toByte() && ts[i + 188] == 0x47.toByte() && ts[i + 376] == 0x47.toByte()) {
                o = i
                break
            }
            i++
        }
        if (o < 0) return null
        var pmtPid = -1
        var audioPid = -1
        var ext = "aac"
        val out = ByteArrayOutputStream()
        var p = o
        while (p + 188 <= ts.size) {
            if (ts[p] != 0x47.toByte()) { p += 188; continue }
            val b1 = ts[p + 1].toInt() and 0xFF
            val pid = ((b1 and 0x1F) shl 8) or (ts[p + 2].toInt() and 0xFF)
            val pusi = (b1 and 0x40) != 0
            val afc = (ts[p + 3].toInt() shr 4) and 3
            var off = p + 4
            if (afc >= 2) off += 1 + (ts[off].toInt() and 0xFF)
            if (afc and 1 == 0 || off >= p + 188) { p += 188; continue }
            val end = p + 188
            if (pid == 0 && pusi && pmtPid < 0) {
                val t = off + 1 + (ts[off].toInt() and 0xFF)
                val secLen = ((ts[t + 1].toInt() and 0x0F) shl 8) or (ts[t + 2].toInt() and 0xFF)
                var q = t + 8
                while (q + 4 <= t + 3 + secLen - 4 && q + 4 <= end) {
                    val prog = ((ts[q].toInt() and 0xFF) shl 8) or (ts[q + 1].toInt() and 0xFF)
                    if (prog != 0) {
                        pmtPid = ((ts[q + 2].toInt() and 0x1F) shl 8) or (ts[q + 3].toInt() and 0xFF)
                        break
                    }
                    q += 4
                }
            } else if (pid == pmtPid && pusi && audioPid < 0) {
                val t = off + 1 + (ts[off].toInt() and 0xFF)
                val secLen = ((ts[t + 1].toInt() and 0x0F) shl 8) or (ts[t + 2].toInt() and 0xFF)
                val pil = ((ts[t + 10].toInt() and 0x0F) shl 8) or (ts[t + 11].toInt() and 0xFF)
                var q = t + 12 + pil
                val lim = minOf(t + 3 + secLen - 4, end)
                while (q + 5 <= lim) {
                    val st = ts[q].toInt() and 0xFF
                    val ep = ((ts[q + 1].toInt() and 0x1F) shl 8) or (ts[q + 2].toInt() and 0xFF)
                    val il = ((ts[q + 3].toInt() and 0x0F) shl 8) or (ts[q + 4].toInt() and 0xFF)
                    if (st == 0x0F || st == 0x03 || st == 0x04) {
                        audioPid = ep
                        ext = if (st == 0x0F) "aac" else "mp3"
                        break
                    }
                    q += 5 + il
                }
            } else if (pid == audioPid && audioPid >= 0) {
                var s = off
                if (pusi && s + 9 <= end && ts[s].toInt() == 0 && ts[s + 1].toInt() == 0 && ts[s + 2].toInt() == 1) {
                    s += 9 + (ts[s + 8].toInt() and 0xFF)
                }
                if (s < end) out.write(ts, s, end - s)
            }
            p += 188
        }
        return if (out.size() > 0) out.toByteArray() to ext else null
    }

    /** Giải mã AAC/MP3 -> WAV 16kHz mono 16bit bằng MediaCodec. */
    private fun decodeToWav16k(audio: ByteArray, ext: String, tmp: File): ByteArray? {
        val f = File(tmp, "chunk.$ext")
        f.writeBytes(audio)
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(f.absolutePath)
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                if (tf.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    ex.selectTrack(i)
                    fmt = tf
                    break
                }
            }
            if (fmt == null) return null
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0)
            c.start()
            val info = MediaCodec.BufferInfo()
            val pcm = ByteArrayOutputStream()
            var ratio = sr / 16000.0
            var nextOut = ratio
            var n = 0L
            var sum = 0L
            var cnt = 0
            var inDone = false
            var outDone = false
            var idle = 0
            while (!outDone && idle < 2000) {
                if (!inDone) {
                    val ii = c.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val ib = c.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) {
                            c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            c.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 10000)
                if (oi >= 0) {
                    idle = 0
                    val ob = c.getOutputBuffer(oi)!!
                    ob.position(info.offset)
                    ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    while (sb.remaining() >= ch) {
                        var s = 0
                        for (k in 0 until ch) s += sb.get()
                        sum += s / ch
                        cnt++
                        n++
                        if (n >= nextOut) {
                            val v = (sum / cnt).toInt()
                            pcm.write(v and 0xFF)
                            pcm.write((v shr 8) and 0xFF)
                            sum = 0
                            cnt = 0
                            nextOut += ratio
                        }
                    }
                    c.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = c.outputFormat
                    sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    ratio = sr / 16000.0
                    nextOut = n + ratio
                } else idle++
            }
            val data = pcm.toByteArray()
            if (data.size < 32000) return null
            return wavHeader(data.size) + data
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "decode loi: $t")
            return null
        } finally {
            try { codec?.stop(); codec?.release() } catch (_: Throwable) {}
            try { ex.release() } catch (_: Throwable) {}
            f.delete()
        }
    }

    private fun wavHeader(len: Int): ByteArray {
        val h = ByteArray(44)
        fun w32(o: Int, v: Int) { for (i in 0..3) h[o + i] = ((v shr (8 * i)) and 0xFF).toByte() }
        fun w16(o: Int, v: Int) { h[o] = (v and 0xFF).toByte(); h[o + 1] = ((v shr 8) and 0xFF).toByte() }
        "RIFF".toByteArray().copyInto(h, 0); w32(4, 36 + len)
        "WAVEfmt ".toByteArray().copyInto(h, 8); w32(16, 16); w16(20, 1); w16(22, 1)
        w32(24, 16000); w32(28, 32000); w16(32, 2); w16(34, 16)
        "data".toByteArray().copyInto(h, 36); w32(40, len)
        return h
    }

    // ---------- Groq ----------
    private val groqMapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private data class WSeg(
        @JsonProperty("start") val start: Double? = null,
        @JsonProperty("end") val end: Double? = null,
        @JsonProperty("text") val text: String? = null,
        @JsonProperty("no_speech_prob") val noSpeech: Double? = null
    )

    private data class WResp(
        @JsonProperty("language") val language: String? = null,
        @JsonProperty("segments") val segments: List<WSeg>? = null
    )

    private data class Msg(@JsonProperty("content") val content: String? = null)
    private data class Choice(@JsonProperty("message") val message: Msg? = null)
    private data class ChatResp(@JsonProperty("choices") val choices: List<Choice>? = null)

    private suspend fun groqPost(url: String, body: RequestBody): String? {
        if (groqKeyInvalid) return null
        repeat(6) { attempt ->
            try {
                val r = app.post(
                    url,
                    headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"),
                    requestBody = body,
                    timeout = 180
                )
                when {
                    r.code in 200..299 -> return r.text
                    r.code == 401 || r.code == 403 -> {
                        groqKeyInvalid = true
                        ClipboardLogger.log("AutoSub", "Groq ${r.code}: key sai/bi thu hoi -> dung goi Groq (${r.text.take(160)})")
                        return null
                    }
                    r.code == 429 -> {
                        val wait = r.headers["retry-after"]?.toDoubleOrNull() ?: 20.0
                        ClipboardLogger.log("AutoSub", "Groq 429, cho ${wait}s")
                        delay((wait * 1000).toLong().coerceIn(2000, 120000))
                    }
                    r.code >= 500 -> delay(5000)
                    else -> {
                        ClipboardLogger.log("AutoSub", "Groq ${r.code}: ${r.text.take(200)}")
                        return null
                    }
                }
            } catch (t: Throwable) {
                ClipboardLogger.log("AutoSub", "Groq loi ($attempt): $t")
                delay(4000)
            }
        }
        return null
    }

    private suspend fun transcribe(wav: ByteArray): Pair<String, List<Line>>? {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            .addFormDataPart("model", STT_MODEL)
            .addFormDataPart("response_format", "verbose_json")
            .addFormDataPart("temperature", "0")
            .build()
        val txt = groqPost("https://api.groq.com/openai/v1/audio/transcriptions", body) ?: return null
        val r = groqMapper.readValue(txt, WResp::class.java)
        val out = ArrayList<Line>()
        var lastText = ""
        var rep = 0
        for (s in r.segments.orEmpty()) {
            val t = s.text?.trim().orEmpty()
            if (t.isEmpty() || (s.noSpeech ?: 0.0) > 0.8) continue
            if (t == lastText) { rep++; if (rep >= 2) continue } else { rep = 0; lastText = t }
            out.add(Line(s.start ?: 0.0, s.end ?: 0.0, t))
        }
        return (r.language ?: "unknown").lowercase() to out
    }

    private fun toIsoLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s.startsWith("viet") -> "vi"
            s == "en" || s.startsWith("eng") -> "en"
            s == "ko" || s.startsWith("kor") -> "ko"
            s == "ja" || s.startsWith("jpn") || s.startsWith("jap") -> "ja"
            s == "zh" || s.startsWith("chi") || s.startsWith("zho") -> "zh-CN"
            s == "unknown" || s.isBlank() -> "auto"
            else -> s.take(2)
        }
    }

    private suspend fun translateWithGtx(lines: List<String>, srcIso: String, tgtIso: String): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val cleaned = lines.map { it.replace(Regex("""\s+"""), " ").trim() }
        val payload = cleaned.joinToString("\n")
        return try {
            val form = "q=" + java.net.URLEncoder.encode(payload, "UTF-8")
            val r = app.post(
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$srcIso&tl=$tgtIso&dt=t",
                headers = mapOf(
                    "User-Agent" to "Mozilla/5.0",
                    "Content-Type" to "application/x-www-form-urlencoded; charset=UTF-8"
                ),
                requestBody = form.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()),
                timeout = 25
            )
            if (r.code !in 200..299) return null
            val root = org.json.JSONArray(r.text)
            val segs = root.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                sb.append(segs.optJSONArray(i)?.optString(0).orEmpty())
            }
            val split = sb.toString().split('\n').map { it.trim() }
            if (split.size == cleaned.size) {
                split.mapIndexed { idx, s -> s.ifBlank { cleaned[idx] } }
            } else {
                null
            }
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "GTX loi: ${t.message}")
            null
        }
    }

    private suspend fun translateWithMyMemory(text: String, srcIso: String, tgtIso: String): String? {
        val clean = text.trim()
        if (clean.isBlank()) return ""
        val sl = if (srcIso == "auto") "en" else srcIso
        return try {
            val url = "https://api.mymemory.translated.net/get?q=" +
                java.net.URLEncoder.encode(clean, "UTF-8") +
                "&langpair=" + java.net.URLEncoder.encode("$sl|$tgtIso", "UTF-8")
            val r = app.get(url, headers = mapOf("User-Agent" to "Mozilla/5.0"), timeout = 15)
            if (r.code !in 200..299) return null
            val tr = org.json.JSONObject(r.text)
                .optJSONObject("responseData")
                ?.optString("translatedText")
                .orEmpty()
                .trim()
            if (tr.isNotBlank() && !tr.contains("MYMEMORY WARNING", true)) tr else null
        } catch (_: Throwable) {
            null
        }
    }

   private suspend fun translateFree(lines: List<String>, srcLang: String, target: String): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val srcIso = toIsoLang(srcLang)
        val tgtIso = toIsoLang(target)
        if (srcIso != "auto" && srcIso == tgtIso) return lines

        val out = ArrayList<String>(lines.size)
        for (batch in lines.chunked(25)) {
            val gtxBatch = translateWithGtx(batch, srcIso, tgtIso)
            if (gtxBatch != null) {
                out.addAll(gtxBatch)
                delay(250)
                continue
            }
            for (line in batch) {
                val single = translateWithGtx(listOf(line), srcIso, tgtIso)?.firstOrNull()
                    ?: translateWithMyMemory(line, srcIso, tgtIso)
                    ?: line
                out.add(single)
                delay(120)
            }
        }
        return out
    }

    private suspend fun translate(lines: List<String>, srcLang: String, target: String): List<String>? {
        if (lines.isEmpty()) return emptyList()
        val srcIso = toIsoLang(srcLang)
        val tgtIso = toIsoLang(target)
        if (srcIso != "auto" && srcIso == tgtIso) return lines
        val srcName = when (srcIso) {
            "ko" -> "Korean"
            "ja" -> "Japanese"
            "zh-CN" -> "Chinese"
            "en" -> "English"
            else -> srcLang
        }
        return translateWithGroqLlm(lines, srcName, target) ?: translateFree(lines, srcLang, target)
    }

    /** Dịch nhanh nội dung SRT/VTT ngoại ngữ sang Tiếng Việt (không cần Groq key hay máy tính). */
    suspend fun translateSrtToVi(srtText: String, srcLang: String = "auto"): String {
        val cleaned = srtText.replace("\r\n", "\n").removePrefix("WEBVTT").trim()
        val blocks = cleaned.split(Regex("""\n{2,}"""))
        val indices = ArrayList<Int>()
        val rawTexts = ArrayList<String>()
        val parsed = blocks.map { it.lines().toMutableList() }

        for ((bi, lines) in parsed.withIndex()) {
            val timeIdx = lines.indexOfFirst { it.contains("-->") }
            if (timeIdx == -1 || timeIdx + 1 >= lines.size) continue
            val text = lines.subList(timeIdx + 1, lines.size)
                .joinToString(" ")
                .replace(Regex("""<[^>]+>"""), "")
                .trim()
            if (text.isBlank()) continue
            indices.add(bi)
            rawTexts.add(text)
        }
        if (rawTexts.isEmpty()) return srtText

        val translated = translate(rawTexts, srcLang, "vi") ?: return srtText
        for ((i, bi) in indices.withIndex()) {
            val lines = parsed[bi]
            val timeIdx = lines.indexOfFirst { it.contains("-->") }
            if (timeIdx == -1) continue
            val timeLine = lines[timeIdx].replace(Regex("""(\d{2}:\d{2}:\d{2})\.(\d{3})"""), "$1,$2")
            val kept = ArrayList<String>()
            kept.add((i + 1).toString())
            kept.add(timeLine)
            kept.add(translated.getOrNull(i) ?: rawTexts[i])
            lines.clear()
            lines.addAll(kept)
        }
        return indices.joinToString("\n\n") { bi -> parsed[bi].joinToString("\n") }
    }

    // ---------- Lưu ra Download/18ko ----------
    private fun export(ctx: Context, name: String, bytes: ByteArray) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val r = ctx.contentResolver
                try {
                    r.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                        arrayOf(name, "Download/18ko%")
                    )
                } catch (_: Throwable) {}
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/18ko")
                }
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) r.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "18ko")
                d.mkdirs()
                File(d, name).writeBytes(bytes)
            }
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "export loi: $t")
        }
    }
}
