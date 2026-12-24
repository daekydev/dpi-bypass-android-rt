package dev.dpibypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor

/**
 * On planda calisan servis.
 *
 *  - VPN modu (root gerekmez): VpnService TUN acar. Sadece secili uygulamalar
 *    tunel icine alinir (addAllowedApplication); uygulamanin kendisi ve diger
 *    tum trafik tunelin disinda kalir. TUN paketleri Rust motoruna verilir.
 *  - Root modu: VPN yuvasi kullanilmaz. Rust yerel proxy dinler, iptables
 *    kurallari secili uygulamalarin TCP ve UDP/53 trafigini oraya yonlendirir.
 */
class BypassVpnService : VpnService() {

    companion object {
        const val ACTION_START_VPN = "dev.dpibypass.START_VPN"
        const val ACTION_START_ROOT = "dev.dpibypass.START_ROOT"
        const val NOTIF_ID = 1001
        const val CHANNEL_ID = "dpibypass"
        const val ROOT_TCP_PORT = 45678
        const val ROOT_DNS_PORT = 45679
    }

    private var tun: ParcelFileDescriptor? = null
    private var rootActive = false
    private var appliedRules = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_ROOT -> startRootMode()
            else -> startVpnMode()
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------- helpers

    private fun foreground(text: String) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "dpibypass", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("dpibypass")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun fail(msg: String) {
        Prefs.setLastError(this, msg)
        Prefs.setState(this, "off")
        cleanup()
        stopSelf()
    }

    private fun cleanup() {
        try {
            NativeBridge.stop()
        } catch (_: Throwable) {
        }
        try {
            tun?.close()
        } catch (_: Throwable) {
        }
        tun = null
        if (rootActive || appliedRules) {
            RootManager.removeRules(this, Prefs.selectedPackages(this), ROOT_TCP_PORT, ROOT_DNS_PORT)
            rootActive = false
            appliedRules = false
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------- VPN modu

    private fun startVpnMode() {
        try {
            cleanup()
            foreground("VPN hazirlaniyor...")

            val selected = Prefs.selectedPackages(this)
            val builder = Builder()
                .setSession("dpibypass")
                .setMtu(1500)
                .addAddress("10.111.222.1", 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
            // IPv6 (cihaz/ag desteklemezse yoksayilir).
            try {
                builder.addAddress("fd00:111:222::1", 64)
                builder.addRoute("::", 0)
                builder.addDnsServer("2606:4700:4700::1111")
            } catch (_: Throwable) {
            }
            // Kendi trafigimiz (upstream soketler, DoH) tunelin disinda kalsin.
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Throwable) {
            }
            // Uygulama bazli tunelleme: sadece secili uygulamalar tunel icine girer.
            var allowedCount = 0
            for (pkg in selected) {
                if (pkg == packageName) continue // kendimiz tunelin disindayiz
                try {
                    builder.addAllowedApplication(pkg)
                    allowedCount++
                } catch (_: Throwable) {
                    // paket kurulu degil
                }
            }

            val pfd = builder.establish() ?: run {
                fail("VPN tuneli acilamadi (izin reddedilmis olabilir)")
                return
            }
            tun = pfd

            val rc = try {
                NativeBridge.startVpn(pfd.fd, ConfigJson.build(this))
            } catch (t: Throwable) {
                fail("Rust motoru yuklenemedi: ${t.javaClass.simpleName}")
                return
            }
            if (rc != 0) {
                fail("Motor baslatilamadi (kod $rc)")
                return
            }
            Prefs.setLastError(this, "")
            Prefs.setState(this, "vpn")
            val text = if (allowedCount == 0) {
                "DPI bypass aktif (tum uygulamalar)"
            } else {
                "DPI bypass aktif ($allowedCount uygulama)"
            }
            foreground(text)
        } catch (t: Throwable) {
            fail("VPN hatasi: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // ------------------------------------------------------------ Root modu

    private fun startRootMode() {
        try {
            cleanup()
            foreground("Root modu hazirlaniyor...")
            if (!RootManager.hasRoot()) {
                fail("Root erisimi yok (su bulunamadi)")
                return
            }
            val selected = Prefs.selectedPackages(this)
            val rc = try {
                NativeBridge.startRoot(ConfigJson.build(this), ROOT_TCP_PORT, ROOT_DNS_PORT)
            } catch (t: Throwable) {
                fail("Rust motoru yuklenemedi: ${t.javaClass.simpleName}")
                return
            }
            if (rc != 0) {
                fail("Root motoru baslatilamadi (kod $rc)")
                return
            }
            appliedRules = true
            if (!RootManager.applyRules(this, selected, ROOT_TCP_PORT, ROOT_DNS_PORT)) {
                fail("iptables kurallari eklenemedi (root izni verildi mi?)")
                return
            }
            rootActive = true
            Prefs.setLastError(this, "")
            Prefs.setState(this, "root")
            foreground("DPI bypass aktif (root, ${selected.size} uygulama)")
        } catch (t: Throwable) {
            fail("Root modu hatasi: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // -------------------------------------------------------------- yasam dongusu

    override fun onRevoke() {
        cleanup()
        Prefs.setState(this, "off")
        stopSelf()
    }

    override fun onDestroy() {
        cleanup()
        if (Prefs.state(this) != "off") Prefs.setState(this, "off")
        super.onDestroy()
    }
}
