package com.lagradost

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Server HTTP 127.0.0.1 (LRU 32 mục) phục vụ phụ đề đã giải nén (.zip/.gz) và phụ đề AI (.srt/.vtt) cho ExoPlayer.
 */
object LocalSubServer {
    private const val MAX_ITEMS = 32
    private val lock = Any()
    private val files = object : LinkedHashMap<String, ByteArray>(40, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > MAX_ITEMS
    }

    @Volatile
    private var server: ServerSocket? = null

    @Synchronized
    private fun ensure(): ServerSocket {
        server?.let { if (!it.isClosed) return it }
        val s = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        server = s
        Thread {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    Thread { handle(c) }.apply { isDaemon = true }.start()
                } catch (_: Throwable) {}
            }
        }.apply {
            name = "Ko18-LocalSubServer"
            isDaemon = true
        }.start()
        return s
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 15000
            val reader = c.getInputStream().bufferedReader(Charsets.UTF_8)
            val line = reader.readLine() ?: return
            var headers = 0
            while (headers < 32) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                headers++
            }
            val parts = line.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore("?")?.trim('/') ?: ""
            val data = synchronized(lock) { files[path] }
            val out = c.getOutputStream()
            if (data == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            } else {
                val ct = when {
                    path.endsWith(".vtt", true) -> "text/vtt; charset=utf-8"
                    path.endsWith(".ass", true) || path.endsWith(".ssa", true) -> "text/x-ssa; charset=utf-8"
                    else -> "application/x-subrip; charset=utf-8"
                }
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $ct\r\n" +
                    "Content-Length: ${data.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(data)
            }
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { c.close() } catch (_: Throwable) {}
        }
    }

    fun publish(name: String, bytes: ByteArray): String {
        val s = ensure()
        val key = name.trimStart('/')
        synchronized(lock) { files[key] = bytes }
        return "http://127.0.0.1:${s.localPort}/$key"
    }
}
