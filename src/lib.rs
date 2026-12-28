//! dpibypass core for Android.
//!
//! Layering:
//!   Android apps -> VpnService TUN -> `tun::TunDevice` -> `ipstack` (userspace
//!   TCP/IP) -> `engine` (one upstream socket per flow, first payload desynced
//!   by `desync`) -> internet.
//!
//! All TCP/UDP desync happens on ordinary upstream sockets (no root needed):
//!   * `tlsrec` - split the TLS ClientHello into two valid TLS records around the SNI
//!   * `split`  - split the first write into two TCP segments
//!   * `fake`   - send a fake ClientHello with a low TTL, then let the kernel
//!                retransmit the real bytes (Linux page rewrite trick, like ByeDPI)
//!   * `none`   - no desync
//!
//! DNS queries for the configured domains are answered through DNS-over-HTTPS
//! via the `Doh` trait (implemented with Android's HTTPS stack over JNI).

pub mod config;
pub mod desync;
pub mod dns;
pub mod engine;
pub mod synth;
pub mod tls;
pub mod tun;

#[cfg(unix)]
pub mod root_proxy;

#[cfg(unix)]
pub mod jni_bridge;

/// Log a line to logcat (Android) or stderr (desktop builds/tests).
pub fn log_line(msg: &str) {
    #[cfg(target_os = "android")]
    unsafe {
        extern "C" {
            fn __android_log_write(prio: i32, tag: *const libc::c_char, text: *const libc::c_char) -> i32;
        }
        let tag = b"dpibypass\0";
        let c = std::ffi::CString::new(msg).unwrap_or_default();
        __android_log_write(4, tag.as_ptr() as *const libc::c_char, c.as_ptr());
    }
    #[cfg(not(target_os = "android"))]
    {
        eprintln!("[dpibypass] {msg}");
    }
}
