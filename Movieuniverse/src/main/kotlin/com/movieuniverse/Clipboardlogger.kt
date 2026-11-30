package com.movieuniverse

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity

/**
 * ClipboardLogger tối ưu cho CloudStream 4.5.2 trên Android TV 7 (API 24) RAM 1GB:
 * - An toàn đa luồng (ArrayDeque được đồng bộ hóa).
 * - Tự động đẩy việc ghi Clipboard về Main Looper (tránh lỗi Can't create handler inside thread).
 * - Debounce (600ms) + giới hạn 14KB để tránh OOM / TransactionTooLargeException trên TV Box 1GB RAM.
 */
object ClipboardLogger {
    private const val TAG = "PluginLogger"
    private const val CLIP_LABEL = "PluginLogger Log"
    private const val MAX_LINES = 150
    private const val MAX_LINE_LENGTH = 240
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    @Volatile
    var autoCopyEnabled: Boolean = true

    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_LINES + 4)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var flushScheduled = false

    private val flushRunnable = Runnable {
        val snapshot: String
        synchronized(lock) {
            flushScheduled = false
            if (!autoCopyEnabled || buffer.isEmpty()) return@Runnable
            snapshot = buildBoundedTextLocked()
        }
        writeClipboardOnMain(snapshot)
    }

    fun logAndCopy(tag: String, message: String) {
        val safeMsg = if (message.length > MAX_LINE_LENGTH) {
            message.take(MAX_LINE_LENGTH) + "…"
        } else {
            message
        }
        val line = "[$tag] $safeMsg"
        Log.d(TAG, line)

        if (!autoCopyEnabled) return

        synchronized(lock) {
            if (buffer.size >= MAX_LINES) {
                buffer.removeAt(0)
            }
            buffer.addLast(line)
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed(flushRunnable, DEBOUNCE_MS)
            }
        }
    }

    fun flushNow() {
        val snapshot: String
        synchronized(lock) {
            mainHandler.removeCallbacks(flushRunnable)
            flushScheduled = false
            if (!autoCopyEnabled || buffer.isEmpty()) return
            snapshot = buildBoundedTextLocked()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            writeClipboardOnMain(snapshot)
        } else {
            mainHandler.post { writeClipboardOnMain(snapshot) }
        }
    }

    fun reset() {
        synchronized(lock) {
            mainHandler.removeCallbacks(flushRunnable)
            flushScheduled = false
            buffer.clear()
        }
        if (autoCopyEnabled) {
            mainHandler.post { writeClipboardOnMain("") }
        }
    }

    private fun buildBoundedTextLocked(): String {
        val sb = StringBuilder(4096)
        // Giữ các dòng log mới nhất trong giới hạn 14KB Binder-safe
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
        for (i in startIdx until lines.size) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(lines[i])
        }
        return sb.toString()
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
