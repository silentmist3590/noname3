package com.lagradost

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** Server 127.0.0.1 nho de phuc vu phu de da giai nen (SubDL tra ve zip). */
object LocalSubServer {
    private val files = ConcurrentHashMap<String, ByteArray>()
    @Volatile private var server: ServerSocket? = null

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
                } catch (_: Throwable) { }
            }
        }.apply { isDaemon = true }.start()
        return s
    }

    private fun handle(c: Socket) {
        try {
            c.soTimeout = 15000
            val line = c.getInputStream().bufferedReader().readLine() ?: return
            val path = line.split(" ").getOrNull(1)?.substringBefore("?")?.trim('/') ?: ""
            val data = files[path]
            val out = c.getOutputStream()
            if (data == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } else {
                val ct = if (path.endsWith(".vtt")) "text/vtt" else "application/x-subrip"
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: $ct; charset=utf-8\r\n" +
                    "Content-Length: ${data.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
                out.write(data)
            }
            out.flush()
        } catch (_: Throwable) {
        } finally { try { c.close() } catch (_: Throwable) {} }
    }

    fun publish(name: String, bytes: ByteArray): String {
        val s = ensure()
        files[name] = bytes
        return "http://127.0.0.1:${s.localPort}/$name"
    }
}
