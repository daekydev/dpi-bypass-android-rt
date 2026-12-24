package dev.dpibypass

import android.content.Context
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject

/** Rust motoruna gonderilen JSON yapilandirmayi olusturur. */
object ConfigJson {

    val DEFAULT_DOMAINS = listOf(
        "discord.com", "discord.gg", "discordapp.com", "discordapp.net", "discord.dev",
        "discord.co", "discord.new", "discord.media", "discordcdn.com", "discordstatus.com",
        "discordmerch.com", "discordactivities.com", "discordsays.com", "discord.gift",
        "discord.design", "discordpartygames.com", "dis.gd",
        "roblox.com", "rbx.com", "rbxcdn.com", "rbxfiles.com", "robloxlabs.com",
        "rbxtrk.com", "roblox.help", "roblox-ads.com", "rbxia.com"
    )

    val DEFAULT_APPS = listOf(
        "com.discord",          // Discord
        "com.roblox.client",    // Roblox
        "com.roblox.second"     // Roblox (bazi surumler)
    )

    /** Agin gercek DNS sunucusu (varsa); yoksa 1.1.1.1:53. */
    private fun fallbackDns(ctx: Context): String {
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return "1.1.1.1:53"
            val net = cm.activeNetwork ?: return "1.1.1.1:53"
            val lp = cm.getLinkProperties(net) ?: return "1.1.1.1:53"
            for (addr in lp.dnsServers) {
                val host = addr.hostAddress ?: continue
                if (!host.contains(':')) {
                    return "$host:53"
                }
            }
        } catch (_: Throwable) {
        }
        return "1.1.1.1:53"
    }

    fun build(ctx: Context): String {
        val sp = Prefs.sp(ctx)
        val root = JSONObject()
        root.put("strategy", sp.getString("strategy", "tlsrec"))
        root.put("fake_ttl", sp.getInt("fake_ttl", 8))
        root.put("fake_sni", "www.microsoft.com")
        root.put("split", "middle")
        root.put("domain_only", false)
        root.put("domains", JSONArray(DEFAULT_DOMAINS))
        root.put(
            "doh",
            JSONObject()
                .put("enabled", sp.getBoolean("doh", true))
                .put("endpoints", JSONArray(listOf("https://1.1.1.1/dns-query", "https://8.8.8.8/dns-query")))
                .put("timeout_ms", 2500)
        )
        root.put("fallback_dns", fallbackDns(ctx))
        return root.toString()
    }
}
