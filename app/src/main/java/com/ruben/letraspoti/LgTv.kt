package com.ruben.letraspoti

import android.content.Context
import android.net.wifi.WifiManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

// Abre una URL en el navegador de una tele LG (webOS) por la red local.
object LgTv {
    private const val ST = "urn:lge-com:service:webos-second-screen:1"

    fun discover(context: Context): String? = ssdp(context) ?: scan()

    // Plan B: buscar en la red quién tiene abierto el puerto de webOS.
    private fun scan(): String? {
        val base = TvServer.address()?.removePrefix("http://")?.substringBefore(":")?.substringBeforeLast(".") ?: return null
        val found = java.util.concurrent.atomic.AtomicReference<String?>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        for (i in 1..254) pool.execute {
            runCatching {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress("$base.$i", 3001), 400) }
                found.compareAndSet(null, "$base.$i")
            }
        }
        pool.shutdown()
        pool.awaitTermination(6, TimeUnit.SECONDS)
        return found.get()
    }

    private fun ssdp(context: Context): String? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = wifi.createMulticastLock("letraspoti").apply { acquire() }
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 3000
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $ST\r\n\r\n".toByteArray()
                val group = InetAddress.getByName("239.255.255.250")
                repeat(2) { s.send(DatagramPacket(msg, msg.size, group, 1900)) }
                val buf = ByteArray(2048)
                while (true) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { return null }
                    val text = String(p.data, 0, p.length)
                    if (text.contains("webos", true) || text.contains("LG", false)) return p.address.hostAddress
                }
            }
        } finally {
            lock.release()
        }
    }

    // Devuelve null si fue bien o un mensaje de error.
    fun open(context: Context, ip: String, url: String): String? {
        val prefs = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val trust = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers() = arrayOf<X509Certificate>()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        val client = OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        var error: String? = null
        for (endpoint in listOf("wss://$ip:3001", "ws://$ip:3000")) {
            error = attempt(client, endpoint, url, prefs.getString("tvkey_$ip", null)) { prefs.edit().putString("tvkey_$ip", it).apply() }
            if (error == null) break
        }
        client.dispatcher.executorService.shutdown()
        return error
    }

    private fun attempt(client: OkHttpClient, endpoint: String, url: String, key: String?, saveKey: (String) -> Unit): String? {
        val done = CountDownLatch(1)
        var error: String? = "La tele no respondió"
        val register = JSONObject().put("type", "register").put("id", "reg0").put("payload", JSONObject().apply {
            put("pairingType", "PROMPT")
            put("forcePairing", false)
            if (key != null) put("client-key", key)
            put("manifest", JSONObject()
                .put("manifestVersion", 1)
                .put("permissions", JSONArray(listOf("LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CONTROL_AUDIO"))))
        })
        val ws = client.newWebSocket(Request.Builder().url(endpoint).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(register.toString()) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = JSONObject(text)
                when {
                    m.optString("type") == "registered" -> {
                        m.optJSONObject("payload")?.optString("client-key")?.takeIf { it.isNotBlank() }?.let(saveKey)
                        webSocket.send(JSONObject().put("type", "request").put("id", "open0")
                            .put("uri", "ssap://system.launcher/open")
                            .put("payload", JSONObject().put("target", url)).toString())
                    }
                    m.optString("id") == "open0" -> {
                        error = if (m.optString("type") == "response") null else "La tele rechazó abrir la página"
                        webSocket.close(1000, null); done.countDown()
                    }
                    m.optString("type") == "error" -> {
                        error = "La tele no aceptó la conexión"
                        webSocket.close(1000, null); done.countDown()
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { done.countDown() }
        })
        // Hay tiempo para que aceptes el aviso en la tele la primera vez.
        done.await(40, TimeUnit.SECONDS)
        ws.cancel()
        return error
    }
}
