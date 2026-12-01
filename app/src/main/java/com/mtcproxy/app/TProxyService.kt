package com.mtcproxy.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 100% Native Max-Speed VPN Service (single-process for instant zero-desync Connect/Disconnect).
 *  - Direct Pure C JNI (hev-socks5-tunnel, MTU 8500, Zero-GC) for SOCKS5
 *  - Smart Protocol Probe: verifies SOCKS5 + UDP ASSOCIATE vs HTTP CONNECT
 *  - Prevents IPv6/DNS leaks on Wi-Fi by capturing ::/0 into TUN
 *  - CF / Railway / Back4App TLS 443 WebSocket Relay for Mobile Data DPI Bypass
 */
class TProxyService : VpnService() {

    private external fun TProxyStartService(configPath: String, fd: Int): Boolean
    private external fun TProxyStopService(): Boolean
    private external fun TProxyIsRunning(): Boolean
    private external fun TProxyGetStats(): LongArray

    private var tunFd: ParcelFileDescriptor? = null
    private var usingHttpBridge = false
    private var usingCfWssBridge = false
    private var wifiLock: WifiManager.WifiLock? = null
    private val vpnExecutor = Executors.newSingleThreadExecutor()
    private val statsScheduler = Executors.newSingleThreadScheduledExecutor()
    private var statsTask: ScheduledFuture<*>? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                vpnExecutor.execute {
                    stopVpnTunnelInternal(stopServiceAfter = true)
                }
                return START_NOT_STICKY
            }
            else -> {
                val host = intent?.getStringExtra(EXTRA_HOST)
                val port = intent?.getIntExtra(EXTRA_PORT, 0) ?: 0
                val user = intent?.getStringExtra(EXTRA_USER) ?: ""
                val pass = intent?.getStringExtra(EXTRA_PASS) ?: ""
                val protoName = intent?.getStringExtra(EXTRA_PROTOCOL) ?: ProxyProtocol.AUTO.name
                val protocol = runCatching { ProxyProtocol.valueOf(protoName) }
                    .getOrDefault(ProxyProtocol.AUTO)

                val targetHost: String
                val targetPort: Int
                val targetUser: String
                val targetPass: String
                val targetProto: ProxyProtocol

                if (!host.isNullOrBlank() && port in 1..65535) {
                    targetHost = host
                    targetPort = port
                    targetUser = user
                    targetPass = pass
                    targetProto = protocol
                } else {
                    val saved = ProxyPrefs(this).getSelectedServer()
                    if (saved == null) {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    targetHost = saved.host
                    targetPort = saved.port
                    targetUser = saved.username
                    targetPass = saved.password
                    targetProto = saved.protocol
                }

                startForegroundNotification(targetHost, "Connecting...")

                vpnExecutor.execute {
                    if (tunFd != null || isRunning) {
                        stopVpnTunnelInternal(stopServiceAfter = false)
                    }
                    startVpnTunnelInternal(targetHost, targetPort, targetUser, targetPass, targetProto)
                }
                return START_STICKY
            }
        }
    }

    override fun onRevoke() {
        vpnExecutor.execute {
            stopVpnTunnelInternal(stopServiceAfter = true)
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        statsTask?.cancel(true)
        statsScheduler.shutdownNow()
        vpnExecutor.shutdownNow()
        isRunning = false
        activeMode = ""
        super.onDestroy()
    }

    private data class Socks5Probe(val tcpOk: Boolean, val udpOk: Boolean)

    private fun probeSocks5Support(host: String, port: Int, user: String, pass: String): Socks5Probe {
        return try {
            Socket().use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 1800)
                s.soTimeout = 1800
                val out = s.getOutputStream()
                val inp = s.getInputStream()

                // Greeting: version 5, 2 methods (no-auth 0x00, user/pass 0x02)
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
                out.flush()
                val resp = ByteArray(2)
                if (inp.read(resp) != 2 || resp[0] != 0x05.toByte() || resp[1] == 0xFF.toByte()) {
                    return Socks5Probe(tcpOk = false, udpOk = false)
                }

                // Authenticate if server selected 0x02
                if (resp[1] == 0x02.toByte()) {
                    val uBytes = user.toByteArray(Charsets.UTF_8)
                    val pBytes = pass.toByteArray(Charsets.UTF_8)
                    val authPkt = ByteArray(3 + uBytes.size + pBytes.size)
                    authPkt[0] = 0x01
                    authPkt[1] = uBytes.size.toByte()
                    System.arraycopy(uBytes, 0, authPkt, 2, uBytes.size)
                    authPkt[2 + uBytes.size] = pBytes.size.toByte()
                    System.arraycopy(pBytes, 0, authPkt, 3 + uBytes.size, pBytes.size)
                    out.write(authPkt)
                    out.flush()
                    val aResp = ByteArray(2)
                    if (inp.read(aResp) != 2 || aResp[1] != 0x00.toByte()) {
                        return Socks5Probe(tcpOk = false, udpOk = false)
                    }
                }

                // Test UDP ASSOCIATE support (0x03) so QUIC/UDP-443 never blackholes
                out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                val uResp = ByteArray(10)
                val uRead = inp.read(uResp)
                val udpOk = uRead >= 4 && uResp[0] == 0x05.toByte() && uResp[1] == 0x00.toByte()
                Socks5Probe(tcpOk = true, udpOk = udpOk)
            }
        } catch (_: Exception) {
            Socks5Probe(tcpOk = false, udpOk = false)
        }
    }

    private fun startVpnTunnelInternal(
        host: String,
        port: Int,
        user: String,
        pass: String,
        protocol: ProxyProtocol
    ) {
        NativeHttpBridge.raiseFdLimit()

        val targetHost: String
        val targetPort: Int
        val targetUser: String
        val targetPass: String
        val modeLabel: String
        var socks5UdpMode = "udp"

        if (protocol == ProxyProtocol.CF_WSS) {
            val cfPort = CfWssBridge.start(host, port, user)
            if (cfPort <= 0) {
                failAndStop("CF WSS Bridge Failed")
                return
            }
            usingCfWssBridge = true
            usingHttpBridge = false
            targetHost = "127.0.0.1"
            targetPort = cfPort
            targetUser = ""
            targetPass = ""
            modeLabel = "TLS 443 Relay (Mobile DPI Bypass)"
        } else {
            val probe = when (protocol) {
                ProxyProtocol.SOCKS5 -> probeSocks5Support(host, port, user, pass).let {
                    if (it.tcpOk) it else Socks5Probe(tcpOk = true, udpOk = false)
                }
                ProxyProtocol.HTTP -> Socks5Probe(tcpOk = false, udpOk = false)
                else -> probeSocks5Support(host, port, user, pass)
            }

            if (probe.tcpOk) {
                usingHttpBridge = false
                usingCfWssBridge = false
                targetHost = host
                targetPort = port
                targetUser = user
                targetPass = pass
                // Only use UDP ASSOCIATE if server actually supports it; otherwise force instant TCP fallback
                socks5UdpMode = if (probe.udpOk) "udp" else "tcp"
                modeLabel = if (probe.udpOk) "SOCKS5 Direct C (UDP+TCP)" else "SOCKS5 Direct C (TCP Fast)"
            } else {
                val bridgePort = NativeHttpBridge.startBridge(host, port, user, pass)
                if (bridgePort <= 0) {
                    failAndStop("HTTP Bridge Failed")
                    return
                }
                usingHttpBridge = true
                usingCfWssBridge = false
                targetHost = "127.0.0.1"
                targetPort = bridgePort
                targetUser = ""
                targetPass = ""
                modeLabel = "HTTP Direct C (Max Speed)"
            }
        }

        val builder = Builder()
            .setSession("MTC Proxy")
            .setBlocking(false)
            .setMtu(TUN_MTU)
            .addAddress("198.18.0.1", 32)
            .addRoute("0.0.0.0", 0)
            // Capture IPv6 so Wi-Fi IPv6/DNS cannot leak or hang apps outside the proxy tunnel
            .addAddress("fc00::1", 128)
            .addRoute("::", 0)
            .addDnsServer("198.18.0.2")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            builder.setUnderlyingNetworks(null)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                builder.excludeRoute(IpPrefix(InetAddress.getByName("10.0.0.0"), 8))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("172.16.0.0"), 12))
                builder.excludeRoute(IpPrefix(InetAddress.getByName("192.168.0.0"), 16))
            }
        }

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        val pfd = builder.establish()
        if (pfd == null) {
            if (usingHttpBridge) {
                runCatching { NativeHttpBridge.stopBridge() }
                usingHttpBridge = false
            }
            if (usingCfWssBridge) {
                runCatching { CfWssBridge.stop() }
                usingCfWssBridge = false
            }
            failAndStop("VPN Permission Denied")
            return
        }
        tunFd = pfd

        val confFile = File(cacheDir, "mtc_tproxy.conf")
        val conf = buildString {
            appendLine("misc:")
            appendLine("  task-stack-size: 163840")
            appendLine("  tcp-buffer-size: 262144")
            appendLine("  connect-timeout: 5000")
            appendLine("  tcp-read-write-timeout: 60000")
            appendLine("  udp-read-write-timeout: 30000")
            appendLine("  limit-nofile: 65535")
            appendLine("tunnel:")
            appendLine("  mtu: $TUN_MTU")
            appendLine("  icmp: 'reply'")
            appendLine("socks5:")
            appendLine("  port: $targetPort")
            appendLine("  address: '$targetHost'")
            appendLine("  udp: '$socks5UdpMode'")
            if (targetUser.isNotEmpty() && targetPass.isNotEmpty()) {
                appendLine("  username: '${targetUser.replace("'", "''")}'")
                appendLine("  password: '${targetPass.replace("'", "''")}'")
            }
            appendLine("mapdns:")
            appendLine("  address: 198.18.0.2")
            appendLine("  port: 53")
            appendLine("  network: 240.0.0.0")
            appendLine("  netmask: 240.0.0.0")
            appendLine("  cache-size: 10000")
        }

        try {
            FileOutputStream(confFile, false).use { it.write(conf.toByteArray()) }
        } catch (_: Exception) {
            stopVpnTunnelInternal(stopServiceAfter = true)
            return
        }

        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lockMode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(lockMode, "MtcProxy:HighPerfWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }

        TProxyStartService(confFile.absolutePath, pfd.fd)

        isRunning = true
        activeMode = modeLabel
        val prefs = ProxyPrefs(this)
        prefs.setConnected(true)
        prefs.setActiveModeLabel(modeLabel)
        startForegroundNotification(host, modeLabel)
        broadcastState(true, modeLabel)
        MtcQuickTileService.requestUpdate(this)

        statsTask?.cancel(true)
        statsTask = statsScheduler.scheduleAtFixedRate({
            if (!isRunning) return@scheduleAtFixedRate
            runCatching {
                val stats = TProxyGetStats()
                if (stats.size >= 4) {
                    val txBytes = stats[1]
                    val rxBytes = stats[3]
                    prefs.setLastStats(txBytes, rxBytes)
                    val i = Intent(ACTION_STATS_UPDATE).apply {
                        setPackage(packageName)
                        putExtra(EXTRA_TX_BYTES, txBytes)
                        putExtra(EXTRA_RX_BYTES, rxBytes)
                    }
                    sendBroadcast(i)
                }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    private fun failAndStop(reason: String) {
        isRunning = false
        activeMode = ""
        val prefs = ProxyPrefs(this)
        prefs.setConnected(false)
        prefs.setActiveModeLabel("")
        broadcastState(false, reason)
        MtcQuickTileService.requestUpdate(this)
        removeForeground()
        stopSelf()
    }

    private fun stopVpnTunnelInternal(stopServiceAfter: Boolean) {
        statsTask?.cancel(true)
        statsTask = null

        isRunning = false
        activeMode = ""
        val prefs = ProxyPrefs(this)
        prefs.setConnected(false)
        prefs.setActiveModeLabel("")
        prefs.setLastStats(0L, 0L)

        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null

        if (tunFd != null) {
            runCatching { TProxyStopService() }
            if (usingHttpBridge) {
                runCatching { NativeHttpBridge.stopBridge() }
                usingHttpBridge = false
            }
            if (usingCfWssBridge) {
                runCatching { CfWssBridge.stop() }
                usingCfWssBridge = false
            }
            runCatching { tunFd?.close() }
            tunFd = null
        }

        if (stopServiceAfter) {
            removeForeground()
            broadcastState(false, "")
            MtcQuickTileService.requestUpdate(this)
            stopSelf()
        }
    }

    private fun removeForeground() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun broadcastState(connected: Boolean, mode: String) {
        val intent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_CONNECTED, connected)
            putExtra(EXTRA_MODE, mode)
        }
        sendBroadcast(intent)
    }

    private fun startForegroundNotification(host: String, mode: String) {
        val channelId = "mtc_proxy_vpn"
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "MTC Proxy Active Tunnel",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TProxyService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notify: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("MTC Proxy • $host")
            .setContentText(mode)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Disconnect", disconnectIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notify, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notify)
        }
    }

    companion object {
        init {
            System.loadLibrary("hev-socks5-tunnel")
        }

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var activeMode: String = ""

        const val TUN_MTU = 8500
        const val ACTION_CONNECT = "com.mtcproxy.app.CONNECT"
        const val ACTION_DISCONNECT = "com.mtcproxy.app.DISCONNECT"
        const val ACTION_STATE_CHANGED = "com.mtcproxy.app.STATE_CHANGED"
        const val ACTION_STATS_UPDATE = "com.mtcproxy.app.STATS_UPDATE"

        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_USER = "user"
        const val EXTRA_PASS = "pass"
        const val EXTRA_PROTOCOL = "protocol"
        const val EXTRA_CONNECTED = "connected"
        const val EXTRA_MODE = "mode"
        const val EXTRA_TX_BYTES = "tx_bytes"
        const val EXTRA_RX_BYTES = "rx_bytes"
    }
}
