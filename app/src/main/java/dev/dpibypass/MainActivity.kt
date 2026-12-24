package dev.dpibypass

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var strategySpinner: android.widget.Spinner
    private lateinit var ttlEdit: EditText
    private lateinit var dohCheck: CheckBox
    private lateinit var rootCheck: CheckBox
    private val appChecks = ArrayList<Pair<String, CheckBox>>()

    private val strategies = arrayOf("tlsrec (onerilen)", "split", "fake (TTL)", "none")
    private val strategyValues = arrayOf("tlsrec", "split", "fake", "none")

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        loadSettings()
        handler.post(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "dpibypass"
            textSize = 24f
        })
        root.addView(TextView(this).apply {
            text = "Uygulama bazli DPI bypass - yerel VPN, proxy yok, hiz kisiti yok"
            textSize = 13f
            setPadding(0, dp(2), 0, dp(12))
        })

        statusView = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(statusView)

        toggleBtn = Button(this).apply {
            text = "Baslat"
            setOnClickListener { onToggle() }
        }
        root.addView(toggleBtn)

        root.addView(sectionTitle("Strateji"))
        strategySpinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, strategies
            )
        }
        root.addView(strategySpinner)

        root.addView(sectionTitle("Fake TTL (1-64)"))
        ttlEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("8")
        }
        root.addView(ttlEdit)

        dohCheck = CheckBox(this).apply { text = "DNS-over-HTTPS kullan (engelli alan adlari)" }
        root.addView(dohCheck)

        root.addView(sectionTitle("Tunellenecek uygulamalar"))
        root.addView(TextView(this).apply {
            text = "Yalnizca isaretli uygulamalarin trafigi bypass edilir. Diger uygulamalar etkilenmez."
            textSize = 12f
        })
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = try {
            pm.queryIntentActivities(launcher, 0)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .filter { it.packageName != packageName }
                .distinctBy { it.packageName }
                .sortedBy { it.loadLabel(pm).toString().lowercase() }
        } catch (_: Throwable) {
            emptyList()
        }
        for (info in apps) {
            val label = try {
                info.loadLabel(pm).toString()
            } catch (_: Throwable) {
                info.packageName
            }
            val cb = CheckBox(this).apply {
                text = "$label  (${info.packageName})"
                textSize = 13f
                tag = info.packageName
            }
            appChecks.add(info.packageName to cb)
            root.addView(cb)
        }

        root.addView(sectionTitle("Root modu (istege bagli)"))
        rootCheck = CheckBox(this).apply {
            text = "Root modunu kullan (VPN yuvasi kullanilmaz, iptables REDIRECT)"
        }
        root.addView(rootCheck)

        root.addView(TextView(this).apply {
            text = "Ipucu: Otomatik baslama icin Android Ayarlar > Ag ve internet > VPN > dpibypass > 'Her zaman acik VPN' secenegini acin. Sadece isaretli uygulamalar tunelden gecer."
            textSize = 12f
            setPadding(0, dp(12), 0, 0)
        })

        val scroll = ScrollView(this)
        scroll.addView(root)
        return scroll
    }

    private fun sectionTitle(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 15f
        setPadding(0, dp(16), 0, dp(4))
        gravity = Gravity.START
    }

    private fun loadSettings() {
        val sp = Prefs.sp(this)
        val idx = strategyValues.indexOf(sp.getString("strategy", "tlsrec"))
        strategySpinner.setSelection(if (idx >= 0) idx else 0)
        ttlEdit.setText(sp.getInt("fake_ttl", 8).toString())
        dohCheck.isChecked = sp.getBoolean("doh", true)
        rootCheck.isChecked = sp.getBoolean("root", false)
        val selected = Prefs.selectedPackages(this)
        for ((pkg, cb) in appChecks) {
            cb.isChecked = selected.contains(pkg)
        }
    }

    private fun saveSettings() {
        val sp = Prefs.sp(this)
        val ttl = ttlEdit.text.toString().toIntOrNull()?.coerceIn(1, 64) ?: 8
        val selected = HashSet<String>()
        for ((pkg, cb) in appChecks) {
            if (cb.isChecked) selected.add(pkg)
        }
        sp.edit()
            .putString("strategy", strategyValues[strategySpinner.selectedItemPosition.coerceIn(0, strategyValues.size - 1)])
            .putInt("fake_ttl", ttl)
            .putBoolean("doh", dohCheck.isChecked)
            .putBoolean("root", rootCheck.isChecked)
            .apply()
        Prefs.setSelectedPackages(this, selected)
    }

    private fun onToggle() {
        if (Prefs.state(this) != "off") {
            stopService(Intent(this, BypassVpnService::class.java))
            Prefs.setState(this, "off")
            refreshStatus()
            return
        }
        saveSettings()
        if (Prefs.selectedPackages(this).isEmpty() && !rootCheck.isChecked) {
            Toast.makeText(this, "En az bir uygulama secin (veya hicbirini secmeden tum trafigi tunelleyin).", Toast.LENGTH_LONG).show()
        }
        if (rootCheck.isChecked) {
            if (!RootManager.hasRoot()) {
                Toast.makeText(this, "Root erisimi yok. Root modunu kapatip VPN modunu deneyin.", Toast.LENGTH_LONG).show()
                return
            }
            startServiceAction(BypassVpnService.ACTION_START_ROOT)
            return
        }
        val prep = VpnService.prepare(this)
        if (prep != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(prep, REQ_VPN)
        } else {
            startServiceAction(BypassVpnService.ACTION_START_VPN)
        }
    }

    private fun startServiceAction(action: String) {
        val intent = Intent(this, BypassVpnService::class.java).setAction(action)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) {
            startServiceAction(BypassVpnService.ACTION_START_VPN)
        } else if (requestCode == REQ_VPN) {
            Toast.makeText(this, "VPN izni verilmedi.", Toast.LENGTH_LONG).show()
        }
    }

    private fun refreshStatus() {
        val state = Prefs.state(this)
        val err = Prefs.lastError(this)
        val stats = try {
            if (state != "off") NativeBridge.stats() else ""
        } catch (_: Throwable) {
            ""
        }
        statusView.text = when (state) {
            "vpn" -> "Durum: CALISIYOR (VPN modu)\n$stats"
            "root" -> "Durum: CALISIYOR (root modu)\n$stats"
            else -> "Durum: KAPALI" + if (err.isNotEmpty()) "\nSon hata: $err" else ""
        }
        toggleBtn.text = if (state == "off") "Baslat" else "Durdur"
    }

    companion object {
        private const val REQ_VPN = 100
    }
}
