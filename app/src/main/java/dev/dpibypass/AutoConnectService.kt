package dev.dpibypass

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * One gelen uygulamayi izler. Secili uygulamalardan biri one gelince ve
 * "otomatik baglan" acikken baglantiyi baslatir.
 */
class AutoConnectService : AccessibilityService() {

    private var lastPkg = ""

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        // Bildirim cantasi ve kendi ekranimiz gecis sayilmaz.
        if (pkg == packageName || pkg == SYSTEMUI) return
        val prev = lastPkg
        lastPkg = pkg
        if (pkg == prev) return
        if (!Prefs.autoConnect(this)) return
        if (Prefs.state(this) != "off") return
        if (!Prefs.selectedPackages(this).contains(pkg)) return
        AutoConnect.start(this)
    }

    override fun onInterrupt() {
    }

    companion object {
        private const val SYSTEMUI = "com.android.systemui"
    }
}
