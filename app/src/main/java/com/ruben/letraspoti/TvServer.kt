package com.ruben.letraspoti

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.concurrent.thread

// Sirve la página de letra para abrirla desde el navegador de la tele.
class TvServer(context: Context, private val state: () -> String) {
    private val page = context.assets.open("tv.html").readBytes()
    private var socket: ServerSocket? = null

    fun start() {
        if (socket != null) return
        val s = runCatching { ServerSocket(PORT) }.getOrNull() ?: return
        socket = s
        thread(isDaemon = true) {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    c.use {
                        runCatching {
                            val line = c.getInputStream().bufferedReader().readLine().orEmpty()
                            val path = line.split(" ").getOrNull(1).orEmpty()
                            val (type, body) = if (path.startsWith("/state")) {
                                "application/json; charset=utf-8" to state().toByteArray()
                            } else {
                                "text/html; charset=utf-8" to page
                            }
                            val out = c.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(body)
                            out.flush()
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        const val PORT = 8080
        private var shared: TvServer? = null

        // Un solo servidor por proceso, lo arranque el servicio o la pantalla.
        @Synchronized
        fun ensure(context: Context) {
            if (shared == null) shared = TvServer(context.applicationContext) { Player.tvJson() }
            shared?.start()
        }

        @Synchronized
        fun shutdown() {
            shared?.stop()
            shared = null
        }

        fun address(): String? = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
                .map { it.hostAddress }
                .firstOrNull { it!!.startsWith("192.168.") || it.startsWith("10.") || it.startsWith("172.") }
        }.getOrNull()?.let { "http://$it:$PORT" }
    }
}
