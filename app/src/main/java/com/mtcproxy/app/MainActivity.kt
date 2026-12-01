package com.mtcproxy.app

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: ProxyPrefs
    private lateinit var adapter: ServerAdapter

    private lateinit var btnPower: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvActiveServer: TextView
    private lateinit var tvSpeedStats: TextView
    private lateinit var tvVersion: TextView
    private lateinit var btnOneClickCli: Button
    private lateinit var btnAddManual: Button
    private lateinit var btnPingAll: Button
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnBatteryOpt: Button
    private lateinit var rvServers: RecyclerView
    private lateinit var tvEmptyServers: TextView

    private var lastTxBytes = 0L
    private var lastRxBytes = 0L

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startSelectedProxy()
        } else {
            btnPower.isEnabled = true
            toast("VPN permission denied")
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val vpnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                TProxyService.ACTION_STATE_CHANGED -> {
                    val connected = intent.getBooleanExtra(TProxyService.EXTRA_CONNECTED, false)
                    val mode = intent.getStringExtra(TProxyService.EXTRA_MODE) ?: ""
                    btnPower.isEnabled = true
                    if (!connected) {
                        lastTxBytes = 0L
                        lastRxBytes = 0L
                        if (mode.isNotBlank()) {
                            toast(mode)
                        }
                    }
                    updateConnectionUi(connected, mode)
                }
                TProxyService.ACTION_STATS_UPDATE -> {
                    if (!TProxyService.isRunning) return
                    val tx = intent.getLongExtra(TProxyService.EXTRA_TX_BYTES, 0L)
                    val rx = intent.getLongExtra(TProxyService.EXTRA_RX_BYTES, 0L)
                    val txDelta = (tx - lastTxBytes).coerceAtLeast(0L)
                    val rxDelta = (rx - lastRxBytes).coerceAtLeast(0L)
                    lastTxBytes = tx
                    lastRxBytes = rx
                    tvSpeedStats.text = "↓ ${formatSpeed(rxDelta)}  •  ↑ ${formatSpeed(txDelta)}   |   Total: ${formatBytes(rx + tx)}"
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = ProxyPrefs(this)
        bindViews()
        setupRecycler()
        setupListeners()
        refreshServerList()
        updateConnectionUi(TProxyService.isRunning, TProxyService.activeMode)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (BuildConfig.DEVICE_FLAVOR == "tv") {
            btnPower.requestFocus()
        }

        checkForUpdates(silentIfUpToDate = true)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(TProxyService.ACTION_STATE_CHANGED)
            addAction(TProxyService.ACTION_STATS_UPDATE)
        }
        ContextCompat.registerReceiver(this, vpnReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        btnPower.isEnabled = true
        updateConnectionUi(TProxyService.isRunning, TProxyService.activeMode)
    }

    override fun onStop() {
        super.onStop()
        runCatching { unregisterReceiver(vpnReceiver) }
    }

    private fun bindViews() {
        btnPower = findViewById(R.id.btnPower)
        tvStatus = findViewById(R.id.tvStatus)
        tvActiveServer = findViewById(R.id.tvActiveServer)
        tvSpeedStats = findViewById(R.id.tvSpeedStats)
        tvVersion = findViewById(R.id.tvVersion)
        btnOneClickCli = findViewById(R.id.btnOneClickCli)
        btnAddManual = findViewById(R.id.btnAddManual)
        btnPingAll = findViewById(R.id.btnPingAll)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnBatteryOpt = findViewById(R.id.btnBatteryOpt)
        rvServers = findViewById(R.id.rvServers)
        tvEmptyServers = findViewById(R.id.tvEmptyServers)

        tvVersion.text = "v${BuildConfig.VERSION_NAME} • ${BuildConfig.DEVICE_FLAVOR.uppercase()}"
    }

    private fun setupRecycler() {
        adapter = ServerAdapter(
            onSelect = { server ->
                val wasSelected = prefs.getSelectedServerId() == server.id
                prefs.setSelectedServerId(server.id)
                refreshServerList()
                if (TProxyService.isRunning && !wasSelected) {
                    prepareAndConnect()
                }
            },
            onDelete = { server ->
                val list = prefs.getServers()
                list.removeAll { it.id == server.id }
                prefs.saveServers(list)
                if (prefs.getSelectedServerId() == server.id) {
                    prefs.setSelectedServerId(list.firstOrNull()?.id)
                }
                refreshServerList()
                toast("Deleted ${server.host}")
            }
        )
        rvServers.layoutManager = LinearLayoutManager(this)
        rvServers.adapter = adapter
    }

    private fun setupListeners() {
        btnPower.setOnClickListener {
            if (TProxyService.isRunning) {
                disconnectProxy()
            } else {
                prepareAndConnect()
            }
        }

        btnOneClickCli.setOnClickListener {
            val clipText = readClipboard()
            val parsed = if (clipText.isNotBlank()) CliProxyParser.parseAll(clipText) else emptyList()
            if (parsed.isNotEmpty()) {
                addParsedServers(parsed)
            } else {
                showCliPasteDialog()
            }
        }

        btnOneClickCli.setOnLongClickListener {
            showCliPasteDialog()
            true
        }

        btnAddManual.setOnClickListener { showManualAddDialog() }
        btnPingAll.setOnClickListener { pingAllServers() }
        btnCheckUpdate.setOnClickListener { checkForUpdates(silentIfUpToDate = false) }
        btnBatteryOpt.setOnClickListener { requestIgnoreBatteryOptimization() }
    }

    private fun prepareAndConnect() {
        val server = prefs.getSelectedServer()
        if (server == null) {
            toast("Please add a ProxyPorts server first (1-Click CLI or Manual)")
            return
        }
        val prep = VpnService.prepare(this)
        if (prep != null) {
            vpnPermissionLauncher.launch(prep)
        } else {
            startSelectedProxy()
        }
    }

    private fun startSelectedProxy() {
        val server = prefs.getSelectedServer() ?: return
        btnPower.isEnabled = false
        btnPower.text = "CONNECTING..."
        tvStatus.text = "CONNECTING..."
        lastTxBytes = 0L
        lastRxBytes = 0L

        val intent = Intent(this, TProxyService::class.java).apply {
            action = TProxyService.ACTION_CONNECT
            putExtra(TProxyService.EXTRA_HOST, server.host)
            putExtra(TProxyService.EXTRA_PORT, server.port)
            putExtra(TProxyService.EXTRA_USER, server.username)
            putExtra(TProxyService.EXTRA_PASS, server.password)
            putExtra(TProxyService.EXTRA_PROTOCOL, server.protocol.name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        btnPower.postDelayed({ btnPower.isEnabled = true }, 4000)
    }

    private fun disconnectProxy() {
        btnPower.isEnabled = false
        btnPower.text = "DISCONNECTING..."
        tvStatus.text = "DISCONNECTING..."
        val intent = Intent(this, TProxyService::class.java).setAction(TProxyService.ACTION_DISCONNECT)
        startService(intent)
        btnPower.postDelayed({
            btnPower.isEnabled = true
            updateConnectionUi(TProxyService.isRunning, TProxyService.activeMode)
        }, 1500)
    }

    private fun updateConnectionUi(connected: Boolean, mode: String) {
        val active = prefs.getSelectedServer()
        if (connected) {
            btnPower.text = "TAP TO DISCONNECT"
            btnPower.backgroundTintList = ContextCompat.getColorStateList(this, R.color.mtc_connected)
            tvStatus.text = if (mode.isNotBlank()) "CONNECTED • $mode" else "CONNECTED"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.mtc_connected))
        } else {
            btnPower.text = "1-CLICK CONNECT"
            btnPower.backgroundTintList = ContextCompat.getColorStateList(this, R.color.mtc_accent)
            tvStatus.text = "DISCONNECTED"
            tvStatus.setTextColor(ContextCompat.getColor(this, R.color.mtc_muted))
            tvSpeedStats.text = "↓ 0 KB/s  •  ↑ 0 KB/s"
        }
        tvActiveServer.text = if (active != null) {
            "${active.name} (${active.host}:${active.port})"
        } else {
            "No server selected"
        }
    }

    private fun refreshServerList() {
        val list = prefs.getServers()
        val selected = prefs.getSelectedServer()?.id
        if (selected != null && prefs.getSelectedServerId() != selected) {
            prefs.setSelectedServerId(selected)
        }
        adapter.submit(list, selected)
        tvEmptyServers.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        updateConnectionUi(TProxyService.isRunning, TProxyService.activeMode)
    }

    private fun readClipboard(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return ""
        return if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString().orEmpty() else ""
    }

    private fun addParsedServers(parsed: List<ProxyServer>) {
        val list = prefs.getServers()
        parsed.forEach { newSrv ->
            val exists = list.indexOfFirst {
                it.host == newSrv.host && it.port == newSrv.port && it.username == newSrv.username
            }
            if (exists >= 0) {
                list[exists] = newSrv.copy(id = list[exists].id)
            } else {
                list.add(0, newSrv)
            }
        }
        prefs.saveServers(list)
        prefs.setSelectedServerId(list.first().id)
        refreshServerList()
        toast("Added ${parsed.size} server(s) in 1 click!")
    }

    private fun showCliPasteDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_cli_paste, null)
        val etCli = view.findViewById<EditText>(R.id.etCliCommand)
        val clip = readClipboard()
        if (clip.isNotBlank()) etCli.setText(clip)

        AlertDialog.Builder(this)
            .setTitle("1-Click CLI Command Import")
            .setView(view)
            .setPositiveButton("Add Server") { _, _ ->
                val raw = etCli.text.toString()
                val parsed = CliProxyParser.parseAll(raw)
                if (parsed.isEmpty()) {
                    toast("Invalid CLI command or proxy format")
                } else {
                    addParsedServers(parsed)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManualAddDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_manual_add, null)
        val etName = view.findViewById<EditText>(R.id.etName)
        val etHost = view.findViewById<EditText>(R.id.etHost)
        val etPort = view.findViewById<EditText>(R.id.etPort)
        val etUser = view.findViewById<EditText>(R.id.etUser)
        val etPass = view.findViewById<EditText>(R.id.etPass)
        val spProto = view.findViewById<Spinner>(R.id.spProtocol)

        spProto.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ProxyProtocol.entries.map { it.label }
        )

        AlertDialog.Builder(this)
            .setTitle("Manual Add Server")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val host = etHost.text.toString().trim()
                val port = etPort.text.toString().trim().toIntOrNull()
                if (host.isEmpty() || port == null || port !in 1..65535) {
                    toast("Enter a valid IP Address and Port (1-65535)")
                    return@setPositiveButton
                }
                val server = ProxyServer(
                    name = etName.text.toString().trim().ifEmpty { "ProxyPorts $host" },
                    host = host,
                    port = port,
                    username = etUser.text.toString().trim(),
                    password = etPass.text.toString().trim(),
                    protocol = ProxyProtocol.entries[spProto.selectedItemPosition]
                )
                addParsedServers(listOf(server))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pingAllServers() {
        val servers = prefs.getServers()
        if (servers.isEmpty()) {
            toast("No servers to ping")
            return
        }
        toast("Testing latency & proxy handshake...")
        val selectedId = prefs.getSelectedServerId()
        lifecycleScope.launch {
            var selectedDiag = ""
            val updated = withContext(Dispatchers.IO) {
                servers.map { srv ->
                    val start = System.currentTimeMillis()
                    val ms = runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(srv.host, srv.port), 2500)
                        }
                        (System.currentTimeMillis() - start).toInt()
                    }.getOrDefault(-1)
                    if (srv.id == selectedId && srv.protocol != ProxyProtocol.CF_WSS) {
                        selectedDiag = testHttpConnectHandshake(srv)
                    }
                    srv.copy(latencyMs = ms)
                }.sortedBy { if (it.latencyMs < 0) Int.MAX_VALUE else it.latencyMs }
            }
            prefs.saveServers(updated)
            refreshServerList()
            toast(if (selectedDiag.isNotBlank()) selectedDiag else "Ping complete")
        }
    }

    private fun testHttpConnectHandshake(srv: ProxyServer): String {
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(srv.host, srv.port), 2500)
                s.soTimeout = 2500
                val authHeader = if (srv.username.isNotBlank()) {
                    val b64 = Base64.encodeToString(
                        "${srv.username}:${srv.password}".toByteArray(Charsets.UTF_8),
                        Base64.NO_WRAP
                    )
                    "Proxy-Authorization: Basic $b64\r\n"
                } else ""
                val req = "CONNECT 1.1.1.1:443 HTTP/1.1\r\nHost: 1.1.1.1:443\r\n${authHeader}Proxy-Connection: Keep-Alive\r\n\r\n"
                s.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                s.getOutputStream().flush()
                val buf = ByteArray(512)
                val n = s.getInputStream().read(buf)
                if (n <= 0) return "Proxy closed connection (Blocked/ISP Reset)"
                val statusLine = String(buf, 0, n, Charsets.UTF_8).lineSequence().firstOrNull().orEmpty()
                if (statusLine.contains(" 200")) "Proxy OK: $statusLine" else "Proxy Error: $statusLine"
            }
        }.getOrElse { "Proxy Unreachable: ${it.javaClass.simpleName}" }
    }

    private fun checkForUpdates(silentIfUpToDate: Boolean) {
        lifecycleScope.launch {
            val release = AutoUpdateManager.checkLatestRelease()
            if (release == null) {
                if (!silentIfUpToDate) toast("MTC Proxy is up to date (v${BuildConfig.VERSION_NAME})")
                return@launch
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Update Available: v${release.versionName}")
                .setMessage(release.changelog.ifBlank { "A new version of MTC Proxy (${BuildConfig.DEVICE_FLAVOR}) is ready to download and install." })
                .setPositiveButton("Download & Install") { _, _ -> startAutoUpdateDownload(release) }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun startAutoUpdateDownload(release: ReleaseInfo) {
        if (!AutoUpdateManager.canRequestPackageInstalls(this)) {
            toast("Allow 'Install unknown apps' for MTC Proxy, then tap Update again")
            AutoUpdateManager.openInstallPermissionSettings(this)
            return
        }

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            setPadding(48, 36, 48, 24)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Downloading v${release.versionName}...")
            .setView(progressBar)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            val apk = AutoUpdateManager.downloadApk(this@MainActivity, release.downloadUrl) { pct ->
                progressBar.progress = pct
            }
            dlg.dismiss()
            if (apk == null) {
                toast("Download failed. Check internet connection.")
            } else {
                AutoUpdateManager.installApk(this@MainActivity, apk)
            }
        }
    }

    private fun requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(intent) }.onFailure {
                    toast("Open Battery Settings and set MTC Proxy to Unrestricted")
                }
            } else {
                toast("Battery Optimization already disabled (Max Speed Ready)")
            }
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val mbps = (bytesPerSec * 8.0) / 1_000_000.0
        return if (mbps >= 1.0) String.format("%.1f Mbps", mbps)
        else String.format("%.0f KB/s", bytesPerSec / 1024.0)
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1_073_741_824L -> String.format("%.2f GB", bytes / 1_073_741_824.0)
            bytes >= 1_048_576L -> String.format("%.1f MB", bytes / 1_048_576.0)
            else -> String.format("%.0f KB", bytes / 1024.0)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
