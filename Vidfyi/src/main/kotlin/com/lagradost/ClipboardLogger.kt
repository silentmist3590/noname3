package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity

/**
 * ClipboardLogger chuẩn cho VidSrc.fyi (Android 7 TV Box · RAM 1GB):
 * - Giữ nguyên API init/logAndCopy/reset đang dùng trong VidSrcFyiPlugin & VidSrcFyiProvider.
 * - Giới hạn tối đa 150 dòng / 14.000 ký tự để tránh Binder TransactionTooLargeException.
 * - Gom log 600ms (debounce) về Handler(Looper.getMainLooper()) tránh nghẽn Main Thread.
 */
object ClipboardLogger {
    private const val TAG = "VidSrcFyi-Log"
    private const val MAX_LINES = 150
    private const val MAX_CLIP_CHARS = 14_000
    private const val DEBOUNCE_MS = 600L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>(MAX_LINES + 4)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var headerLine: String = "=== VidSrc.fyi ==="

    private val copyRunnable = Runnable { flushInternal() }

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    private fun resolveContext(): Context? {
        appContext?.let { return it }
        CommonActivity.activity?.applicationContext?.let {
            appContext = it
            return it
        }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val app = at.getMethod("currentApplication").invoke(null) as? Context
            app?.also { appContext = it }
        }.getOrNull()
    }

    fun reset(header: String = "=== VidSrc.fyi ===") {
        synchronized(lock) {
            lines.clear()
            headerLine = header
            mainHandler.removeCallbacks(copyRunnable)
            mainHandler.postDelayed(copyRunnable, DEBOUNCE_MS)
        }
    }

    fun logAndCopy(tag: String, message: String) {
        val clean = message.trim()
        Log.d(TAG, "[$tag] $clean")
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeAt(0)
            }
            lines.addLast("[$tag] ${clean.take(400)}")
            mainHandler.removeCallbacks(copyRunnable)
            mainHandler.postDelayed(copyRunnable, DEBOUNCE_MS)
        }
    }

    fun stage(tag: String, message: String) = logAndCopy(tag, message)

    fun appContext(): Context? = resolveContext()

    fun error(tag: String, message: String, err: Throwable? = null) {
        val errMsg = err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: ""
        Log.e(TAG, "[$tag] $message $errMsg", err)
        logAndCopy("ERR/$tag", "$message $errMsg".trim())
    }

    fun flushNow() {
        mainHandler.removeCallbacks(copyRunnable)
        flushInternal()
    }

    private fun flushInternal() {
        val ctx = resolveContext() ?: return
        val snapshot = synchronized(lock) {
            if (lines.isEmpty()) return@synchronized headerLine
            val sb = StringBuilder(headerLine.length + lines.size * 64)
            sb.append(headerLine).append('\n')
            for (line in lines) {
                if (sb.length + line.length + 1 > MAX_CLIP_CHARS) {
                    val remain = MAX_CLIP_CHARS - sb.length - 1
                    if (remain > 20) sb.append(line.take(remain))
                    break
                }
                sb.append(line).append('\n')
            }
            sb.toString()
        }
        mainHandler.post {
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("vidsrc_fyi_logs", snapshot))
            }
        }
    }
}
