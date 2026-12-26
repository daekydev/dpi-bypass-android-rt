package dev.dpibypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor

/**
 * On planda calisan servis. Bildirimde baglanti durumunu gosterir.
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
        const val ACTION_STOP = "dev.dpibypass.STOP"
        const val EXTRA_AUTO_STOP = "auto_stop"
        const val NOTIF_ID = 1001
        const val CHANNEL_ID = "dpibypass_status"
        const val ROOT_TCP_PORT = 45678
        const val ROOT_DNS_PORT = 45679
        private const val ACCENT = 0xFF8B5CF6.toInt()
        /** Kisayolla acilan tunel bu kadar saniye bos kalirsa kendiliginden kapanir. */
        private const val IDLE_STOP_SECS = 90L
    }

    private var tun: ParcelFileDescriptor? = null
    private var rootActive = false
    private var appliedRules = false
    private var mode = "off"
    private var autoOwned = false
    private var appCount = 0
    private var notified = false
    private var lastRestart = 0L
    private var channelReady = false
    private var lastNotifLine = ""
    private var openIntent: PendingIntent? = null
    private var stopIntent: PendingIntent? = null

    private val handler = Handler(Looper.getMainLooper())
    private val updater = object : Runnable {
        override fun run() {
            if (mode != "off" && autoOwned) {
                val idle = try {
                    NativeBridge.idleSeconds()
                } catch (_: Throwable) {
                    0L
                }
                if (idle >= IDLE_STOP_SECS) {
                    autoOwned = false
                    Prefs.setAutoOwned(this@BypassVpnService, false)
                    Prefs.setState(this@BypassVpnService, "off")
                    cleanup()
                    stopSelf()
                    return
                }
            }
            if (mode != "off" && !engineAlive()) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastRestart > 5000) {
                    lastRestart = now
                    if (mode == "root") startRootMode() else startVpnMode()
                }
            }
            updateNotification()
            handler.postDelayed(this, 15000)
        }
    }

    private fun engineAlive(): Boolean = try {
        NativeBridge.isRunning()
    } catch (_: Throwable) {
        false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                autoOwned = false
                Prefs.setAutoOwned(this, false)
                Prefs.setState(this, "off")
                cleanup()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_ROOT -> {
                autoOwned = intent.getBooleanExtra(EXTRA_AUTO_STOP, false)
                Prefs.setAutoOwned(this, autoOwned)
                startRootMode()
            }
            ACTION_START_VPN -> {
                autoOwned = intent.getBooleanExtra(EXTRA_AUTO_STOP, false)
                Prefs.setAutoOwned(this, autoOwned)
                startVpnMode()
            }
            else -> {
                // START_STICKY yeniden baslatmasi (intent null).
                autoOwned = Prefs.autoOwned(this)
                when (Prefs.state(this)) {
                    "root" -> startRootMode()
                    "vpn" -> startVpnMode()
                    else -> {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }
            }
        }
        return START_STICKY
    }

    // ---------------------------------------------------------------- bildirim

    private fun ensureChannel() {
        if (channelReady || Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Bağlantı durumu",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "DPI bypass açıkken bağlantı durumunu gösterir"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
        channelReady = true
    }

    private fun buildNotification(text: String): Notification {
        ensureChannel()
        val open = openIntent ?: PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { openIntent = it }
        val stop = stopIntent ?: PendingIntent.getService(
            this,
            1,
            Intent(this, BypassVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { stopIntent = it }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder
            .setContentTitle("Geçit — Bağlı")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "Durdur", stop
            ).build())
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun foreground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        notified = true
    }

    private fun statusLine(): String {
        val base = if (mode == "root") "Root modu" else "VPN bağlı"
        val apps = if (appCount > 0) "$appCount uygulama" else "tüm uygulamalar"
        // Baglanti sayilari bildirime yazilmaz: her guncelleme JNI cagrisi ve
        // JSON ayristirma demek olurdu. Sayilar ana ekranda gorunur.
        return "$base • $apps"
    }

    private fun updateNotification() {
        if (!notified || mode == "off") return
        // Metin degismediyse sistem bildirimini yeniden cizdirmeyiz; bu, boşta
        // duran baglantida pil ve uyandirma maliyetini sifira indirir.
        val line = statusLine()
        if (line == lastNotifLine) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(line))
            lastNotifLine = line
        } catch (_: Throwable) {
        }
    }

    private fun startUpdater() {
        handler.removeCallbacks(updater)
        handler.postDelayed(updater, 15000)
    }

    private fun stopUpdater() {
        handler.removeCallbacks(updater)
    }

    private fun fail(msg: String) {
        Prefs.setLastError(this, msg)
        Prefs.setState(this, "off")
        cleanup()
        stopSelf()
    }

    private fun cleanup() {
        stopUpdater()
        mode = "off"
        notified = false
        lastNotifLine = ""
        // Remove the notification first so the user sees the stop at once.
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {
        }
        try {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_ID)
        } catch (_: Throwable) {
        }
        // Close the TUN fd before touching native code. `NativeBridge.stop()`
        // is bounded but may take a moment if an old DNS request is still
        // pending; the system VPN indicator must not wait for that.
        try {
            tun?.close()
        } catch (_: Throwable) {
        }
        tun = null
        try {
            NativeBridge.stop()
        } catch (_: Throwable) {
        }
        if (rootActive || appliedRules) {
            RootManager.removeRules(this, Prefs.selectedPackages(this), ROOT_TCP_PORT, ROOT_DNS_PORT)
            rootActive = false
            appliedRules = false
        }
    }

    // ------------------------------------------------------------- VPN modu

    private fun startVpnMode() {
        try {
            cleanup()
            foreground("Bağlanıyor…")

            val selected = Prefs.selectedPackages(this).filter { it != packageName }
            val builder = Builder()
                .setSession("Geçit")
                .setMtu(1500)
                .addAddress("10.111.222.1", 24)
                .addRoute("0.0.0.0", 0)
            // Tunnel DNS: the phone's own resolver. All other queries are
            // forwarded to it by the engine (listed domains use DoH).
            builder.addDnsServer(ConfigJson.systemDnsV4(this) ?: "1.1.1.1")
            try {
                builder.setMetered(false)
            } catch (_: Throwable) {
            }
            // IPv4 only. An IPv6 route inside the tunnel made apps try IPv6
            // over networks without IPv6 and broke Roblox connections.
            //
            // App-based tunneling: Android does not allow mixing an allowed
            // list with a disallowed list, so use one or the other. With an
            // allowed list our own traffic is outside the tunnel already.
            var allowedCount = 0
            for (pkg in selected) {
                try {
                    builder.addAllowedApplication(pkg)
                    allowedCount++
                } catch (_: Throwable) {
                    // paket kurulu degil
                }
            }
            if (allowedCount == 0) {
                // No app selected: tunnel everything except ourselves
                // (upstream sockets and DoH must stay outside).
                try {
                    builder.addDisallowedApplication(packageName)
                } catch (_: Throwable) {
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
            mode = "vpn"
            appCount = allowedCount
            Prefs.setLastError(this, "")
            Prefs.setState(this, "vpn")
            val text = if (allowedCount == 0) {
                "Tüm uygulamalar tünellendi"
            } else {
                "$allowedCount uygulama tünellendi"
            }
            foreground("VPN bağlı • $text")
            startUpdater()
        } catch (t: Throwable) {
            fail("VPN hatasi: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // ------------------------------------------------------------ Root modu

    private fun startRootMode() {
        try {
            cleanup()
            foreground("Bağlanıyor…")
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
            mode = "root"
            appCount = selected.size
            Prefs.setLastError(this, "")
            Prefs.setState(this, "root")
            foreground("Root modu • ${selected.size} uygulama tünellendi")
            startUpdater()
        } catch (t: Throwable) {
            fail("Root modu hatasi: ${t.javaClass.simpleName}: ${t.message ?: ""}")
        }
    }

    // -------------------------------------------------------------- yasam dongusu

    override fun onRevoke() {
        autoOwned = false
        Prefs.setAutoOwned(this, false)
        cleanup()
        Prefs.setState(this, "off")
        stopSelf()
    }

    override fun onDestroy() {
        cleanup()
        autoOwned = false
        Prefs.setAutoOwned(this, false)
        if (Prefs.state(this) != "off") Prefs.setState(this, "off")
        super.onDestroy()
    }
}
