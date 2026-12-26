//! JNI bridge for the Android app (package `dev.dpibypass`).
//!
//! Kotlin side (`NativeBridge.kt`):
//!   @JvmStatic external fun startVpn(fd: Int, configJson: String): Int
//!   @JvmStatic external fun startRoot(configJson: String, tcpPort: Int, dnsPort: Int): Int
//!   @JvmStatic external fun stop()
//!   @JvmStatic external fun stats(): String
//!   @JvmStatic external fun version(): String
//!
//! DoH callback (`DohBridge.kt`):
//!   @JvmStatic fun post(url: String, query: ByteArray): ByteArray?

use crate::config::Config;
use crate::engine::{Doh, Shared, Stats};
use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JStaticMethodID, JString, JValue};
use jni::signature::ReturnType;
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::{JNIEnv, JavaVM};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

struct Running {
    stop: tokio::sync::watch::Sender<bool>,
    thread: std::thread::JoinHandle<()>,
    stats: Arc<Stats>,
    /// False once the engine thread has exited (TUN closed, error, ...).
    alive: Arc<AtomicBool>,
}

fn slot() -> &'static Mutex<Option<Running>> {
    static SLOT: OnceLock<Mutex<Option<Running>>> = OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(None))
}

fn lock_slot() -> std::sync::MutexGuard<'static, Option<Running>> {
    slot().lock().unwrap_or_else(|p| p.into_inner())
}

/// Upper bound for how long `stop` waits for the engine thread. The engine
/// leaves its main loop as soon as the stop signal arrives, so this is only
/// reached when a blocking helper task is still busy.
const STOP_JOIN_TIMEOUT: Duration = Duration::from_millis(1500);

fn stop_engine() {
    let running = lock_slot().take();
    if let Some(r) = running {
        let _ = r.stop.send(true);
        // Join on a helper thread so a stuck blocking call (for example an
        // in-flight DoH HTTP request) can never block the Java caller that
        // stops the VPN / tears down the TUN interface.
        let (done_tx, done_rx) = std::sync::mpsc::channel::<()>();
        std::thread::Builder::new()
            .name("dpibypass-join".to_string())
            .spawn(move || {
                let _ = r.thread.join();
                let _ = done_tx.send(());
            })
            .ok();
        if done_rx.recv_timeout(STOP_JOIN_TIMEOUT).is_err() {
            crate::log_line("motor kapanisi zaman asimina ugradi; is parcacigi ayrildi");
        }
    }
}

/// Calls `DohBridge.post` from Rust worker threads.
///
/// The class reference and method ID are resolved once on the Java thread
/// that starts the engine. `FindClass` from a native thread attached with
/// `AttachCurrentThread` uses the boot class loader on Android and cannot see
/// app classes; the failed lookup leaves a pending Java exception that makes
/// ART abort the process on the next JNI call. Every JNI error is cleared so
/// no pending exception can cross a thread detach.
struct JniDoh {
    vm: JavaVM,
    endpoints: Vec<String>,
    class: GlobalRef,
    method: JStaticMethodID,
}

impl Doh for JniDoh {
    fn resolve(&self, query: &[u8]) -> Result<Vec<u8>, String> {
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|e| format!("jni attach: {e}"))?;
        let mut last = String::from("doh: cevap alinamadi");
        for ep in &self.endpoints {
            let url: JString = match env.new_string(ep) {
                Ok(s) => s,
                Err(e) => {
                    let _ = env.exception_clear();
                    last = format!("new_string: {e}");
                    continue;
                }
            };
            let arr: JByteArray = match env.byte_array_from_slice(query) {
                Ok(a) => a,
                Err(e) => {
                    let _ = env.exception_clear();
                    last = format!("byte_array: {e}");
                    continue;
                }
            };
            let url_obj: JObject = JObject::from(url);
            let arr_obj: JObject = JObject::from(arr);
            let args = [
                JValue::Object(&url_obj).as_jni(),
                JValue::Object(&arr_obj).as_jni(),
            ];
            // SAFETY: `class` holds a global reference to DohBridge and
            // `method` was resolved from that same class for the exact
            // signature "(Ljava/lang/String;[B)[B"; arg types match it.
            let res = unsafe {
                env.call_static_method_unchecked(
                    &self.class,
                    self.method,
                    ReturnType::Array,
                    &args,
                )
            };
            match res {
                Ok(v) => {
                    match v.l() {
                        Ok(obj) if !obj.is_null() => {
                            let jarr = JByteArray::from(obj);
                            match env.convert_byte_array(&jarr) {
                                Ok(bytes) if bytes.len() >= 12 => return Ok(bytes),
                                Ok(_) => last = format!("{ep}: yanit cok kisa"),
                                Err(e) => {
                                    let _ = env.exception_clear();
                                    last = format!("{ep}: {e}");
                                }
                            }
                        }
                        Ok(_) => last = format!("{ep}: bos yanit"),
                        Err(e) => {
                            let _ = env.exception_clear();
                            last = format!("{ep}: {e}");
                        }
                    }
                }
                Err(e) => {
                    let _ = env.exception_clear();
                    last = format!("{ep}: {e}");
                }
            }
        }
        let _ = env.exception_clear();
        Err(last)
    }
}

