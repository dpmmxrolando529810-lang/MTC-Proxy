package com.mtcproxy.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.N)
class MtcQuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        syncTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = ProxyPrefs(this)
        if (prefs.isConnected()) {
            val i = Intent(this, TProxyService::class.java).setAction(TProxyService.ACTION_DISCONNECT)
            startService(i)
        } else {
            val server = prefs.getSelectedServer()
            val prep = VpnService.prepare(this)
            if (server == null || prep != null) {
                val launch = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    startActivityAndCollapse(
                        android.app.PendingIntent.getActivity(this, 0, launch, android.app.PendingIntent.FLAG_IMMUTABLE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(launch)
                }
                return
            }
            val i = Intent(this, TProxyService::class.java).apply {
                action = TProxyService.ACTION_CONNECT
                putExtra(TProxyService.EXTRA_HOST, server.host)
                putExtra(TProxyService.EXTRA_PORT, server.port)
                putExtra(TProxyService.EXTRA_USER, server.username)
                putExtra(TProxyService.EXTRA_PASS, server.password)
                putExtra(TProxyService.EXTRA_PROTOCOL, server.protocol.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
        }
        syncTile()
    }

    private fun syncTile() {
        val tile = qsTile ?: return
        val prefs = ProxyPrefs(this)
        val connected = prefs.isConnected()
        tile.state = if (connected) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (connected) "MTC Connected" else "MTC Proxy"
        tile.updateTile()
    }

    companion object {
        fun requestUpdate(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching {
                    requestListeningState(
                        context,
                        ComponentName(context, MtcQuickTileService::class.java)
                    )
                }
            }
        }
    }
}
