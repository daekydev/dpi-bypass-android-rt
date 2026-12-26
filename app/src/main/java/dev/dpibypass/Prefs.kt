package dev.dpibypass

import android.content.Context
import android.content.SharedPreferences

/** Ayarlar (SharedPreferences). */
object Prefs {
    fun sp(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("dpibypass", Context.MODE_PRIVATE)

    fun selectedPackages(ctx: Context): Set<String> {
        val sp = sp(ctx)
        val stored = sp.getStringSet("apps", null)
        if (stored != null) return HashSet(stored)
        // Ilk calistirma: varsayilan olarak Discord + Roblox (yalnizca kurulu olanlar).
        val installed = HashSet<String>()
        val pm = ctx.packageManager
        for (pkg in ConfigJson.DEFAULT_APPS) {
            try {
                pm.getApplicationInfo(pkg, 0)
                installed.add(pkg)
            } catch (_: Throwable) {
            }
        }
        sp.edit().putStringSet("apps", installed).apply()
        return installed
    }

    fun setSelectedPackages(ctx: Context, packages: Set<String>) {
        sp(ctx).edit().putStringSet("apps", packages).apply()
    }

    /** "off" | "vpn" | "root" */
    fun state(ctx: Context): String = sp(ctx).getString("state", "off") ?: "off"
    fun setState(ctx: Context, state: String) = sp(ctx).edit().putString("state", state).apply()
    fun setLastError(ctx: Context, msg: String) = sp(ctx).edit().putString("last_error", msg).apply()
    fun lastError(ctx: Context): String = sp(ctx).getString("last_error", "") ?: ""

    /** Tunel kisayol ile baslatildiysa true (bosta kalinca kendiliginden kapanir). */
    fun autoOwned(ctx: Context): Boolean = sp(ctx).getBoolean("auto_owned", false)
    fun setAutoOwned(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean("auto_owned", on).apply()
}
