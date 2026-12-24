package dev.dpibypass

import java.net.HttpURLConnection
import java.net.URL

/**
 * Rust DNS motoru engelli alan adlarini cozerken bu metodu cagirir.
 * Android'in kendi HTTPS yigini kullanilir (sertifika dogrulamasi sistemde).
 */
object DohBridge {
    @JvmStatic
    fun post(url: String, query: ByteArray): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3000
                readTimeout = 4000
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/dns-message")
                setRequestProperty("Accept", "application/dns-message")
                setFixedLengthStreamingMode(query.size)
            }
            conn.outputStream.use { it.write(query) }
            if (conn.responseCode != 200) return null
            conn.inputStream.use { it.readBytes() }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
