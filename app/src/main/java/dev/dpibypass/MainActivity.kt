package dev.dpibypass

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var toggleBtn: Button
    private lateinit var strategySpinner: Spinner
    private lateinit var ttlEdit: EditText
    private lateinit var dohSwitch: Switch
    private lateinit var rootSwitch: Switch
    private val appSwitches = ArrayList<Pair<String, Switch>>()

    private val strategies = arrayOf("tlsrec (önerilen)", "split", "fake (TTL)", "none")
    private val strategyValues = arrayOf("tlsrec", "split", "fake", "none")

    private val accent = Color.parseColor("#5865F2")
    private val accent2 = Color.parseColor("#7C5CFF")
    private val okGreen = Color.parseColor("#22C55E")
    private val dangerRed = Color.parseColor("#EF4444")
    private val textDark = Color.parseColor("#111827")
    private val textGray = Color.parseColor("#6B7280")
    private val cardBg = Color.parseColor("#FFFFFF")
    private val pageBg = Color.parseColor("#F1F3F8")
    private val fieldBg = Color.parseColor("#EEF0F6")

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.statusBarColor = accent
        } catch (_: Throwable) {
        }
        setContentView(buildUi())
        loadSettings()
        requestNotificationPermission()
        handler.post(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        super.onDestroy()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_NOTIF)
            }
        }
    }

    // ------------------------------------------------------------ yardimcilar

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }
    }

    private fun gradient(): GradientDrawable {
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(accent, accent2)).apply {
            cornerRadius = 0f
        }
    }

    private fun textView(t: String, size: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }
    }

    private fun card(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(cardBg, 18)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            elevation = dp(2).toFloat()
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14)
        c.layoutParams = lp
        return c
    }

    private fun cardTitle(t: String): TextView {
        return textView(t, 15f, textDark, bold = true).apply {
            setPadding(0, 0, 0, dp(10))
        }
    }

    private fun fieldLabel(t: String): TextView {
        return textView(t, 12f, textGray).apply {
            setPadding(dp(2), dp(8), 0, dp(4))
        }
    }

    private fun switchRow(title: String, subtitle: String, sw: Switch): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(textView(title, 14f, textDark))
                addView(textView(subtitle, 12f, textGray))
            })
            addView(sw)
        }
    }

    // -------------------------------------------------------------------- UI

    private fun buildUi(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
        }

        // Ust baslik
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = gradient()
            setPadding(dp(20), dp(28), dp(20), dp(24))
        }
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val logo = android.widget.ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(12) }
            adjustViewBounds = true
        }
        headerRow.addView(logo)
        val headerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerCol.addView(textView("Geçit", 28f, Color.WHITE, bold = true))
        headerCol.addView(textView("Uygulama bazlı DPI bypass · hız limiti yok", 13f, Color.parseColor("#E5E7FF")).apply {
            setPadding(0, dp(2), 0, 0)
        })
        headerRow.addView(headerCol)
        header.addView(headerRow)
        page.addView(header)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(28))
        }

        // Durum karti
        val statusCard = card().apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = (-dp(14)).toInt() } }
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(12) }
            background = rounded(textGray, 6)
        }
        statusRow.addView(statusDot)
        val statusCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTitle = textView("Kapalı", 16f, textDark, bold = true)
        statusSub = textView("Bağlantı yok", 12f, textGray)
        statusCol.addView(statusTitle)
        statusCol.addView(statusSub)
        statusRow.addView(statusCol)
        toggleBtn = Button(this).apply {
            text = "Başlat"
            textSize = 14f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(accent, 12)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            minWidth = 0
            minimumWidth = 0
            stateListAnimator = null
            setOnClickListener { onToggle() }
        }
        statusRow.addView(toggleBtn)
        statusCard.addView(statusRow)
        content.addView(statusCard)

        // Baglanti ayarlari
        val netCard = card()
        netCard.addView(cardTitle("Bağlantı ayarları"))
        netCard.addView(fieldLabel("Strateji"))
        strategySpinner = Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@MainActivity, android.R.layout.simple_spinner_dropdown_item, strategies
            )
        }
        netCard.addView(strategySpinner)
        netCard.addView(fieldLabel("Fake TTL (değer 1–64)"))
        ttlEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("8")
            setTextColor(textDark)
            background = rounded(fieldBg, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        netCard.addView(ttlEdit)
        dohSwitch = Switch(this)
        netCard.addView(switchRow("DNS-over-HTTPS", "Engelli alan adlarını şifreli çöz", dohSwitch))
        content.addView(netCard)

        // Uygulamalar
        val appCard = card()
        appCard.addView(cardTitle("Tünellenecek uygulamalar"))
        appCard.addView(textView("Yalnızca açık olan uygulamaların trafiği tunelden geçer. Hiçbiri seçilmezse tüm trafik geçer.", 12f, textGray).apply {
            setPadding(0, 0, 0, dp(6))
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
            val sw = Switch(this)
            appSwitches.add(info.packageName to sw)
            appCard.addView(switchRow(label, info.packageName, sw))
        }
        content.addView(appCard)

        // Gelismis
        val advCard = card()
        advCard.addView(cardTitle("Gelişmiş"))
        rootSwitch = Switch(this)
        advCard.addView(switchRow("Root modu", "VPN yuvası kullanılmaz; iptables yönlendirmesi gerekir (root gerekir)", rootSwitch))
        content.addView(advCard)

        // Alt bilgi
        content.addView(textView(
            "Otomatik başlama: Android Ayarlar > Ağ ve internet > VPN > Geçit > \"Her zaman açık VPN\" seçeneğini açın.",
            12f, textGray
        ).apply {
            setPadding(dp(4), dp(14), dp(4), 0)
        })

        page.addView(content)
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(pageBg)
        scroll.addView(page)
        return scroll
    }

    // --------------------------------------------------------------- ayarlar

    private fun loadSettings() {
        val sp = Prefs.sp(this)
        val idx = strategyValues.indexOf(sp.getString("strategy", "tlsrec"))
        strategySpinner.setSelection(if (idx >= 0) idx else 0)
        ttlEdit.setText(sp.getInt("fake_ttl", 8).toString())
        dohSwitch.isChecked = sp.getBoolean("doh", true)
        rootSwitch.isChecked = sp.getBoolean("root", false)
        val selected = Prefs.selectedPackages(this)
        for ((pkg, sw) in appSwitches) {
            sw.isChecked = selected.contains(pkg)
        }
    }

    private fun saveSettings() {
        val sp = Prefs.sp(this)
        val ttl = ttlEdit.text.toString().toIntOrNull()?.coerceIn(1, 64) ?: 8
        val selected = HashSet<String>()
        for ((pkg, sw) in appSwitches) {
            if (sw.isChecked) selected.add(pkg)
        }
        sp.edit()
            .putString("strategy", strategyValues[strategySpinner.selectedItemPosition.coerceIn(0, strategyValues.size - 1)])
            .putInt("fake_ttl", ttl)
            .putBoolean("doh", dohSwitch.isChecked)
            .putBoolean("root", rootSwitch.isChecked)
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
        if (rootSwitch.isChecked) {
            if (!RootManager.hasRoot()) {
                Toast.makeText(this, "Root erişimi yok. Root modunu kapatıp VPN modunu deneyin.", Toast.LENGTH_LONG).show()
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

    // ----------------------------------------------------------------- durum

    private fun refreshStatus() {
        val state = Prefs.state(this)
        val err = Prefs.lastError(this)
        val on = state != "off"
        statusDot.background = rounded(if (on) okGreen else textGray, 6)
        if (!on) {
            statusTitle.text = "Kapalı"
            statusSub.text = if (err.isNotEmpty()) "Son hata: $err" else "Başlatmak için dokunun"
        } else {
            statusTitle.text = "Bağlı"
            var sub = if (state == "root") "Root modu" else "VPN modu"
            val stats = try {
                NativeBridge.stats()
            } catch (_: Throwable) {
                ""
            }
            if (stats.isNotEmpty()) {
                try {
                    val j = JSONObject(stats)
                    val flows = j.optLong("tcp_flows") + j.optLong("udp_flows")
                    val des = j.optLong("desynced")
                    val dns = j.optLong("dns_doh") + j.optLong("dns_cache")
                    sub += " · $flows bağlantı · $des DPI"
                    if (dns > 0) sub += " · $dns DNS"
                } catch (_: Throwable) {
                }
            }
            statusSub.text = sub
        }
        toggleBtn.text = if (on) "Durdur" else "Başlat"
        toggleBtn.background = rounded(if (on) dangerRed else accent, 12)
    }

    companion object {
        private const val REQ_VPN = 100
        private const val REQ_NOTIF = 101
    }
}
