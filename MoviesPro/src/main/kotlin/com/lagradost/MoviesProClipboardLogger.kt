package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity

/**
 * Logger tự động copy Clipboard tối ưu cho MoviesPro trên Android TV 7 (RAM 1GB):
 * - Đồng bộ hóa ArrayDeque với khóa lock.
 * - Debounce 600ms qua duy nhất 1 Handler(Looper.getMainLooper()) & giới hạn 14KB Binder-safe.
 * - Tránh TransactionTooLargeException và giật khung hình trên TV Quad-core 1GB RAM.
 */
object MoviesProClipboardLogger {
    private const val TAG = "MoviesProLogger"
    private const val CLIP_LABEL = "MoviesPro Log"
    private const val MAX_LINES = 150
    private const val MAX_LINE_LEN = 260
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    @Volatile
    var autoCopyEnabled: Boolean = true

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES + 4)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var flushScheduled = false

    private val flushRunnable = Runnable {
        val text: String
        synchronized(lock) {
            flushScheduled = false
            if (!autoCopyEnabled || buffer.isEmpty()) return@Runnable
            text = buildBoundedLocked()
        }
        writeClipboardOnMain(text)
    }

    fun appContext(): Context? {
        CommonActivity.activity?.let { return it.applicationContext }
        try {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            if (app != null) return app
        } catch (_: Throwable) {
        }
        for (cls in listOf("com.lagradost.cloudstream3.CloudStreamApp", "com.lagradost.cloudstream3.AcraApplication")) {
            try {
                val c = Class.forName(cls)
                val comp = c.getField("Companion").get(null)
                val ctx = comp.javaClass.getMethod("getContext").invoke(comp) as? Context
                if (ctx != null) return ctx
            } catch (_: Throwable) {
            }
        }
        return null
    }

    fun reset(title: String = "") {
        synchronized(lock) {
            mainHandler.removeCallbacks(flushRunnable)
            flushScheduled = false
            buffer.clear()
        }
        if (title.isNotBlank()) {
            stage("START", title)
        } else if (autoCopyEnabled) {
            mainHandler.post { writeClipboardOnMain("") }
        }
    }

    fun stage(title: String, message: String) {
        logAndCopy(title, message)
    }

    fun logAndCopy(tag: String, message: String) {
        val cleanMsg = message.replace("\r\n", " | ").replace("\n", " | ").trim()
        val safeMsg = if (cleanMsg.length > MAX_LINE_LEN) cleanMsg.take(MAX_LINE_LEN) + "…" else cleanMsg
        val line = "[$tag] $safeMsg"
        Log.d(TAG, line)
        if (!autoCopyEnabled) return

        synchronized(lock) {
            if (buffer.size >= MAX_LINES) buffer.removeAt(0)
            buffer.addLast(line)
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed(flushRunnable, DEBOUNCE_MS)
            }
        }
    }

    fun error(title: String, message: String, e: Throwable? = null) {
        val detail = if (e != null) "$message | ${e.javaClass.simpleName}: ${e.message}" else message
        stage("ERROR $title", detail)
    }

    fun flushNow() {
        val text: String
        synchronized(lock) {
            mainHandler.removeCallbacks(flushRunnable)
            flushScheduled = false
            if (!autoCopyEnabled || buffer.isEmpty()) return
            text = buildBoundedLocked()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeClipboardOnMain(text)
        } else {
            mainHandler.post { writeClipboardOnMain(text) }
        }
    }

    private fun buildBoundedLocked(): String {
        val lines = buffer.toList()
        var startIdx = 0
        var total = 0
        for (i in lines.indices.reversed()) {
            val len = lines[i].length + 1
            if (total + len > MAX_CLIP_CHARS) {
                startIdx = i + 1
                break
            }
            total += len
        }
        val sb = StringBuilder(total.coerceAtLeast(256))
        for (i in startIdx until lines.size) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(lines[i])
        }
        return sb.toString()
    }

    private fun writeClipboardOnMain(text: String) {
        val ctx = CommonActivity.activity ?: appContext() ?: return
        try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
        } catch (t: Throwable) {
            Log.e(TAG, "Clipboard write error: ${t.message}")
        }
    }
}
