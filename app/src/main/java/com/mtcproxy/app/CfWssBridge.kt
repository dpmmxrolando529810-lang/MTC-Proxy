package com.mtcproxy.app

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local SOCKS5 -> Cloudflare Workers TLS 1.3 Port 443 Relay Bridge.
 * Zero VLESS framing overhead; passes target via HTTPS Upgrade headers and streams raw bytes.
 */
object CfWssBridge {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    fun start(workerHost: String, workerPort: Int, token: String): Int {
        stop()
        val ss = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        running.set(true)
        val localPort = ss.localPort
        val wsUrl = if (workerPort == 443) "wss://$workerHost/" else "wss://$workerHost:$workerPort/"

        pool.execute {
            while (running.get()) {
                val client = try {
                    ss.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { handleSocksClient(client, wsUrl, token) }
            }
        }
        return localPort
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleSocksClient(sock: Socket, wsUrl: String, token: String) {
        var ws: WebSocket? = null
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 30000
            val input = DataInputStream(sock.getInputStream())
            val output = sock.getOutputStream()

            // 1. SOCKS5 Greeting
            if (input.readUnsignedByte() != 5) return
            val nMethods = input.readUnsignedByte()
            val methods = ByteArray(nMethods)
            input.readFully(methods)
            output.write(byteArrayOf(0x05, 0x00))
            output.flush()

            // 2. SOCKS5 Request (TCP CONNECT only; reject UDP immediately for instant QUIC fallback)
            val reqHdr = ByteArray(4)
            input.readFully(reqHdr)
            if (reqHdr[0].toInt() != 5 || reqHdr[1].toInt() != 1) {
                output.write(byteArrayOf(0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }

            val atyp = reqHdr[3].toInt() and 0xFF
            val targetHost = when (atyp) {
                1 -> {
                    val ip4 = ByteArray(4)
                    input.readFully(ip4)
                    "${ip4[0].toInt() and 0xFF}.${ip4[1].toInt() and 0xFF}.${ip4[2].toInt() and 0xFF}.${ip4[3].toInt() and 0xFF}"
                }
                3 -> {
                    val dLen = input.readUnsignedByte()
                    val domain = ByteArray(dLen)
                    input.readFully(domain)
                    String(domain, Charsets.UTF_8)
                }
                4 -> {
                    val ip6 = ByteArray(16)
                    input.readFully(ip6)
                    InetAddress.getByAddress(ip6).hostAddress ?: return
                }
                else -> return
            }
            val targetPort = input.readUnsignedShort()

            // 3. Open WSS TLS 1.3 connection to Cloudflare Worker with target headers
            val openLatch = CountDownLatch(1)
            val wsAlive = AtomicBoolean(false)

            val request = Request.Builder()
                .url(wsUrl)
                .header("X-Mtc-Token", token)
                .header("X-Target-Host", targetHost)
                .header("X-Target-Port", targetPort.toString())
                .build()

            ws = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    wsAlive.set(true)
                    openLatch.countDown()
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    try {
                        val arr = bytes.toByteArray()
                        if (arr.isNotEmpty()) {
                            output.write(arr)
                            output.flush()
                        }
                    } catch (_: Exception) {
                        wsAlive.set(false)
                        runCatching { sock.close() }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    wsAlive.set(false)
                    runCatching { sock.close() }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    wsAlive.set(false)
                    openLatch.countDown()
                    runCatching { sock.close() }
                }
            })

            if (!openLatch.await(10, TimeUnit.SECONDS) || !wsAlive.get()) {
                output.write(byteArrayOf(0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                output.flush()
                return
            }

            // Reply SOCKS5 OK and stream raw bytes directly
            output.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
            output.flush()

            sock.soTimeout = 0
            val buf = ByteArray(32768)
            while (running.get() && wsAlive.get()) {
                val n = sock.getInputStream().read(buf)
                if (n <= 0) break
                ws.send(buf.toByteString(0, n))
            }
        } catch (_: Exception) {
        } finally {
            runCatching { ws?.close(1000, "done") }
            runCatching { sock.close() }
        }
    }
}
