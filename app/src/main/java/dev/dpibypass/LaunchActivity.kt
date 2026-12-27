package dev.dpibypass

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Ana ekran kisayolundan ve hizli ayar karosundan cagrilir.
 *
 * - Kısayol (dpibypass://launch/<paket>): once tuneli baslatir (VPN izni
 *   gerekiyorsa onu sorar), baglanti hazir olunca hedef uygulamayi acar ve
 *   kapanir. Boylece arka planda calisan bir izleyici servise gerek kalmaz.
 * - Kara (dpibypass://launch/toggle): bagliysa durdurur, kapaliysa baglanir.
 *   VPN izni yoksa once onu sorar.
 */
class LaunchActivity : Activity() {

    companion object {
        const val SCHEME = "dpibypass"
        const val HOST = "launch"
        const val TOGGLE = "toggle"
        private const val REQ_VPN = 202
        private const val WAIT_MS = 2500L
        private const val STEP_MS = 50L

        private fun uri(path: String): Intent = Intent(
            Intent.ACTION_VIEW,
            Uri.Builder().scheme(SCHEME).authority(HOST).appendPath(path).build()
        )

        /** Kisayolun acacagi niyet: dpibypass://launch/<paket> */
        fun intentFor(ctx: Context, pkg: String): Intent =
            uri(pkg).setClass(ctx, LaunchActivity::class.java)

        /** Hizli ayar karosu icin: dpibypass://launch/toggle */
        fun toggleIntent(ctx: Context): Intent =
            uri(TOGGLE).setClass(ctx, LaunchActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var target = ""
    private var toggleMode = false
    private var waited = 0L
    private var opened = false

    private val waiter = object : Runnable {
        override fun run() {
            if (opened) return
            if (Prefs.state(this@LaunchActivity) != "off") {
                openTarget()
                return
            }
            if (waited >= WAIT_MS) {
                openTarget()
                return
            }
            waited += STEP_MS
            handler.postDelayed(this, STEP_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent?.data?.lastPathSegment ?: ""
        if (path == TOGGLE) {
            toggleMode = true
            handleToggle()
            return
        }
        target = path
        if (target.isEmpty()) {
            finish()
            return
        }
        val selected = Prefs.selectedPackages(this).contains(target)
        if (!selected || Prefs.state(this) != "off") {
            // Uygulama secili degilse ya da tunel zaten aciksa dogrudan ac.
            openTarget()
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
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(prep, REQ_VPN)
                } catch (_: Throwable) {
                    openTarget()
                }
                return
            }
        }
        startTunnel(wantRoot, autoStop = true)
    }

    /** Kara: bagliysa durdurur, kapaliysa baglanir (bosta kendiliginden kapanmaz). */
    private fun handleToggle() {
        if (Prefs.state(this) != "off") {
            try {
                startService(Intent(this, BypassVpnService::class.java).setAction(BypassVpnService.ACTION_STOP))
            } catch (_: Throwable) {
                stopService(Intent(this, BypassVpnService::class.java))
            }
            Prefs.setState(this, "off")
            finish()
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
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(prep, REQ_VPN)
                } catch (_: Throwable) {
                    finish()
                }
                return
            }
        }
        startTunnel(wantRoot, autoStop = false)
        finish()
    }

    private fun startTunnel(wantRoot: Boolean, autoStop: Boolean) {
        val action = if (wantRoot) BypassVpnService.ACTION_START_ROOT else BypassVpnService.ACTION_START_VPN
        val i = Intent(this, BypassVpnService::class.java)
            .setAction(action)
            .putExtra(BypassVpnService.EXTRA_AUTO_STOP, autoStop)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (_: Throwable) {
            try {
                startService(i)
            } catch (_: Throwable) {
                Prefs.setLastError(this, "Bağlantı başlatılamadı")
            }
        }
        if (!autoStop) return
        waited = 0L
        handler.removeCallbacks(waiter)
        handler.postDelayed(waiter, STEP_MS)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_VPN) return
        if (resultCode == RESULT_OK) {
            if (toggleMode) {
                startTunnel(false, autoStop = false)
                finish()
            } else {
                startTunnel(false, autoStop = true)
            }
        } else {
            Toast.makeText(this, "VPN izni verilmedi.", Toast.LENGTH_LONG).show()
            if (toggleMode) finish() else openTarget()
        }
    }

    private fun openTarget() {
        if (opened) return
        opened = true
        handler.removeCallbacks(waiter)
        try {
            val launch = packageManager.getLaunchIntentForPackage(target)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                startActivity(launch)
            } else {
                Toast.makeText(this, "Uygulama bulunamadı.", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
        } finally {
            finish()
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(waiter)
        super.onDestroy()
    }
}
