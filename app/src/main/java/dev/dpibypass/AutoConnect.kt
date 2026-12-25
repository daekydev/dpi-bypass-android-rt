package dev.dpibypass

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/**
 * Secili bir uygulama one geldiginde baglantiyi kendiliginden baslatir.
 * Uygulamayi izlemek icin erisilebilirlik servisi kullanilir.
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

    /** Erisilebilirlik servisi sistem ayarlarinda acik mi? */
    fun isEnabled(ctx: Context): Boolean {
        return try {
            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
            val me = ComponentName(ctx, AutoConnectService::class.java)
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { info ->
                    val si = info.resolveInfo?.serviceInfo
                    si != null && si.packageName == me.packageName && si.name == me.className
                }
        } catch (_: Throwable) {
            false
        }
    }

    /** Erisilebilirlik ayarlari ekranini acar. */
    fun openSettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Throwable) {
        }
    }
}
