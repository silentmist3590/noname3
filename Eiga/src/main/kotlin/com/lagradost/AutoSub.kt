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
import android.widget.Toast
import android.provider.MediaStore
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.eiga.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Tu tao phu de: tai audio -> Groq Whisper (nhan dang) -> Groq LLM (dich) -> luu file .srt.
 * File luu o bo nho app (de lan sau dung lai) va trong thu muc Download/Eiga (de ban upload len OpenSubtitles/SubDL).
 */
object AutoSub {
    /**
     * Key lay tu BuildConfig (duoc build.gradle.kts dien vao tu bien moi truong hoac
     * local.properties, KHONG nam trong file .kt nay nua). Neu rong -> coi nhu chua co key.
     */
    val GROQ_API_KEY: String get() = BuildConfig.GROQ_API_KEY
    /** true = luon tao phu de AI, ke ca khi OpenSubtitles/SubDL da co. */
    const val ALWAYS_GENERATE = false

    private const val STT_MODEL = "whisper-large-v3-turbo"
    private val LLM_PREFERRED = listOf(
        "llama-3.3-70b-versatile", "openai/gpt-oss-120b", "openai/gpt-oss-20b", "qwen/qwen3-32b",
        "meta-llama/llama-4-scout-17b-16e-instruct", "llama-3.1-8b-instant"
    )
    private val llmFailed = HashSet<String>()
    @Volatile private var llmModel: String? = null

