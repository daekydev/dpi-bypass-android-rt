package dev.dpibypass

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock

/**
 * Secili uygulamalardan biri one gelince baglantiyi baslatir.
 *
 * Erisilebilirlik izni kullanmaz. "Kullanim erisimi" izniyle Android'in
 * UsageStatsManager kaydindan yalnizca ondeki uygulamanin paket adini okur.
 *
 * Pil tasarrufu:
 *  - Sorgu yalnizca ekran acikken yapilir (1,5 s'de bir); ekran kapaninca
 *    zamanlayici tamamen durur, hicbir uyandirma olmaz.
 *  - Ayarlar ve secili uygulama listesi her sorguda okunmaz; bellek onbellegi
 *    ayar degisince dinleyici ile guncellenir.
 *  - Bu servis baglantiyi baslattiysa ve kullanici secili olmayan bir
 *    uygulamaya gecerse tunel 10 saniye sonra kendiliginden kapanir; boylece
 *    motor arka planda bos yere calismaz.
 */
class WatcherService : Service() {

    companion object {
        const val ACTION_DISABLE = "dev.dpibypass.WATCH_DISABLE"
        const val NOTIF_ID = 1002
        const val CHANNEL_ID = "dpibypass_watch"
        private const val POLL_MS = 1500L
        private const val GRACE_MS = 10_000L
        private const val OWN_GRACE_MS = 15_000L
        private const val SYSTEMUI = "com.android.systemui"
        private const val ACCENT = 0xFF8B5CF6.toInt()

        /** Otomatik baglanma acik ve izin varsa izleyiciyi ayakta tutar; yoksa durdurur. */
        fun sync(ctx: Context) {
            val app = ctx.applicationContext
            val want = Prefs.autoConnect(app) && UsageWatcher.hasUsageAccess(app)
            val intent = Intent(app, WatcherService::class.java)
            try {
                if (want) {
                    if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
                } else {
                    app.stopService(intent)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var usm: UsageStatsManager
    private var auto = false
    private var state = "off"
    private var selected: Set<String> = emptySet()
    private var listening = false
    private var polling = false
    private var lastQuery = 0L
    private var lastFg = ""
    private var channelReady = false
    private var openIntent: PendingIntent? = null
    private var offIntent: PendingIntent? = null
    /** Tunel bu servis tarafindan otomatik baslatildiysa true. */
    private var owned = false
    private var ownedAt = 0L

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "auto_connect" -> auto = Prefs.autoConnect(this)
            "state" -> {
                state = Prefs.state(this)
                if (state == "off") owned = false
            }
            "apps" -> selected = Prefs.selectedPackages(this)
            null -> reload()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> startPolling()
                Intent.ACTION_SCREEN_OFF -> stopPolling()
            }
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (!polling) return
            pollOnce()
            handler.postDelayed(this, POLL_MS)
        }
    }

    private val stopRunnable = Runnable {
        if (owned && state != "off") {
            owned = false
            try {
                startService(Intent(this, BypassVpnService::class.java).setAction(BypassVpnService.ACTION_STOP))
            } catch (_: Throwable) {
                try {
                    stopService(Intent(this, BypassVpnService::class.java))
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        if (!listening) {
            Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefsListener)
            listening = true
        }
        reload()
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            registerReceiver(screenReceiver, filter)
        } catch (_: Throwable) {
        }
    }

    private fun reload() {
        auto = Prefs.autoConnect(this)
        state = Prefs.state(this)
        selected = Prefs.selectedPackages(this)
        if (state == "off") owned = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISABLE) {
            Prefs.setAutoConnect(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        // startForegroundService ile baslatildiysa once bildirim gosterilmelidir.
        try {
            foreground()
        } catch (_: Throwable) {
        }
        if (!Prefs.autoConnect(this) || !UsageWatcher.hasUsageAccess(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        lastQuery = 0L
        lastFg = ""
        if (isScreenOn()) startPolling() else stopPolling()
        return START_STICKY
    }

    private fun isScreenOn(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive != false
        } catch (_: Throwable) {
            true
        }
    }

    private fun startPolling() {
        if (polling) return
        polling = true
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    private fun stopPolling() {
        polling = false
        handler.removeCallbacks(poll)
        // Ekran kapaninca zaman damgasini sifirla; ekran acilinca yalnizca son
        // 10 saniye sorgulanir, aradaki bosluk taranmaz.
        lastQuery = 0L
        lastFg = ""
    }

    private fun pollOnce() {
        val now = System.currentTimeMillis()
        val from = if (lastQuery == 0L) now - 10_000L else lastQuery
        if (from >= now) return
        val events = try {
            usm.queryEvents(from, now)
        } catch (_: Throwable) {
            null
        }
        lastQuery = now
        if (events == null) return
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            // ACTIVITY_RESUMED = 1 (eski adi MOVE_TO_FOREGROUND), tum surumlerde ayni deger.
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                val pkg = e.packageName ?: continue
                onForeground(pkg)
            }
        }
    }

    private fun onForeground(pkg: String) {
        if (pkg == packageName) return
        if (pkg == lastFg) return
        lastFg = pkg
        if (selected.contains(pkg)) {
            handler.removeCallbacks(stopRunnable)
            if (!auto) return
            if (state == "off") {
                if (!owned) {
                    owned = true
                    ownedAt = SystemClock.elapsedRealtime()
                }
                AutoConnect.start(this)
            }
        } else if (pkg != SYSTEMUI) {
            if (owned && state != "off" && SystemClock.elapsedRealtime() - ownedAt > OWN_GRACE_MS) {
                handler.removeCallbacks(stopRunnable)
                handler.postDelayed(stopRunnable, GRACE_MS)
            }
        }
    }

    // ---------------------------------------------------------------- bildirim

    private fun ensureChannel() {
        if (channelReady || Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Otomatik bağlanma",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Seçili uygulama açılınca bağlantıyı başlatır"
                setShowBadge(false)
            }
        )
        channelReady = true
    }

    private fun foreground() {
        ensureChannel()
        val open = openIntent ?: PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { openIntent = it }
        val off = offIntent ?: PendingIntent.getService(
            this,
            2,
            Intent(this, WatcherService::class.java).setAction(ACTION_DISABLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        ).also { offIntent = it }
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("Geçit")
            .setContentText("Otomatik bağlanma açık • seçili uygulama açılınca bağlanır")
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(ACCENT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel, "Kapat", off
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onDestroy() {
        stopPolling()
        handler.removeCallbacks(stopRunnable)
        if (listening) {
            Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
            listening = false
        }
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
