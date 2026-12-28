package dev.dpibypass

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {

    private data class AppRow(val pkg: String, val label: String)
    private class AppRowHolder(val title: TextView, val sub: TextView, val sw: Switch, val icon: ImageView)

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var statusDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var toggleBtn: TextView
    private lateinit var strategyRows: ArrayList<TextView>
    private lateinit var strategyDesc: TextView
    private lateinit var ttlEdit: EditText
    private lateinit var dohSwitch: Switch
    private lateinit var rootSwitch: Switch
    private val appRows = ArrayList<AppRow>()
    // Arama sonucuna gore gosterilen satirlar (appRows'un alt kumesi).
    private val shownRows = ArrayList<AppRow>()
    private var searchText = ""
    // Simge onbellegi sinirli tutulur; listeden cikan simgeler bellekten atilir.
    private val iconCache = LruCache<String, Drawable>(48)
    private val selectedApps = HashSet<String>()
    private var strategyIndex = 0
    private var appList: ListView? = null
    private var statusOn = false
    private var lastTitle = ""
    private var lastSub = ""
    private lateinit var dotOff: GradientDrawable
    private lateinit var dotOn: GradientDrawable
    private lateinit var btnStart: GradientDrawable
    private lateinit var btnStop: GradientDrawable

    private val strategies = arrayOf("tlsrec", "split", "fake", "none")
    private val strategyDescList = arrayOf(
        "TLS kaydını iki parçaya böler (önerilen)",
        "İlk paketi SNI'dan önce böler",
        "Sahte paket gönderir, TTL değerini kullanır",
        "Bölme yapmaz, yalnızca DNS ve yönlendirme"
    )

    private val accent = Color.parseColor("#8B5CF6")
    private val ink = Color.parseColor("#0B0810")
    private val surface = Color.parseColor("#171122")
    private val surface2 = Color.parseColor("#0E0A16")
    private val border = Color.parseColor("#2C2240")
    private val textMain = Color.parseColor("#F5F2FA")
    private val textMuted = Color.parseColor("#9A8FB5")
    private val danger = Color.parseColor("#FB7185")

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            window.statusBarColor = ink
            window.navigationBarColor = ink
            window.setBackgroundDrawable(ColorDrawable(ink))
            // koyu arka planda acik renkli sistem ikonlari
            if (Build.VERSION.SDK_INT >= 30) {
                window.insetsController?.setSystemBarsAppearance(
                    0,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = 0
            }
        } catch (_: Throwable) {
        }
        dotOff = rounded(textMuted, 5)
        dotOn = rounded(accent, 5)
        btnStart = rounded(accent, 15)
        btnStop = rounded(surface2, 15, danger)
        setContentView(buildUi())
        loadSettings()
        requestNotificationPermission()
    }

    override fun onResume() {
        super.onResume()
        // Durum yenileme yalnizca ekran gorunurken calisir.
        handler.removeCallbacks(ticker)
        ticker.run()
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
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

    private fun textView(t: String, size: Float, color: Int, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
            includeFontPadding = false
        }
    }

    private fun panel(): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(surface, 22, border)
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        c.layoutParams = lp
        return c
    }

    private fun sectionLabel(t: String): TextView {
        return textView(t, 11.5f, textMuted, bold = true).apply {
            letterSpacing = 0.16f
            setPadding(dp(4), dp(22), dp(4), dp(8))
        }
    }

    private fun divider(): View {
        return View(this).apply {
            setBackgroundColor(border)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }
    }

    private fun tintedSwitch(): Switch {
        return Switch(this).apply {
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.WHITE, textMuted)
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, border)
            )
        }
    }

    private fun switchRow(title: String, subtitle: String, sw: Switch): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                addView(textView(title, 14.5f, textMain))
                addView(textView(subtitle, 12f, textMuted).apply {
                    setPadding(0, dp(3), 0, 0)
                })
            })
            addView(sw)
        }
    }

    // -------------------------------------------------------------------- UI

    private fun buildUi(): View {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
            setPadding(dp(18), dp(36), dp(18), dp(36))
        }

        // Ust baslik
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.ic_logo)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(12) }
            adjustViewBounds = true
        }
        headerRow.addView(logo)
        headerRow.addView(textView("Geçit", 31f, textMain, bold = true).apply {
            letterSpacing = -0.02f
        })
        page.addView(headerRow)
        page.addView(textView("Uygulama bazlı DPI bypass · hız limiti yok", 13f, textMuted).apply {
            setPadding(dp(4), 0, dp(4), dp(20))
        })

        // Durum paneli
        val statusCard = panel()
        val statusTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(8) }
            background = dotOff
        }
        statusTop.addView(statusDot)
        statusTop.addView(textView("DURUM", 11.5f, textMuted, bold = true).apply { letterSpacing = 0.16f })
        statusCard.addView(statusTop)
        statusTitle = textView("Kapalı", 28f, textMain, bold = true).apply {
            letterSpacing = -0.02f
            setPadding(0, dp(12), 0, 0)
        }
        statusCard.addView(statusTitle)
        statusSub = textView("Bağlantı yok", 13f, textMuted).apply {
            setPadding(0, dp(6), 0, dp(18))
        }
        statusCard.addView(statusSub)
        toggleBtn = textView("Başlat", 16f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = btnStart
            setPadding(dp(18), dp(15), dp(18), dp(15))
            isClickable = true
            isFocusable = true
            setOnClickListener { onToggle() }
        }
        statusCard.addView(toggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(statusCard)

        // Baglanti ayarlari
        page.addView(sectionLabel("BAĞLANTI"))
        val netCard = panel()
        netCard.addView(textView("Strateji", 14.5f, textMain))
        val seg = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = rounded(surface2, 14, border)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        strategyRows = ArrayList()
        for (i in strategies.indices) {
            val item = textView(strategies[i], 13f, textMuted).apply {
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(10), dp(4), dp(10))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = if (i < strategies.size - 1) dp(2) else 0
                }
                setOnClickListener { selectStrategy(i) }
            }
            strategyRows.add(item)
            seg.addView(item)
        }
        netCard.addView(seg)
        strategyDesc = textView(strategyDescList[0], 12f, textMuted).apply {
            setPadding(dp(2), dp(8), 0, 0)
        }
        netCard.addView(strategyDesc)
        netCard.addView(divider())
        netCard.addView(textView("Fake TTL (1–64)", 14.5f, textMain))
        ttlEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("8")
            setTextColor(textMain)
            textSize = 14.5f
            background = rounded(surface2, 12, border)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
            includeFontPadding = false
        }
        netCard.addView(ttlEdit)
        netCard.addView(divider())
        dohSwitch = tintedSwitch()
        netCard.addView(switchRow("DNS-over-HTTPS", "Engelli alan adlarını şifreli çöz", dohSwitch))
        page.addView(netCard)

        // Uygulamalar
        page.addView(sectionLabel("UYGULAMALAR"))
        val appCard = panel()
        appCard.addView(textView("Tünellenecek uygulamalar", 14.5f, textMain))
        appCard.addView(textView("Yalnızca açık olan uygulamaların trafiği tunelden geçer. Hiçbiri seçilmezse tüm trafik geçer.", 12f, textMuted).apply {
            setPadding(0, dp(4), 0, dp(4))
        })
        val search = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "Uygulama ara"
            setHintTextColor(textMuted)
            setTextColor(textMain)
            textSize = 14f
            setSingleLine(true)
            background = rounded(surface2, 12, border)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
            includeFontPadding = false
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchText = s?.toString()?.trim()?.lowercase() ?: ""
                    applyFilter()
                }
            })
        }
        appCard.addView(search)
        val pm = packageManager
        val launcher = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = try {
            pm.queryIntentActivities(launcher, 0)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .filter { it.packageName != packageName }
                .distinctBy { it.packageName }
                .map { info ->
                    val label = try {
                        info.loadLabel(pm).toString()
                    } catch (_: Throwable) {
                        info.packageName
                    }
                    AppRow(info.packageName, label)
                }
                .sortedBy { it.label.lowercase() }
        } catch (_: Throwable) {
            emptyList()
        }
        appRows.addAll(found)
        selectedApps.addAll(Prefs.selectedPackages(this))
        applyFilter()

        // ListView gorunur satirlari geri donusturur; yuzlerce uygulama icin
        // her satira ayri gorunum olusturulmaz (RAM tasarrufu). Liste sabit
        // yuksekliktedir ve kendi icinde kayar; sayfa asagi uzamaz.
        val list = ListView(this).apply {
            adapter = AppAdapter()
            divider = ColorDrawable(border)
            dividerHeight = dp(1)
            setPadding(0, dp(4), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360)).apply {
                topMargin = dp(6)
            }
        }
        appList = list
        appCard.addView(list)
        appCard.addView(divider())
        appCard.addView(textView("Otomatik bağlanma", 14.5f, textMain))
        appCard.addView(textView(
            "Arka planda sürekli çalışan servis yoktur. Seçili uygulamalar için ana ekrana kısayol ekleyin: kısayola dokununca Geçit önce bağlanır, sonra uygulama açılır. Uygulamayı kapatınca bağlantı 1,5 dakika içinde kendiliğinden kapanır.",
            12f, textMuted
        ).apply {
            setPadding(0, dp(4), 0, dp(10))
        })
        val pinBtn = textView("Ana ekrana kısayol ekle", 14f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(accent, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            isClickable = true
            isFocusable = true
            setOnClickListener { showShortcutDialog() }
        }
        appCard.addView(pinBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        page.addView(appCard)

        // Gelismis
        page.addView(sectionLabel("GELİŞMİŞ"))
        val advCard = panel()
        rootSwitch = tintedSwitch()
        advCard.addView(switchRow("Root modu", "VPN yuvası kullanılmaz; iptables yönlendirmesi gerekir (root gerekir)", rootSwitch))
        page.addView(advCard)

        // Alt bilgi
        page.addView(textView(
            "Her zaman açık VPN: Android Ayarlar > Ağ ve internet > VPN > Geçit > \"Her zaman açık VPN\" seçeneğini açarsanız bağlantı sürekli açık kalır; bu durumda kısayol gerekmez.",
            12f, textMuted
        ).apply {
            setPadding(dp(4), dp(18), dp(4), 0)
        })

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(ink)
        scroll.isFillViewport = true
        scroll.addView(page)
        return scroll
    }

    private inner class AppAdapter : BaseAdapter() {
        override fun getCount(): Int = shownRows.size
        override fun getItem(position: Int): Any = shownRows[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val holder: AppRowHolder
            if (convertView == null) {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                }
                val icon = ImageView(this@MainActivity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(12) }
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val title = textView("", 14.5f, textMain)
                val sub = textView("", 12f, textMuted).apply {
                    setPadding(0, dp(3), 0, 0)
                }
                val texts = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(title)
                    addView(sub)
                }
                val sw = tintedSwitch()
                row.addView(icon)
                row.addView(texts)
                row.addView(sw)
                holder = AppRowHolder(title, sub, sw, icon)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as AppRowHolder
            }
            val item = shownRows[position]
            holder.title.text = item.label
            holder.sub.text = item.pkg
            holder.icon.setImageDrawable(iconFor(item.pkg))
            holder.sw.setOnCheckedChangeListener(null)
            holder.sw.isChecked = selectedApps.contains(item.pkg)
            holder.sw.setOnCheckedChangeListener { _, checked ->
                if (checked) selectedApps.add(item.pkg) else selectedApps.remove(item.pkg)
                Prefs.setSelectedPackages(this@MainActivity, HashSet(selectedApps))
            }
            return row
        }
    }

    /** Simgeyi onbekten alir; yoksa yukleyip onbellege ekler. */
    private fun iconFor(pkg: String): Drawable? {
        iconCache.get(pkg)?.let { return it }
        val d = try {
            packageManager.getApplicationIcon(pkg)
        } catch (_: Throwable) {
            null
        }
        if (d != null) iconCache.put(pkg, d)
        return d
    }

    /** Arama metnine gore gosterilecek uygulamalari suzer. */
    private fun applyFilter() {
        shownRows.clear()
        if (searchText.isEmpty()) {
            shownRows.addAll(appRows)
        } else {
            for (r in appRows) {
                if (r.label.lowercase().contains(searchText) || r.pkg.lowercase().contains(searchText)) {
                    shownRows.add(r)
                }
            }
        }
        appList?.let {
            (it.adapter as? BaseAdapter)?.notifyDataSetChanged()
            it.setSelection(0)
        }
    }

    // -------------------------------------------------------------- kisayollar

    private fun showShortcutDialog() {
        val items = appRows.filter { selectedApps.contains(it.pkg) }
        if (items.isEmpty()) {
            Toast.makeText(this, "Önce kısayol eklenecek uygulamayı seçin.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = items.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Ana ekrana kısayol ekle")
            .setItems(labels) { _, which -> addShortcut(items[which].pkg) }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun addShortcut(pkg: String) {
        if (Build.VERSION.SDK_INT < 26) {
            Toast.makeText(this, "Bu Android sürümü kısayol eklemeyi desteklemiyor.", Toast.LENGTH_LONG).show()
            return
        }
        val app = appRows.firstOrNull { it.pkg == pkg } ?: return
        val sm = getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) {
            Toast.makeText(this, "Ana ekranınız kısayol eklemeyi desteklemiyor.", Toast.LENGTH_LONG).show()
            return
        }
        // Kısayol isteği sistem başlatıcısına gider. Bazı cihazlarda bu çağrı
        // ana iş parçacığını bekletip "yanıt vermiyor" hatasına yol açar;
        // bu yüzden arka planda yapılır. Simge hedef uygulamanın kendi
        // simgesidir. Başka paketin kaynak kimliğine bağlı simge bazı
        // başlatıcılarda yüklenemediği için simge bit haritasına çizilir.
        val appContext = applicationContext
        val label = app.label
        Thread {
            var ok = false
            try {
                val icon = appIcon(pkg)?.let { bmp ->
                    // Uyarlanabilir bit haritasi: başlatıcı simgeyi beyaz zemin
                    // eklemeden tam boyutta kendi maskesiyle gösterir.
                    if (Build.VERSION.SDK_INT >= 26) Icon.createWithAdaptiveBitmap(bmp)
                    else Icon.createWithBitmap(bmp)
                } ?: Icon.createWithResource(appContext, R.mipmap.ic_launcher)
                val info = ShortcutInfo.Builder(appContext, "launch:$pkg")
                    .setShortLabel(label)
                    .setLongLabel("$label (Geçit ile aç)")
                    .setIcon(icon)
                    .setIntent(LaunchActivity.intentFor(appContext, pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    .build()
                val mgr = appContext.getSystemService(ShortcutManager::class.java)
                ok = mgr != null && mgr.requestPinShortcut(info, null)
            } catch (_: Throwable) {
                ok = false
            }
            val msg = if (ok) {
                "Ana ekrandaki onay penceresinde \"Ekle\"ye dokunun."
            } else {
                "Kısayol eklenemedi. Ana ekranınız kısayol eklemeyi desteklemiyor olabilir."
            }
            handler.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }

    /**
     * Hedef uygulamanın simgesini 192x192 bit haritasına çizer.
     * Uyarlanabilir simgelerde arka ve ön katman maskesiz çizilir; başlatıcı
     * bu kare simgeyi kendi biçimine göre maskeler. Simge alınamazsa null.
     */
    private fun appIcon(pkg: String): Bitmap? {
        val size = 192
        return try {
            val d = packageManager.getApplicationIcon(pkg)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            if (Build.VERSION.SDK_INT >= 26 && d is AdaptiveIconDrawable) {
                val bg = d.background
                val fg = d.foreground
                if (bg != null || fg != null) {
                    bg?.let {
                        it.setBounds(0, 0, size, size)
                        it.draw(c)
                    }
                    fg?.let {
                        it.setBounds(0, 0, size, size)
                        it.draw(c)
                    }
                } else {
                    d.setBounds(0, 0, size, size)
                    d.draw(c)
                }
            } else {
                d.setBounds(0, 0, size, size)
                d.draw(c)
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    // --------------------------------------------------------------- ayarlar

    private fun selectStrategy(index: Int) {
        strategyIndex = index
        applyStrategyUi()
    }

    private fun applyStrategyUi() {
        for (i in strategyRows.indices) {
            val row = strategyRows[i]
            val on = i == strategyIndex
            row.background = if (on) rounded(accent, 10) else null
            row.setTextColor(if (on) Color.WHITE else textMuted)
            row.typeface = Typeface.create("sans-serif", if (on) Typeface.BOLD else Typeface.NORMAL)
        }
        strategyDesc.text = strategyDescList[strategyIndex.coerceIn(0, strategyDescList.size - 1)]
    }

    private fun loadSettings() {
        val sp = Prefs.sp(this)
        val saved = sp.getString("strategy", "tlsrec")
        strategyIndex = strategies.indexOf(saved).let { if (it >= 0) it else 0 }
        applyStrategyUi()
        ttlEdit.setText(sp.getInt("fake_ttl", 8).toString())
        dohSwitch.isChecked = sp.getBoolean("doh", true)
        rootSwitch.isChecked = sp.getBoolean("root", false)
    }

    private fun saveSettings() {
        val sp = Prefs.sp(this)
        val ttl = ttlEdit.text.toString().toIntOrNull()?.coerceIn(1, 64) ?: 8
        sp.edit()
            .putString("strategy", strategies[strategyIndex.coerceIn(0, strategies.size - 1)])
            .putInt("fake_ttl", ttl)
            .putBoolean("doh", dohSwitch.isChecked)
            .putBoolean("root", rootSwitch.isChecked)
            .apply()
        Prefs.setSelectedPackages(this, HashSet(selectedApps))
    }

    private fun onToggle() {
        if (Prefs.state(this) != "off") {
            // Deliver STOP to the running service so it tears down at once.
            // stopService() is the fallback if the service is not running.
            try {
                startService(Intent(this, BypassVpnService::class.java).setAction(BypassVpnService.ACTION_STOP))
            } catch (_: Throwable) {
                stopService(Intent(this, BypassVpnService::class.java))
            }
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
        val intent = Intent(this, BypassVpnService::class.java)
            .setAction(action)
            .putExtra(BypassVpnService.EXTRA_AUTO_STOP, false)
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
        // Gorseller ve yazi stilleri onbellekten gelir; her saniye yeniden
        // olusturulmaz. Degismeyen metinler de yeniden yazilmaz.
        if (on != statusOn) {
            statusOn = on
            statusDot.background = if (on) dotOn else dotOff
            toggleBtn.background = if (on) btnStop else btnStart
            toggleBtn.setTextColor(if (on) danger else Color.WHITE)
            toggleBtn.text = if (on) "Durdur" else "Başlat"
        }
        val title: String
        val sub: String
        if (!on) {
            title = "Kapalı"
            sub = when {
                err.isNotEmpty() -> "Son hata: $err"
                else -> "Başlatmak için dokunun"
            }
        } else {
            title = "Bağlı"
            var s = if (state == "root") "Root modu" else "VPN modu"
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
                    s += " · $flows bağlantı · $des DPI"
                    if (dns > 0) s += " · $dns DNS"
                } catch (_: Throwable) {
                }
            }
            sub = s
        }
        if (title != lastTitle) {
            statusTitle.text = title
            lastTitle = title
        }
        if (sub != lastSub) {
            statusSub.text = sub
            lastSub = sub
        }
    }

    companion object {
        private const val REQ_VPN = 100
        private const val REQ_NOTIF = 101
    }
}