    /** Hoi Groq xem tai khoan co model chat nao, chon model phu hop nhat. */
    private suspend fun pickModel(): String? {
        llmModel?.let { return it }
        try {
            val r = app.get("https://api.groq.com/openai/v1/models", headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"), timeout = 30)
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
    private const val CHUNK_SECONDS = 480.0
    private val TARGETS = listOf("vi" to "Vietnamese", "en" to "English")

    private val running = ConcurrentHashMap.newKeySet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile var appContext: Context? = null

    fun enabled() = GROQ_API_KEY.isNotBlank() && !GROQ_API_KEY.startsWith("YOUR_")

    private fun dir(ctx: Context, key: String): File {
        val d = File(ctx.filesDir, "eiga_subs/$key").apply { mkdirs() }
        val ver = File(d, "ver")
        if (!ver.exists() || ver.readText() != "2") {
            // ban cu co the chua ban dich hong: giu lai phan nhan dang (c*.tsv), xoa phan con lai
            d.listFiles()?.forEach { f -> if (!f.name.endsWith(".tsv") && f.name != "ver") f.delete() }
            ver.writeText("2")
        }
        return d
    }
    fun isDone(ctx: Context, key: String) = File(dir(ctx, key), "done").exists()
    fun wasStarted(ctx: Context, key: String) = File(dir(ctx, key), "started").exists()

    /** (ten file, nhan, noi dung) cua cac phu de da tao. */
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
        // Tu dong copy log vao clipboard moi 20s trong khi job con chay, de khong
        // phai tu bam copy nhieu lan de xem tien trinh (tai audio / Whisper / dich).
        val ticker = scope.launch {
            while (running.contains(key)) {
                delay(20_000L)
                if (running.contains(key)) ClipboardLogger.copy(toast = false)
            }
        }
        scope.launch {
            try {
                File(dir(ctx, key), "started").writeText("1")
                run(ctx, key, title, playlistUrl, headers)
            } catch (t: Throwable) {
                ClipboardLogger.log("AutoSub", "loi: $t")
            } finally {
                running.remove(key)
                ticker.cancel()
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
        // chia chunk theo thoi luong
        val chunks = ArrayList<MutableList<Seg>>()
        val starts = ArrayList<Double>()
        var cur = ArrayList<Seg>(); var acc = 0.0; var t0 = 0.0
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
                ClipboardLogger.log("AutoSub", "chunk $ci: dang tai audio (${chunk.size} segment)")
                val audio = withTimeoutOrNull(6 * 60_000L) { downloadAudio(chunk, headers) }
                if (audio == null) { ClipboardLogger.log("AutoSub", "chunk $ci: khong tach duoc audio (het thoi gian hoac loi tai)"); ClipboardLogger.copy(false); return }
                ClipboardLogger.log("AutoSub", "chunk $ci: tai audio xong (${audio.first.size} byte), dang giai ma")
                val wav = withTimeoutOrNull(3 * 60_000L) { decodeToWav16k(audio.first, audio.second, d) }
                if (wav == null) { ClipboardLogger.log("AutoSub", "chunk $ci: giai ma audio loi/het thoi gian"); ClipboardLogger.copy(false); return }
                ClipboardLogger.log("AutoSub", "chunk $ci: giai ma xong, dang goi Groq Whisper")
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
                if (lang.startsWith(name.lowercase())) { f.writeText(lines.joinToString("\n") { it.text }); continue }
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
        // luu ra thu muc Download/Eiga
        val safe = title.replace(Regex("""[\\/:*?"<>|]"""), " ").trim().ifBlank { key }
        var savedCount = 0
        d.listFiles()?.filter { it.name.endsWith(".srt") }?.forEach { f ->
            val code = f.name.removeSuffix(".srt").removePrefix("orig_")
            export(ctx, "$safe [$key] $code.srt", f.readBytes())
            savedCount++
        }
        ClipboardLogger.log("AutoSub", "xong $key, da luu vao Download/Eiga")
        notifyDone(title, savedCount)
    }

    private fun notifyDone(title: String, savedCount: Int) {
        try {
            val act = com.lagradost.cloudstream3.CommonActivity.activity ?: return
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(
                        act,
                        "Eiga: da tao xong phu de cho \"$title\" ($savedCount file, da luu vao Download/Eiga)",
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
        val orig = StringBuilder(); var idx = 1; var lang = "unknown"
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

    // ---------- playlist + audio ----------
    private suspend fun loadSegments(url: String, headers: Map<String, String>, depth: Int = 0): List<Seg> {
        val text = app.get(url, headers = headers, timeout = 60).text
        val lines = text.lines()
        if (text.contains("#EXT-X-STREAM-INF") && depth < 2) {
            var best: String? = null; var bw = Long.MAX_VALUE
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
            else if (t.isNotEmpty() && !t.startsWith("#")) { out.add(Seg(java.net.URI(url).resolve(t).toString(), dur)) }
        }
        return out
    }

    /** Tai segment theo lo, chi giu phan audio. Tra ve (bytes ADTS/MP3, duoi file). */
    private suspend fun downloadAudio(chunk: List<Seg>, headers: Map<String, String>): Pair<ByteArray, String>? {
        val all = ByteArrayOutputStream(); var ext = "aac"
        val batches = chunk.chunked(4)
        for ((bi, batch) in batches.withIndex()) {
            val res = coroutineScope {
                batch.map { s -> async { fetchAudio(s.url, headers) } }.awaitAll()
            }
            for (r in res) { if (r != null) { all.write(r.first); ext = r.second } }
            if (bi % 5 == 0 || bi == batches.lastIndex) {
                ClipboardLogger.log("AutoSub", "  tai audio: batch ${bi + 1}/${batches.size}, da nhan ${all.size()} byte")
            }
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
            } catch (t: Throwable) { delay(1500) }
        }
        return null
    }

    /** Tach audio PES cua mot segment MPEG-TS. */
    private fun demuxAudio(ts: ByteArray): Pair<ByteArray, String>? {
        var o = -1
        var i = 0
        while (i + 376 < ts.size) {
            if (ts[i] == 0x47.toByte() && ts[i + 188] == 0x47.toByte() && ts[i + 376] == 0x47.toByte()) { o = i; break }
            i++
        }
        if (o < 0) return null
        var pmtPid = -1; var audioPid = -1; var ext = "aac"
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
                    if (prog != 0) { pmtPid = ((ts[q + 2].toInt() and 0x1F) shl 8) or (ts[q + 3].toInt() and 0xFF); break }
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
                    if (st == 0x0F || st == 0x03 || st == 0x04) { audioPid = ep; ext = if (st == 0x0F) "aac" else "mp3"; break }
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

    /** Giai ma AAC/MP3 -> WAV 16kHz mono 16bit bang MediaCodec. */
    private fun decodeToWav16k(audio: ByteArray, ext: String, tmp: File): ByteArray? {
        val f = File(tmp, "chunk.$ext"); f.writeBytes(audio)
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(f.absolutePath)
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val tf = ex.getTrackFormat(i)
                if (tf.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { ex.selectTrack(i); fmt = tf; break }
            }
            if (fmt == null) return null
            var sr = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, null, null, 0); c.start()
            val info = MediaCodec.BufferInfo()
            val pcm = ByteArrayOutputStream()
            var ratio = sr / 16000.0
            var nextOut = ratio; var n = 0L; var sum = 0L; var cnt = 0
            var inDone = false; var outDone = false; var idle = 0
            while (!outDone && idle < 2000) {
                if (!inDone) {
                    val ii = c.dequeueInputBuffer(10000)
                    if (ii >= 0) {
                        val ib = c.getInputBuffer(ii)!!
                        val sz = ex.readSampleData(ib, 0)
                        if (sz < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { c.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val oi = c.dequeueOutputBuffer(info, 10000)
                if (oi >= 0) {
                    idle = 0
                    val ob = c.getOutputBuffer(oi)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    while (sb.remaining() >= ch) {
                        var s = 0
                        for (k in 0 until ch) s += sb.get()
                        sum += s / ch; cnt++; n++
                        if (n >= nextOut) {
                            val v = (sum / cnt).toInt()
                            pcm.write(v and 0xFF); pcm.write((v shr 8) and 0xFF)
                            sum = 0; cnt = 0; nextOut += ratio
                        }
                    }
                    c.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = c.outputFormat
                    sr = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    ratio = sr / 16000.0; nextOut = n + ratio
                } else idle++
            }
            val data = pcm.toByteArray()
            if (data.size < 32000) return null
            return wavHeader(data.size) + data
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "decode loi: $t"); return null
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
        repeat(6) { attempt ->
            try {
                val r = app.post(url, headers = mapOf("Authorization" to "Bearer $GROQ_API_KEY"), requestBody = body, timeout = 180)
                when {
                    r.code in 200..299 -> return r.text
                    r.code == 429 -> {
                        val wait = r.headers["retry-after"]?.toDoubleOrNull() ?: 20.0
                        ClipboardLogger.log("AutoSub", "Groq 429, cho ${wait}s")
                        delay((wait * 1000).toLong().coerceIn(2000, 120000))
                    }
                    r.code >= 500 -> delay(5000)
                    else -> { ClipboardLogger.log("AutoSub", "Groq ${r.code}: ${r.text.take(200)}"); return null }
                }
            } catch (t: Throwable) {
                ClipboardLogger.log("AutoSub", "Groq loi ($attempt): $t"); delay(4000)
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
        val r = parseJson<WResp>(txt)
        val out = ArrayList<Line>()
        var lastText = ""; var rep = 0
        for (s in r.segments.orEmpty()) {
            val t = s.text?.trim().orEmpty()
            if (t.isEmpty() || (s.noSpeech ?: 0.0) > 0.8) continue
            if (t == lastText) { rep++; if (rep >= 2) continue } else { rep = 0; lastText = t }
            out.add(Line(s.start ?: 0.0, s.end ?: 0.0, t))
        }
        return (r.language ?: "unknown").lowercase() to out
    }

    // Chap nhan nhieu kieu phan cach ma model hay tra ve: "1|", "1.", "1:", "1-", "1)"
    private val TRANSLATE_LINE_RE = Regex("""^\s*(\d+)\s*[|.:)\-]\s*(.*)$""")

    private suspend fun translate(lines: List<String>, srcLang: String, target: String): List<String>? {
        val out = ArrayList<String>()
        for (batch in lines.chunked(40)) {
            val prompt = "Translate these numbered subtitle lines from $srcLang to $target. " +
                "They are dialogue from a film; translate faithfully and naturally, keep each line short. " +
                "Reply with ONLY the lines in the format N|translation, same numbers, one per line, no commentary.\n\n" +
                batch.mapIndexed { i, s -> "${i + 1}|$s" }.joinToString("\n")

            // Thu toi da 3 model khac nhau (khong chi retry cung 1 model) neu ket qua
            // khong parse duoc, de 1 model tra sai dinh dang khong lam hong ca video.
            var map: Map<Int, String>? = null
            for (attempt in 0 until 3) {
                val model = pickModel()
                if (model == null) {
                    ClipboardLogger.log("AutoSub", "dich: het model kha dung, dung lai batch nay")
                    break
                }
                val json = mapOf(
                    "model" to model, "temperature" to 0.2,
                    "messages" to listOf(mapOf("role" to "user", "content" to prompt))
                ).toJson()
                val resp = groqPost(
                    "https://api.groq.com/openai/v1/chat/completions",
                    json.toRequestBody("application/json".toMediaType())
                )
                if (resp == null) {
                    llmFailed.add(model); llmModel = null
                    continue
                }
                val content = try {
                    parseJson<ChatResp>(resp).choices?.firstOrNull()?.message?.content
                } catch (t: Throwable) {
                    ClipboardLogger.log("AutoSub", "dich: parse JSON loi: $t"); null
                }
                val parsed = HashMap<Int, String>()
                content?.lines()?.forEach { l ->
                    val m = TRANSLATE_LINE_RE.find(l)
                    if (m != null) m.groupValues[1].toIntOrNull()?.let { n -> parsed[n] = m.groupValues[2].trim() }
                }
                if (parsed.size >= (batch.size * 0.5).toInt().coerceAtLeast(1)) {
                    map = parsed
                    break
                }
                ClipboardLogger.log("AutoSub", "dich: model $model tra sai dinh dang (${parsed.size}/${batch.size} dong), thu model khac")
                llmFailed.add(model); llmModel = null
            }
            // Khong parse duoc sau khi thu nhieu model: giu nguyen text goc cho batch nay
            // va DI TIEP, thay vi huy toan bo qua trinh dich cho ca video.
            if (map == null) {
                ClipboardLogger.log("AutoSub", "dich: bo qua batch (giu nguyen ${batch.size} dong goc)")
                out.addAll(batch)
                delay(1000)
                continue
            }
            for ((i, s) in batch.withIndex()) out.add((map[i + 1] ?: s).replace('\n', ' '))
            delay(2500)
        }
        return out
    }

    // ---------- luu ra Download/Eiga ----------
    private fun export(ctx: Context, name: String, bytes: ByteArray) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val r = ctx.contentResolver
                try {
                    r.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                        arrayOf(name, "Download/Eiga%")
                    )
                } catch (_: Throwable) {}
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Eiga")
                }
                val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) r.openOutputStream(uri)?.use { it.write(bytes) }
            } else {
                val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Eiga")
                d.mkdirs(); File(d, name).writeBytes(bytes)
            }
        } catch (t: Throwable) {
            ClipboardLogger.log("AutoSub", "export loi: $t")
        }
    }
}
