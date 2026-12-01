package com.mtcproxy.app

import android.content.Context
import android.content.SharedPreferences

class ProxyPrefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("mtc_proxy_prefs", Context.MODE_PRIVATE)

    fun getServers(): MutableList<ProxyServer> =
        ProxyServer.listFromJson(prefs.getString(KEY_SERVERS, null))

    fun saveServers(servers: List<ProxyServer>) {
        prefs.edit().putString(KEY_SERVERS, ProxyServer.listToJson(servers)).apply()
    }

    fun getSelectedServerId(): String? = prefs.getString(KEY_SELECTED_ID, null)

    fun setSelectedServerId(id: String?) {
        prefs.edit().putString(KEY_SELECTED_ID, id).apply()
    }

    fun getSelectedServer(): ProxyServer? {
        val list = getServers()
        val id = getSelectedServerId()
        return list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }

    fun isConnected(): Boolean = prefs.getBoolean(KEY_CONNECTED, false)

    fun setConnected(connected: Boolean) {
        prefs.edit().putBoolean(KEY_CONNECTED, connected).commit()
    }

    fun getActiveModeLabel(): String = prefs.getString(KEY_ACTIVE_MODE, "") ?: ""

    fun setActiveModeLabel(label: String) {
        prefs.edit().putString(KEY_ACTIVE_MODE, label).commit()
    }

    fun getLastStats(): LongArray = longArrayOf(
        prefs.getLong(KEY_TX_BYTES, 0L),
        prefs.getLong(KEY_RX_BYTES, 0L)
    )

    fun setLastStats(txBytes: Long, rxBytes: Long) {
        prefs.edit()
            .putLong(KEY_TX_BYTES, txBytes)
            .putLong(KEY_RX_BYTES, rxBytes)
            .apply()
    }

    companion object {
        private const val KEY_SERVERS = "servers_json"
        private const val KEY_SELECTED_ID = "selected_server_id"
        private const val KEY_CONNECTED = "vpn_connected"
        private const val KEY_ACTIVE_MODE = "active_mode"
        private const val KEY_TX_BYTES = "tx_bytes"
        private const val KEY_RX_BYTES = "rx_bytes"
    }
}
