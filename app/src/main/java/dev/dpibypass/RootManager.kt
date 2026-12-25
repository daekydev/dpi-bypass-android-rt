package dev.dpibypass

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Root modu: secili uygulamalarin UID'lerine ait TCP ve UDP/53 trafigini
 * iptables REDIRECT ile yerel proxy'ye yonlendirir. VPN yuvasini kullanmaz.
 */
object RootManager {

    // `su` bir surec baslatir; sonucu kisa sure onbellekte tutarak
    // otomatik baglanma gibi sik cagrilarda surec maliyetini onler.
    @Volatile private var cachedRoot = false
    @Volatile private var cachedAt = 0L
    private const val ROOT_CACHE_MS = 30_000L

    fun hasRoot(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (cachedAt != 0L && now - cachedAt < ROOT_CACHE_MS) return cachedRoot
        val ok = try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val r = p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
            p.inputStream.close(); p.errorStream.close()
            r
        } catch (_: Throwable) {
            false
        }
        cachedRoot = ok
        cachedAt = now
        return ok
    }

    private fun uids(ctx: Context, packages: Set<String>): List<Int> {
        val pm = ctx.packageManager
        val out = ArrayList<Int>()
        for (pkg in packages) {
            try {
                out.add(pm.getApplicationInfo(pkg, 0).uid)
            } catch (_: Throwable) {
            }
        }
        return out
    }

    private fun sh(cmd: String): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val ok = p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
            p.inputStream.close(); p.errorStream.close()
            ok
        } catch (_: Throwable) {
            false
        }
    }

    fun applyRules(ctx: Context, packages: Set<String>, tcpPort: Int, dnsPort: Int): Boolean {
        var applied = false
        for (uid in uids(ctx, packages)) {
            // IPv4
            if (sh("iptables -t nat -A OUTPUT -m owner --uid-owner $uid -p tcp -j REDIRECT --to-ports $tcpPort")) applied = true
            sh("iptables -t nat -A OUTPUT -m owner --uid-owner $uid -p udp --dport 53 -j REDIRECT --to-ports $dnsPort")
            // IPv6 (varsa)
            sh("ip6tables -t nat -A OUTPUT -m owner --uid-owner $uid -p tcp -j REDIRECT --to-ports $tcpPort")
            sh("ip6tables -t nat -A OUTPUT -m owner --uid-owner $uid -p udp --dport 53 -j REDIRECT --to-ports $dnsPort")
        }
        return applied
    }

    fun removeRules(ctx: Context, packages: Set<String>, tcpPort: Int, dnsPort: Int) {
        for (uid in uids(ctx, packages)) {
            sh("iptables -t nat -D OUTPUT -m owner --uid-owner $uid -p tcp -j REDIRECT --to-ports $tcpPort")
            sh("iptables -t nat -D OUTPUT -m owner --uid-owner $uid -p udp --dport 53 -j REDIRECT --to-ports $dnsPort")
            sh("ip6tables -t nat -D OUTPUT -m owner --uid-owner $uid -p tcp -j REDIRECT --to-ports $tcpPort")
            sh("ip6tables -t nat -D OUTPUT -m owner --uid-owner $uid -p udp --dport 53 -j REDIRECT --to-ports $dnsPort")
        }
    }
}
