package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.lagradost.cloudstream3.CommonActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logger trong bộ nhớ cho EroticMV:
 * Tự động sao chép toàn bộ log mới nhất vào Clipboard Android bằng foreground Activity context
 * (khắc phục lỗi Android 10+ chặn Application context hoặc bị throttle 4s làm mất log).
 */
object EmvLog {
    private const val MAX_LINES = 200

    private val lock = Any()
    private val lines = mutableListOf<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    private fun resolveClipboardContext(): Context? {
        CommonActivity.activity?.let { return it }
        appContext?.let { return it }
        return runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        }.getOrNull()
    }

    fun reset() {
        synchronized(lock) {
            lines.clear()
        }
    }

    fun log(tag: String, msg: String) {
        logAndCopy(tag, msg)
    }

    fun error(tag: String, msg: String, t: Throwable? = null) {
        val trace = t?.let { "\n" + it.stackTraceToString().take(1800) } ?: ""
        logAndCopy(tag, "ERROR: $msg$trace")
    }

    fun logAndCopy(tag: String, msg: String) {
        Log.d("Emv-Log", "[$tag] $msg")
        val snapshot: String
        synchronized(lock) {
            lines.add("${fmt.format(Date())} [$tag] ${msg.take(1500)}")
            while (lines.size > MAX_LINES) lines.removeAt(0)
            snapshot = "=== EroticMV Log ===\n" + lines.joinToString("\n")
        }
        val ctx = resolveClipboardContext() ?: return
        try {
            Handler(Looper.getMainLooper()).post {
                val clipCtx = CommonActivity.activity ?: ctx
                runCatching {
                    val cm = clipCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("emv_logs", snapshot))
                }
            }
        } catch (_: Exception) { }
    }

    fun getSnapshot(): String {
        synchronized(lock) {
            return "=== EroticMV Log ===\n" + lines.joinToString("\n")
        }
    }
}
