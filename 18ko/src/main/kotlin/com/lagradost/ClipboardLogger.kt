package com.lagradost

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity

/** Gom log vào bộ nhớ, copy vào clipboard bằng copy(). */
object ClipboardLogger {
    const val DEBUG = true
    private val buf = StringBuilder()
    private val main = Handler(Looper.getMainLooper())

    @Synchronized
    fun log(tag: String, msg: String) {
        if (!DEBUG) return
        if (buf.length > 60000) buf.delete(0, 20000)
        buf.append('[').append(tag).append("] ").append(msg).append('\n')
    }

    @Synchronized
    fun clear() {
        buf.setLength(0)
    }

    fun copy(toast: Boolean = true) {
        if (!DEBUG) return
        try {
            val text = synchronized(this) { buf.toString() }
            val act = CommonActivity.activity ?: return
            main.post {
                try {
                    val cm = act.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("18ko log", text))
                    if (toast) Toast.makeText(act, "18ko: đã copy log", Toast.LENGTH_SHORT).show()
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }
}
