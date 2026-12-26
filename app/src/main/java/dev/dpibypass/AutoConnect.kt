package dev.dpibypass

import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Secili bir uygulama one geldiginde baglantiyi kendiliginden baslatir.
 * Uygulamayi izlemek icin kullanim erisimi izni kullanilir (WatcherService).
 */
object AutoConnect {

    /** Servisi baslatir: root yoksa ya da root tercihi kapaliysa VPN modu. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val wantRoot = Prefs.sp(app).getBoolean("root", false) && RootManager.hasRoot()
        val action = if (wantRoot) BypassVpnService.ACTION_START_ROOT else BypassVpnService.ACTION_START_VPN
        val intent = Intent(app, BypassVpnService::class.java).setAction(action)
        try {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(intent) else app.startService(intent)
        } catch (_: Throwable) {
            // Android 12+ arka plandan on planli servisi engelleyebilir.
            // Bu durumda normal servis baslatmayi dene.
            try {
                app.startService(intent)
            } catch (t: Throwable) {
                Prefs.setLastError(app, "Otomatik baglanmadi: ${t.javaClass.simpleName}")
            }
        }
    }
}
