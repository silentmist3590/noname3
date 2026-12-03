package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity

/**
 * ClipboardLogger tối ưu cho TV Android 7 (API 24) RAM 1GB:
 * - Giữ nguyên API init/logAndCopy/reset cho VidNestPlugin & VidNestProvider.
 * - Đồng bộ ArrayDeque<String> với khóa lock, debounce 600ms qua Handler(Looper.getMainLooper()).
 * - Giới hạn 14.000 ký tự (Binder-safe, tránh TransactionTooLargeException & giật UI).
 */
object ClipboardLogger {
    private const val TAG = "VidNest-Log"
    private const val MAX_LINES = 150
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    @Volatile
    private var appContext: Context? = null
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>(MAX_LINES + 8)
    @Volatile
    private var flushScheduled = false

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun appContext(): Context? {
        appContext?.let { return it }
        val act = runCatching { CommonActivity.activity }.getOrNull()
        if (act != null) {
            appContext = act.applicationContext ?: act
            return appContext
        }
        return try {
            val at = Class.forName("android.app.ActivityThread")
            val method = at.getMethod("currentApplication")
            val app = method.invoke(null) as? Context
            if (app != null) appContext = app
            app
        } catch (_: Throwable) {
            null
        }
    }

    private fun trimBuffer() {
        while (lines.size > MAX_LINES) {
            lines.removeFirst()
        }
    }

    private fun trimClipText(raw: String): String {
        if (raw.length <= MAX_CLIP_CHARS) return raw
        val head = raw.take(400)
        val tail = raw.takeLast(MAX_CLIP_CHARS - head.length - 32)
        return "$head\n... [truncated] ...\n$tail"
    }

    fun logAndCopy(tag: String, message: String) {
        val entry = "[$tag] $message"
        Log.d(TAG, entry)
        synchronized(lock) {
            lines.addLast(entry)
            trimBuffer()
            if (!flushScheduled) {
                flushScheduled = true
                mainHandler.postDelayed({ flushNow() }, DEBOUNCE_MS)
            }
        }
    }

    fun stage(title: String, message: String) = logAndCopy(title, message)

    fun error(title: String, message: String, err: Throwable? = null) {
        val detail = if (err != null) "$message | ${err.javaClass.simpleName}: ${err.message}" else message
        logAndCopy("ERR/$title", detail)
    }

    fun flushNow() {
        val payload = synchronized(lock) {
            flushScheduled = false
            if (lines.isEmpty()) return
            trimClipText(lines.joinToString("\n"))
        }
        val push = Runnable {
            try {
                val ctx = appContext() ?: return@Runnable
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return@Runnable
                cm.setPrimaryClip(ClipData.newPlainText("vidnest_logs", payload))
            } catch (e: Throwable) {
                Log.w(TAG, "Clipboard flush skipped: ${e.message}")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            push.run()
        } else {
            mainHandler.post(push)
        }
    }

    fun reset(header: String = "") {
        synchronized(lock) {
            lines.clear()
            if (header.isNotBlank()) lines.addLast("=== $header ===")
            flushScheduled = false
        }
        mainHandler.removeCallbacksAndMessages(null)
    }
}
