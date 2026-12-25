package dev.dpibypass

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.view.accessibility.AccessibilityEvent

/**
 * One gelen uygulamayi izler. Secili uygulamalardan biri one gelince ve
 * "otomatik baglan" acikken baglantiyi baslatir.
 *
 * Pil tasarrufu: ayarlar ve secili uygulama listesi her olayda diskten /
 * SharedPreferences'tan okunmaz; servis acilirken bir kez okunur ve ayar
 * degisince dinleyici ile guncellenir. Boylece her pencere olayi yalnizca
 * birkac bellek karsilastirmasi yapar.
 */
class AutoConnectService : AccessibilityService() {

    private var lastPkg = ""
    private var auto = false
    private var state = "off"
    private var selected: Set<String> = emptySet()

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "auto_connect" -> auto = Prefs.autoConnect(this)
            "state" -> state = Prefs.state(this)
            "apps" -> selected = Prefs.selectedPackages(this)
            null -> reload()
        }
    }
    private var listening = false

    override fun onCreate() {
        super.onCreate()
        if (!listening) {
            Prefs.sp(this).registerOnSharedPreferenceChangeListener(prefsListener)
            listening = true
        }
        reload()
    }

    private fun reload() {
        auto = Prefs.autoConnect(this)
        state = Prefs.state(this)
        selected = Prefs.selectedPackages(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Bildirim cantasi ve kendi ekranimiz gecis sayilmaz.
        if (pkg == packageName || pkg == SYSTEMUI) return
        if (pkg == lastPkg) return
        lastPkg = pkg
        if (!auto || state != "off") return
        if (!selected.contains(pkg)) return
        AutoConnect.start(this)
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (listening) {
            Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
            listening = false
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (listening) {
            Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
            listening = false
        }
        super.onDestroy()
    }

    companion object {
        private const val SYSTEMUI = "com.android.systemui"
    }
}
