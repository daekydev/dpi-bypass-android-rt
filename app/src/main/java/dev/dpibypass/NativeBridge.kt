package dev.dpibypass

/** Rust kutuphanesi (libdpibypass.so) ile JNI koprusu. */
object NativeBridge {
    init {
        System.loadLibrary("dpibypass")
    }

    @JvmStatic external fun startVpn(fd: Int, configJson: String): Int
    @JvmStatic external fun startRoot(configJson: String, tcpPort: Int, dnsPort: Int): Int
    @JvmStatic external fun stop()
    @JvmStatic external fun stats(): String
    @JvmStatic external fun version(): String
    @JvmStatic external fun isRunning(): Boolean
    @JvmStatic external fun idleSeconds(): Long
}
