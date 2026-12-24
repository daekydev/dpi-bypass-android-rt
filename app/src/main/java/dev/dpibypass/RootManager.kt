package dev.dpibypass

import android.content.Context
import java.util.concurrent.TimeUnit

/**
 * Root modu: secili uygulamalarin UID'lerine ait TCP ve UDP/53 trafigini
 * iptables REDIRECT ile yerel proxy'ye yonlendirir. VPN yuvasini kullanmaz.
 */
object RootManager {

    fun hasRoot(): Boolean {
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val ok = p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
            p.inputStream.close(); p.errorStream.close()
            ok
        } catch (_: Throwable) {
            false
        }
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