fn spawn_engine<F, Fut>(env: &mut JNIEnv, cfg_json: String, make: F) -> jint
where
    F: FnOnce(Arc<Shared>, tokio::sync::watch::Receiver<bool>) -> Fut + Send + 'static,
    Fut: std::future::Future<Output = anyhow::Result<()>> + Send + 'static,
{
    stop_engine();
    let cfg = match Config::from_json(&cfg_json) {
        Ok(c) => c,
        Err(e) => {
            crate::log_line(&format!("config hatasi: {e}"));
            return -1;
        }
    };
    let vm = match env.get_java_vm() {
        Ok(v) => v,
        Err(e) => {
            crate::log_line(&format!("JavaVM alinamadi: {e}"));
            return -2;
        }
    };
    let doh: Option<Arc<dyn Doh>> = if cfg.doh.enabled {
        let class = match env.find_class("dev/dpibypass/DohBridge") {
            Ok(c) => c,
            Err(e) => {
                let _ = env.exception_clear();
                crate::log_line(&format!("DohBridge sinifi bulunamadi: {e}"));
                return -5;
            }
        };
        let class_ref = match env.new_global_ref(&class) {
            Ok(g) => g,
            Err(e) => {
                let _ = env.exception_clear();
                crate::log_line(&format!("DohBridge referansi alinamadi: {e}"));
                return -5;
            }
        };
        let method = match env.get_static_method_id(&class_ref, "post", "(Ljava/lang/String;[B)[B") {
            Ok(m) => m,
            Err(e) => {
                let _ = env.exception_clear();
                crate::log_line(&format!("DohBridge.post bulunamadi: {e}"));
                return -5;
            }
        };
        Some(Arc::new(JniDoh {
            vm,
            endpoints: cfg.doh.endpoints.clone(),
            class: class_ref,
            method,
        }))
    } else {
        None
    };
    let shared = match Shared::new(cfg, doh) {
        Ok(s) => s,
        Err(e) => {
            crate::log_line(&format!("config gecersiz: {e}"));
            return -1;
        }
    };
    let stats = shared.stats.clone();
    stats.touch();
    let (tx, rx) = tokio::sync::watch::channel(false);
    let alive = Arc::new(AtomicBool::new(true));
    let alive_thread = alive.clone();
    let thread = match std::thread::Builder::new()
        .name("dpibypass".to_string())
        .spawn(move || {
            // Tek is parcacikli calisma zamani: motor agirlikli olarak G/Ç
            // bekler, ikinci bir is parcacigi ve fazladan uyandirma gerekmez.
            // Engelli cagrilar (DoH, sahte TTL) sinirli sayida yardimci
            // parcacik kullanir; boylece bos durumda CPU ve RAM dusuk kalir.
            let rt = match tokio::runtime::Builder::new_current_thread()
                .enable_all()
                .max_blocking_threads(2)
                .thread_keep_alive(Duration::from_secs(5))
                .build()
            {
                Ok(rt) => rt,
                Err(e) => {
                    crate::log_line(&format!("tokio baslatilamadi: {e}"));
                    alive_thread.store(false, Ordering::SeqCst);
                    return;
                }
            };
            rt.block_on(async move {
                if let Err(e) = make(shared, rx).await {
                    crate::log_line(&format!("motor durdu: {e}"));
                }
            });
            alive_thread.store(false, Ordering::SeqCst);
            // Do not wait for in-flight spawn_blocking tasks (DoH HTTP calls,
            // fake TTL). `Runtime::drop` waits for them without a limit, which
            // kept the engine thread alive for seconds/minutes and blocked
            // stopping the VPN and closing the TUN fd.
            rt.shutdown_timeout(Duration::from_millis(50));
        }) {
        Ok(t) => t,
        Err(e) => {
            crate::log_line(&format!("thread baslatilamadi: {e}"));
            return -3;
        }
    };
    *lock_slot() = Some(Running {
        stop: tx,
        thread,
        stats,
        alive,
    });
    0
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_startVpn(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
    cfg: JString,
) -> jint {
    let cfg_json: String = match env.get_string(&cfg) {
        Ok(s) => s.into(),
        Err(e) => {
            crate::log_line(&format!("config string okunamadi: {e}"));
            return -1;
        }
    };
    spawn_engine(&mut env, cfg_json, move |shared, rx| async move {
        crate::engine::run_vpn(fd, shared, rx).await
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_startRoot(
    mut env: JNIEnv,
    _class: JClass,
    cfg: JString,
    tcp_port: jint,
    dns_port: jint,
) -> jint {
    let cfg_json: String = match env.get_string(&cfg) {
        Ok(s) => s.into(),
        Err(e) => {
            crate::log_line(&format!("config string okunamadi: {e}"));
            return -1;
        }
    };
    if !(1..=65535).contains(&tcp_port) || !(1..=65535).contains(&dns_port) {
        return -4;
    }
    spawn_engine(&mut env, cfg_json, move |shared, rx| async move {
        crate::root_proxy::run_root_proxy(shared, tcp_port as u16, dns_port as u16, rx).await
    })
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_stop(_env: JNIEnv, _class: JClass) {
    stop_engine();
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_stats(env: JNIEnv, _class: JClass) -> jstring {
    let json = match lock_slot().as_ref() {
        Some(r) => r.stats.to_json(),
        None => {
            let s = Stats::default();
            let _ = AtomicU64::new(0);
            s.to_json()
        }
    };
    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_version(env: JNIEnv, _class: JClass) -> jstring {
    match env.new_string(env!("CARGO_PKG_VERSION")) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_idleSeconds(_env: JNIEnv, _class: JClass) -> jlong {
    match lock_slot().as_ref() {
        Some(r) if r.alive.load(Ordering::SeqCst) => r.stats.idle_secs() as jlong,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_dpibypass_NativeBridge_isRunning(_env: JNIEnv, _class: JClass) -> jboolean {
    let running = lock_slot()
        .as_ref()
        .is_some_and(|r| r.alive.load(Ordering::SeqCst));
    if running {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}
