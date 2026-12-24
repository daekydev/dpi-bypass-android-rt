package dev.dpibypass

import android.content.Context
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
                .put("timeout_ms", 4000)
        )
        root.put("fallback_dns", "1.1.1.1:53")
        return root.toString()
    }
}
