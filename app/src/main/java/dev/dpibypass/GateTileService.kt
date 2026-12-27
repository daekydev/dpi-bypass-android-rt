package dev.dpibypass

import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Bildirim panelindeki hizli ayar karosu ("Geçit").
 *
 * Karo bagliysa durdurur, kapaliysa baglanir. Arka planda surekli calismaz;
 * yalnizca panel acildiginda durumu tazeler. Ilk baglanmada VPN izni yoksa
 * izin ekranini LaunchActivity acar.
 */
class GateTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (Prefs.state(this) != "off") {
            stopTunnel()
            refreshTile(forceOn = false)
            return
        }
        val wantRoot = Prefs.sp(this).getBoolean("root", false) && RootManager.hasRoot()
        if (!wantRoot) {
            val prep = try {
                VpnService.prepare(this)
            } catch (_: Throwable) {
                null
            }
            if (prep != null) {
                // VPN izni henuz yok: izin ekranini acar, izin verilince baglanir.
                try {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(LaunchActivity.toggleIntent(this))
                } catch (_: Throwable) {
                }
                return
            }
        }
        startTunnel(wantRoot)
        refreshTile(forceOn = true)
    }

    private fun startTunnel(wantRoot: Boolean) {
        val action = if (wantRoot) BypassVpnService.ACTION_START_ROOT else BypassVpnService.ACTION_START_VPN
        val i = Intent(this, BypassVpnService::class.java)
            .setAction(action)
            .putExtra(BypassVpnService.EXTRA_AUTO_STOP, false)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (_: Throwable) {
            try {
                startService(i)
            } catch (_: Throwable) {
                Prefs.setLastError(this, "Bağlantı başlatılamadı")
            }
        }
    }

    private fun stopTunnel() {
        try {
            startService(Intent(this, BypassVpnService::class.java).setAction(BypassVpnService.ACTION_STOP))
        } catch (_: Throwable) {
            stopService(Intent(this, BypassVpnService::class.java))
        }
        Prefs.setState(this, "off")
    }

    private fun refreshTile(forceOn: Boolean? = null) {
        val tile = qsTile ?: return
        val on = forceOn ?: (Prefs.state(this) != "off")
        try {
            tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            tile.label = "Geçit"
            if (Build.VERSION.SDK_INT >= 29) {
                tile.subtitle = if (on) "Bağlı" else "Kapalı"
            }
            tile.icon = Icon.createWithResource(this, R.drawable.ic_notification)
            tile.updateTile()
        } catch (_: Throwable) {
        }
    }
}
