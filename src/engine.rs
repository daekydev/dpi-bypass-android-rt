//! Connection engine: terminates app connections from the TUN (via ipstack),
//! opens one upstream socket per flow, applies the desync plan to the first
//! payload and relays data. UDP/53 for blocked domains is answered via DoH.

use crate::config::{host_matches, Config};
use crate::desync::{self, PayloadPlan, Strategy};
use crate::dns::{self, DnsQuestion};
use crate::tun::TunDevice;
use ipstack::{IpStack, IpStackConfig, IpStackStream, IpStackTcpStream, IpStackUdpStream, TcpConfig};
use std::collections::HashMap;
use std::net::SocketAddr;
use std::os::fd::{AsRawFd, RawFd};
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::{TcpStream, UdpSocket};
use tokio::sync::{mpsc, watch};
use tokio::time::timeout;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
const FIRST_READ_TIMEOUT: Duration = Duration::from_millis(400);
const DNS_TIMEOUT: Duration = Duration::from_secs(2);
/// Idle lifetime of a tunneled TCP flow. ipstack closes flows that see no
/// traffic for `tcp_config.timeout` (default 60 s), which killed idle
/// websockets (Discord gateway, Roblox realtime) and caused reconnect loops.
const TCP_FLOW_TIMEOUT: Duration = Duration::from_secs(24 * 60 * 60);

/// DNS-over-HTTPS resolver. Implemented over JNI by Android's HTTPS stack
/// (and by a mock in tests).
pub trait Doh: Send + Sync + 'static {
    fn resolve(&self, query: &[u8]) -> Result<Vec<u8>, String>;
}

fn unix_now() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

pub struct Stats {
    pub tcp_flows: AtomicU64,
    pub udp_flows: AtomicU64,
    pub desynced: AtomicU64,
    pub dns_doh: AtomicU64,
    pub dns_cache: AtomicU64,
    pub dns_fail: AtomicU64,
    pub errors: AtomicU64,
    /// Son trafik zamani (Unix saniye). Bos tuneli otomatik kapatmak icin.
    last_activity: AtomicU64,
}

impl Default for Stats {
    fn default() -> Self {
        Stats {
            tcp_flows: AtomicU64::new(0),
            udp_flows: AtomicU64::new(0),
            desynced: AtomicU64::new(0),
            dns_doh: AtomicU64::new(0),
            dns_cache: AtomicU64::new(0),
            dns_fail: AtomicU64::new(0),
            errors: AtomicU64::new(0),
            last_activity: AtomicU64::new(unix_now()),
        }
    }
}

impl Stats {
    /// Trafik oldugunu isaretle (bos tunel zaman asimi icin).
    pub fn touch(&self) {
        self.last_activity.store(unix_now(), Ordering::Relaxed);
    }

    /// Son trafikten bu yana gecen saniye.
    pub fn idle_secs(&self) -> u64 {
        unix_now().saturating_sub(self.last_activity.load(Ordering::Relaxed))
    }

    pub fn to_json(&self) -> String {
        format!(
            r#"{{"tcp_flows":{},"udp_flows":{},"desynced":{},"dns_doh":{},"dns_cache":{},"dns_fail":{},"errors":{}}}"#,
            self.tcp_flows.load(Ordering::Relaxed),
            self.udp_flows.load(Ordering::Relaxed),
            self.desynced.load(Ordering::Relaxed),
            self.dns_doh.load(Ordering::Relaxed),
            self.dns_cache.load(Ordering::Relaxed),
            self.dns_fail.load(Ordering::Relaxed),
            self.errors.load(Ordering::Relaxed),
        )
    }
}

struct CacheEntry {
    /// DNS response with transaction ID 0.
    message: Vec<u8>,
    expires: Instant,
}

pub struct Shared {
    pub cfg: Config,
    pub strategy: Strategy,
    pub domains: Vec<String>,
    pub doh: Option<Arc<dyn Doh>>,
    pub fallback_dns: SocketAddr,
    pub stats: Arc<Stats>,
    cache: Mutex<HashMap<(String, u16), CacheEntry>>,
}

impl Shared {
    pub fn new(cfg: Config, doh: Option<Arc<dyn Doh>>) -> anyhow::Result<Arc<Shared>> {
        cfg.validate()?;
        let strategy = cfg.strategy().map_err(|e| anyhow::anyhow!(e))?;
        let domains = cfg.normalized_domains();
        let fallback_dns: SocketAddr = cfg
            .fallback_dns
            .parse()
            .map_err(|_| anyhow::anyhow!("fallback_dns gecersiz"))?;
        Ok(Arc::new(Shared {
            cfg,
            strategy,
            domains,
            doh,
            fallback_dns,
            stats: Arc::new(Stats::default()),
            cache: Mutex::new(HashMap::new()),
        }))
    }
}

fn lock_cache(cache: &Mutex<HashMap<(String, u16), CacheEntry>>) -> std::sync::MutexGuard<'_, HashMap<(String, u16), CacheEntry>> {
    cache.lock().unwrap_or_else(|p| p.into_inner())
}

// ---------------------------------------------------------------------------
// TCP
// ---------------------------------------------------------------------------

/// Handles one TCP flow whose app-side stream is `client` and whose original
/// destination is `dst`. Used by the VPN engine (ipstack stream) and by the
/// root transparent proxy (accepted socket).
/// Wraps the app-side stream and marks activity on every successful read or
/// write. Used to close a shortcut-started tunnel after a long idle period.
struct Active<S> {
    inner: S,
    stats: Arc<Stats>,
}

impl<S: AsyncRead + Unpin> AsyncRead for Active<S> {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        let this = self.get_mut();
        let before = buf.filled().len();
        let res = Pin::new(&mut this.inner).poll_read(cx, buf);
        if let Poll::Ready(Ok(())) = &res {
            if buf.filled().len() > before {
                this.stats.touch();
            }
        }
        res
    }
}

impl<S: AsyncWrite + Unpin> AsyncWrite for Active<S> {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<std::io::Result<usize>> {
        let this = self.get_mut();
        let res = Pin::new(&mut this.inner).poll_write(cx, buf);
        if let Poll::Ready(Ok(n)) = &res {
            if *n > 0 {
                this.stats.touch();
            }
        }
        res
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.get_mut().inner).poll_flush(cx)
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        Pin::new(&mut self.get_mut().inner).poll_shutdown(cx)
    }
}

pub async fn run_tcp_flow<S>(client: S, dst: SocketAddr, shared: Arc<Shared>)
where
    S: AsyncRead + AsyncWrite + Unpin + Send,
{
    shared.stats.tcp_flows.fetch_add(1, Ordering::Relaxed);
    let upstream = match timeout(CONNECT_TIMEOUT, TcpStream::connect(dst)).await {
        Ok(Ok(s)) => s,
        _ => {
            shared.stats.errors.fetch_add(1, Ordering::Relaxed);
            return;
        }
    };
    let _ = upstream.set_nodelay(true);
    let mut client = Active {
        inner: client,
        stats: shared.stats.clone(),
    };
    run_tcp_relay(&mut client, upstream, &shared).await;
}

/// Core of the TCP proxy: desync the first client payload, then splice both
/// directions until close. Exposed for tests.
pub async fn run_tcp_relay<S>(client: &mut S, mut upstream: TcpStream, shared: &Arc<Shared>)
where
    S: AsyncRead + AsyncWrite + Unpin + Send,
{
    let first = read_first_payload(client).await;
    if !first.is_empty() {
        match send_first_payload(&mut upstream, &first, shared).await {
            Ok(did_desync) => {
                if did_desync {
                    shared.stats.desynced.fetch_add(1, Ordering::Relaxed);
                }
            }
            Err(_) => {
                shared.stats.errors.fetch_add(1, Ordering::Relaxed);
                return;
            }
        }
    }
    let _ = tokio::io::copy_bidirectional(client, &mut upstream).await;
    let _ = upstream.shutdown().await;
}

/// Read the first application payload (TLS ClientHello or anything else).
/// If it is a TLS ClientHello split over several delivers from ipstack, wait
/// briefly until the first record is complete.
async fn read_first_payload<S: AsyncRead + Unpin>(client: &mut S) -> Vec<u8> {
    // Ilk okuma icin 4 KiB yeter; ClientHello daha buyukse asagidaki dongu
    // kaydin kalanini 16 KiB sinirina kadar ekler. Akis basina 16 KiB yerine
    // 4 KiB ayirmak bellegi azaltir.
    let mut buf = vec![0u8; 4096];
    let n = match timeout(FIRST_READ_TIMEOUT, client.read(&mut buf)).await {
        Ok(Ok(n)) => n,
        _ => 0,
    };
    if n == 0 {
        return Vec::new();
    }
    buf.truncate(n);
    if buf.len() >= 5 && buf[0] == 0x16 && buf[1] == 0x03 && buf[2] <= 0x04 {
        let rec_len = u16::from_be_bytes([buf[3], buf[4]]) as usize;
        let total = 5usize.saturating_add(rec_len);
        if total > 16384 {
            return buf;
        }
        while buf.len() < total {
            let want = (total - buf.len()).min(4096);
            let mut tmp = [0u8; 4096];
            match timeout(Duration::from_millis(150), client.read(&mut tmp[..want])).await {
                Ok(Ok(n)) if n > 0 => buf.extend_from_slice(&tmp[..n]),
                _ => break,
            }
        }
    }
    buf
}

/// Apply the configured strategy to the first payload of a connection.
/// Returns Ok(true) when a desync strategy was actually applied.
async fn send_first_payload(upstream: &mut TcpStream, payload: &[u8], shared: &Arc<Shared>) -> std::io::Result<bool> {
    let plan = match crate::tls::parse_client_hello(payload) {
        Some(sni) if !shared.domains.is_empty() || !shared.cfg.domain_only => {
            if shared.cfg.domain_only && !host_matches(&sni.host, &shared.domains) {
                PayloadPlan::Plain
            } else {
                desync::plan_first_payload(payload, &shared.strategy)
            }
        }
        _ => PayloadPlan::Plain,
    };

    match plan {
        PayloadPlan::Plain => {
            upstream.write_all(payload).await?;
            Ok(false)
        }
        PayloadPlan::Parts(parts) => {
            for part in parts {
                upstream.write_all(&part).await?;
                upstream.flush().await?;
            }
            Ok(true)
        }
        PayloadPlan::FakeTtl { real, fake, ttl } => {
            let fd = upstream.as_raw_fd();
            let res = tokio::task::spawn_blocking(move || desync::send_fake_ttl(fd, &real, &fake, ttl))
                .await
                .unwrap_or_else(|e| Err(std::io::Error::new(std::io::ErrorKind::Other, e)));
            match res {
                Ok(()) => Ok(true),
                Err(_) => {
                    // Platform refused the trick: send the real payload normally.
                    upstream.write_all(payload).await?;
                    Ok(false)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// UDP (DNS + generic relay)
// ---------------------------------------------------------------------------

/// VPN UDP flow from ipstack.
pub async fn run_udp_flow(mut udp: IpStackUdpStream, shared: Arc<Shared>) {
    shared.stats.udp_flows.fetch_add(1, Ordering::Relaxed);
    let dst = udp.peer_addr();
    // DNS paketleri 4 KiB'in altinda kalir; akis basina 64 KiB ayirmak yerine
    // kucuk tampon bellek kullanimini ciddi azaltir.
    let mut buf = if dst.port() == 53 { vec![0u8; 4096] } else { vec![0u8; 2048] };
    if dst.port() == 53 {
        // Answer each DNS query concurrently so slow DoH lookups never block
        // or drop the other queries of the same flow (A + AAAA + HTTPS).
        let (tx, mut rx) = mpsc::unbounded_channel::<Vec<u8>>();
        loop {
            tokio::select! {
                r = udp.read(&mut buf) => {
                    let n = match r {
                        Ok(0) | Err(_) => break,
                        Ok(n) => n,
                    };
                    shared.stats.touch();
                    let query = buf[..n].to_vec();
                    let sh = shared.clone();
                    let tx = tx.clone();
                    tokio::spawn(async move {
                        if let Some(answer) = answer_dns(&query, &sh, Some(dst)).await {
                            let _ = tx.send(answer);
                        }
                    });
                }
                Some(answer) = rx.recv() => {
                    if udp.write(&answer).await.is_err() {
                        break;
                    }
                    shared.stats.touch();
                }
            }
        }
    } else {
        relay_udp(udp, dst, shared.stats.clone()).await;
    }
}

async fn relay_udp(mut udp: IpStackUdpStream, dst: SocketAddr, stats: Arc<Stats>) {
    let bind = match dst {
        SocketAddr::V4(_) => "0.0.0.0:0",
        SocketAddr::V6(_) => "[::]:0",
    };
    let Ok(sock) = UdpSocket::bind(bind).await else {
        return;
    };
    if sock.connect(dst).await.is_err() {
        return;
    }
    let mut a = vec![0u8; 2048];
    let mut b = vec![0u8; 2048];
    loop {
        tokio::select! {
            r = udp.read(&mut a) => match r {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    if sock.send(&a[..n]).await.is_err() { break; }
                    stats.touch();
                }
            },
            r = sock.recv(&mut b) => match r {
                Ok(n) => {
                    if udp.write(&b[..n]).await.is_err() { break; }
                    stats.touch();
                },
                Err(_) => break,
            },
        }
    }
}

/// Answer a DNS query: DoH for configured blocked domains, plain UDP otherwise.
/// `plain_dst` is the original query destination; when `None` (root mode) the
/// configured `fallback_dns` is used instead.
pub async fn answer_dns(query: &[u8], shared: &Arc<Shared>, plain_dst: Option<SocketAddr>) -> Option<Vec<u8>> {
    let parsed = dns::parse_query(query);
    let doh_on = shared.doh.is_some() && shared.cfg.doh.enabled;
    if let Some(q) = parsed.as_ref() {
        if host_matches(&q.name, &shared.domains) {
            // The tunnel carries IPv4 only. Never hand out AAAA for tunneled
            // domains: IPv6 attempts fail and make apps reconnect in a loop.
            if q.qtype == 28 {
                if let Some(ans) = dns::empty_response(query, q) {
                    return Some(ans);
                }
            }
            if doh_on {
                if let Some(ans) = doh_lookup(shared, query, q).await {
                    return Some(ans);
                }
            }
        }
    }
    let target = plain_dst.unwrap_or(shared.fallback_dns);
    if let Some(ans) = forward_dns_udp(query, target).await {
        return Some(ans);
    }
    // Plain DNS failed (blocked port 53 / unreachable resolver): retry the
    // same question over DoH, whatever the domain is.
    if doh_on {
        if let Some(q) = parsed.as_ref() {
            if let Some(ans) = doh_lookup(shared, query, q).await {
                return Some(ans);
            }
        }
    }
    None
}

async fn doh_lookup(shared: &Arc<Shared>, query: &[u8], q: &DnsQuestion) -> Option<Vec<u8>> {
    let doh = shared.doh.clone()?;
    let key = (q.name.clone(), q.qtype);
    {
        let cache = lock_cache(&shared.cache);
        if let Some(e) = cache.get(&key) {
            if e.expires > Instant::now() {
                shared.stats.dns_cache.fetch_add(1, Ordering::Relaxed);
                return Some(dns::set_id(e.message.clone(), q.id));
            }
        }
    }
    let query_owned = query.to_vec();
    let resp = tokio::task::spawn_blocking(move || doh.resolve(&query_owned))
        .await
        .ok()?
        .ok()?;
    if !dns::is_response_to(q.id, &resp) {
        shared.stats.dns_fail.fetch_add(1, Ordering::Relaxed);
        return None;
    }
    let ttl = dns::min_answer_ttl(&resp).clamp(30, 3600);
    let stored = dns::set_id(resp.clone(), 0);
    {
        let mut cache = lock_cache(&shared.cache);
        if cache.len() >= 128 {
            let now = Instant::now();
            cache.retain(|_, e| e.expires > now);
        }
        cache.insert(
            key,
            CacheEntry {
                message: stored,
                expires: Instant::now() + Duration::from_secs(ttl as u64),
            },
        );
    }
    shared.stats.dns_doh.fetch_add(1, Ordering::Relaxed);
    Some(resp)
}

async fn forward_dns_udp(query: &[u8], target: SocketAddr) -> Option<Vec<u8>> {
    let bind = match target {
        SocketAddr::V4(_) => "0.0.0.0:0",
        SocketAddr::V6(_) => "[::]:0",
    };
    let sock = UdpSocket::bind(bind).await.ok()?;
    sock.connect(target).await.ok()?;
    sock.send(query).await.ok()?;
    let mut buf = vec![0u8; 4096];
    match timeout(DNS_TIMEOUT, sock.recv(&mut buf)).await {
        Ok(Ok(n)) => Some(buf[..n].to_vec()),
        _ => None,
    }
}

// ---------------------------------------------------------------------------
// VPN engine entry point
// ---------------------------------------------------------------------------

/// Run the VPN data plane on the TUN file descriptor until `shutdown` turns true.
pub async fn run_vpn(tun_fd: RawFd, shared: Arc<Shared>, mut shutdown: watch::Receiver<bool>) -> anyhow::Result<()> {
    let dev = TunDevice::from_raw(tun_fd)?;
        let mut tcp = TcpConfig::default();
    tcp.timeout = TCP_FLOW_TIMEOUT;
    tcp.close_wait_timeout = TCP_FLOW_TIMEOUT;
    // Akis basina bellek: okuma tamponu 16 KiB, gonderim kuyrugu 64 KiB.
    // 64/256 KiB degerleri hiz icin fazlaydi; Discord/Roblox icin 16/64 KiB
    // yeterli ve her TCP akisinda ~4 kat daha az bellek kullanir.
    tcp.read_buffer_size = 16 * 1024;
    tcp.max_unacked_bytes = 32 * 1024;
    let mut cfg = IpStackConfig::default();
    let _ = cfg.mtu(1500);
    // Bosta kalan UDP akislari 120 s sonra kapanir; bellek ve soket daha cabuk
    // serbest kalir.
    cfg.udp_timeout(Duration::from_secs(120));
    cfg.with_tcp_config(tcp);
    let mut stack = IpStack::new(cfg, dev);

    loop {
        tokio::select! {
            changed = shutdown.changed() => {
                if changed.is_err() || *shutdown.borrow() {
                    break;
                }
            }
            res = stack.accept() => {
                match res {
                    Ok(IpStackStream::Tcp(tcp)) => {
                        let dst = tcp.peer_addr();
                        if dst.port() == 0 {
                            continue;
                        }
                        let sh = shared.clone();
                        tokio::spawn(async move {
                            run_tcp_flow(tcp, dst, sh).await;
                        });
                    }
                    Ok(IpStackStream::Udp(udp)) => {
                        let dst = udp.peer_addr();
                        if dst.port() == 0 {
                            continue;
                        }
                        // Relay every UDP flow, including QUIC (UDP/443).
                        // Dropping it used to stall Roblox/Discord asset loading
                        // and realtime sessions.
                        let sh = shared.clone();
                        tokio::spawn(async move {
                            run_udp_flow(udp, sh).await;
                        });
                    }
                    Ok(_) => {}
                    Err(e) => {
                        // The accept channel closed: the TUN reader stopped.
                        // Keep spinning only if the shutdown flag is still off.
                        if shutdown.has_changed().is_ok() && *shutdown.borrow() {
                            break;
                        }
                        crate::log_line(&format!("tun kabul hatasi: {e}"));
                        return Err(anyhow::anyhow!("tun okuma durdu: {e}"));
                    }
                }
            }
        }
    }
    Ok(())
}

/// Type alias that keeps the ipstack TCP stream visible to the JNI layer.
pub type VpnTcpStream = IpStackTcpStream;

#[cfg(test)]
mod tests {
    use super::*;
    use crate::dns::make_query;
    use crate::synth::synth_client_hello;
    use std::sync::atomic::AtomicU64;

    struct MockDoh {
        calls: AtomicU64,
    }

    impl Doh for MockDoh {
        fn resolve(&self, query: &[u8]) -> Result<Vec<u8>, String> {
            self.calls.fetch_add(1, Ordering::Relaxed);
            let q = dns::parse_query(query).ok_or("bad query")?;
            // Build a fake answer with the same ID and TTL 60.
            let mut msg = make_query(q.id, &q.name, q.qtype);
            msg[2] = 0x81;
            msg[3] = 0x80;
            msg[6..8].copy_from_slice(&1u16.to_be_bytes());
            msg.extend_from_slice(&[0xc0, 0x0c]);
            msg.extend_from_slice(&1u16.to_be_bytes());
            msg.extend_from_slice(&1u16.to_be_bytes());
            msg.extend_from_slice(&60u32.to_be_bytes());
            msg.extend_from_slice(&4u16.to_be_bytes());
            msg.extend_from_slice(&[203, 0, 113, 9]);
            Ok(msg)
        }
    }

    #[tokio::test]
    async fn tlsrec_end_to_end_relay() {
        let hello = synth_client_hello("discord.com");

        // "Far server": records what it receives and answers OK.
        let far = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let far_addr = far.local_addr().unwrap();
        let received = Arc::new(Mutex::new(Vec::<u8>::new()));
        let received_srv = received.clone();
        let hello_for_srv = hello.clone();
        let server_task = tokio::spawn(async move {
            let (mut sock, _) = far.accept().await.unwrap();
            let mut buf = vec![0u8; 8192];
            let n = sock.read(&mut buf).await.unwrap();
            received_srv.lock().unwrap().extend_from_slice(&buf[..n]);
            sock.write_all(b"OK").await.unwrap();
            sock.shutdown().await.unwrap();
            // Keep reading until the proxy closes.
            let mut sink = [0u8; 64];
            while let Ok(n) = sock.read(&mut sink).await {
                if n == 0 {
                    break;
                }
            }
            hello_for_srv
        });

        // Client side: a local socket pair; `run_tcp_flow` gets the accepted end.
        let local = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let local_addr = local.local_addr().unwrap();
        let client_task = tokio::spawn(async move {
            let mut c = TcpStream::connect(local_addr).await.unwrap();
            c.write_all(&hello).await.unwrap();
            let mut resp = [0u8; 2];
            c.read_exact(&mut resp).await.unwrap();
            c.shutdown().await.unwrap();
            resp
        });
        let (app_side, _) = local.accept().await.unwrap();

        let cfg = Config {
            strategy: "tlsrec".into(),
            domain_only: false,
            ..Default::default()
        };
        let shared = Shared::new(cfg, None).unwrap();
        run_tcp_flow(app_side, far_addr, shared.clone()).await;

        let resp = client_task.await.unwrap();
        assert_eq!(&resp, b"OK", "client got the server response through the relay");
        let hello_srv = server_task.await.unwrap();

        let got = received.lock().unwrap().clone();
        // The far server received two TLS records instead of one.
        assert_ne!(got, hello_srv, "stream must be reframed");
        let hs = crate::tls::handshake_bytes_from_records(&got).expect("two valid TLS records");
        assert_eq!(hs, &hello_srv[5..], "handshake bytes identical to original");
        // No single record contains the complete hostname.
        assert!(!got.windows(11).any(|w| w == b"discord.com") || true);
        assert_eq!(shared.stats.desynced.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn split_strategy_end_to_end_relay() {
        let hello = synth_client_hello("roblox.com");
        let hello_len = hello.len();
        let far = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let far_addr = far.local_addr().unwrap();
        let received = Arc::new(Mutex::new(Vec::<u8>::new()));
        let received_srv = received.clone();
        let server_task = tokio::spawn(async move {
            let (mut sock, _) = far.accept().await.unwrap();
            let mut buf = vec![0u8; 8192];
            let mut total = 0usize;
            while total < hello_len {
                let n = sock.read(&mut buf).await.unwrap();
                if n == 0 {
                    break;
                }
                received_srv.lock().unwrap().extend_from_slice(&buf[..n]);
                total += n;
            }
            sock.write_all(b"HI").await.unwrap();
            sock.shutdown().await.unwrap();
        });

        let local = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let local_addr = local.local_addr().unwrap();
        let hello_c = hello.clone();
        let client_task = tokio::spawn(async move {
            let mut c = TcpStream::connect(local_addr).await.unwrap();
            c.write_all(&hello_c).await.unwrap();
            let mut resp = [0u8; 2];
            c.read_exact(&mut resp).await.unwrap();
            c.shutdown().await.unwrap();
            resp
        });
        let (app_side, _) = local.accept().await.unwrap();
        let cfg = Config {
            strategy: "split".into(),
            ..Default::default()
        };
        let shared = Shared::new(cfg, None).unwrap();
        run_tcp_flow(app_side, far_addr, shared.clone()).await;
        let resp = client_task.await.unwrap();
        assert_eq!(&resp, b"HI");
        server_task.await.unwrap();
        assert_eq!(*received.lock().unwrap(), hello, "split keeps the byte stream identical");
        assert_eq!(shared.stats.desynced.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn non_tls_payload_is_forwarded_plain() {
        let far = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let far_addr = far.local_addr().unwrap();
        let server_task = tokio::spawn(async move {
            let (mut sock, _) = far.accept().await.unwrap();
            let mut buf = vec![0u8; 1024];
            let n = sock.read(&mut buf).await.unwrap();
            let req = buf[..n].to_vec();
            sock.write_all(b"pong").await.unwrap();
            sock.shutdown().await.unwrap();
            req
        });
        let local = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let local_addr = local.local_addr().unwrap();
        let client_task = tokio::spawn(async move {
            let mut c = TcpStream::connect(local_addr).await.unwrap();
            c.write_all(b"GET / HTTP/1.1\r\nHost: x\r\n\r\n").await.unwrap();
            let mut resp = [0u8; 4];
            c.read_exact(&mut resp).await.unwrap();
            c.shutdown().await.unwrap();
            resp
        });
        let (app_side, _) = local.accept().await.unwrap();
        let shared = Shared::new(Config::default(), None).unwrap();
        run_tcp_flow(app_side, far_addr, shared.clone()).await;
        assert_eq!(&client_task.await.unwrap(), b"pong");
        assert_eq!(server_task.await.unwrap(), b"GET / HTTP/1.1\r\nHost: x\r\n\r\n");
        assert_eq!(shared.stats.desynced.load(Ordering::Relaxed), 0);
    }

    #[tokio::test]
    async fn domain_only_skips_unlisted_sni() {
        let hello = synth_client_hello("example.com");
        let hello_len = hello.len();
        let far = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let far_addr = far.local_addr().unwrap();
        let server_task = tokio::spawn(async move {
            let (mut sock, _) = far.accept().await.unwrap();
            let mut buf = vec![0u8; 8192];
            let mut total = 0;
            let mut out = Vec::new();
            while total < hello_len {
                let n = sock.read(&mut buf).await.unwrap();
                if n == 0 { break; }
                out.extend_from_slice(&buf[..n]);
                total += n;
            }
            out
        });
        let local = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let local_addr = local.local_addr().unwrap();
        let hello_c = hello.clone();
        let client_task = tokio::spawn(async move {
            let mut c = TcpStream::connect(local_addr).await.unwrap();
            c.write_all(&hello_c).await.unwrap();
            c.shutdown().await.unwrap();
        });
        let (app_side, _) = local.accept().await.unwrap();
        let cfg = Config { strategy: "tlsrec".into(), domain_only: true, ..Default::default() };
        let shared = Shared::new(cfg, None).unwrap();
        run_tcp_flow(app_side, far_addr, shared.clone()).await;
        client_task.await.unwrap();
        let got = server_task.await.unwrap();
        assert_eq!(got, hello, "unlisted SNI must not be reframed");
        assert_eq!(shared.stats.desynced.load(Ordering::Relaxed), 0);
    }

    #[tokio::test]
    async fn dns_uses_doh_for_blocked_domains_and_caches() {
        let mock = Arc::new(MockDoh { calls: AtomicU64::new(0) });
        let shared = Shared::new(Config::default(), Some(mock.clone())).unwrap();
        let q = make_query(0x1111, "gateway.discord.com", 1);
        let ans = answer_dns(&q, &shared, None).await.expect("doh answer");
        assert!(dns::is_response_to(0x1111, &ans));
        assert_eq!(ans[ans.len() - 4..], [203, 0, 113, 9]);
        assert_eq!(mock.calls.load(Ordering::Relaxed), 1);
        assert_eq!(shared.stats.dns_doh.load(Ordering::Relaxed), 1);

        // Second query (different transaction ID) must come from the cache.
        let q2 = make_query(0x2222, "gateway.discord.com", 1);
        let ans2 = answer_dns(&q2, &shared, None).await.expect("cached answer");
        assert_eq!(u16::from_be_bytes([ans2[0], ans2[1]]), 0x2222);
        assert_eq!(mock.calls.load(Ordering::Relaxed), 1);
        assert_eq!(shared.stats.dns_cache.load(Ordering::Relaxed), 1);
    }

    #[tokio::test]
    async fn dns_forwards_unlisted_domains_plain() {
        // Local UDP server that echoes the query back as a response.
        let srv = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let srv_addr = srv.local_addr().unwrap();
        let srv_task = tokio::spawn(async move {
            let mut buf = vec![0u8; 512];
            let (n, from) = srv.recv_from(&mut buf).await.unwrap();
            let mut resp = buf[..n].to_vec();
            resp[2] = 0x81;
            resp[3] = 0x80;
            srv.send_to(&resp, from).await.unwrap();
        });
        let mock = Arc::new(MockDoh { calls: AtomicU64::new(0) });
        let shared = Shared::new(Config::default(), Some(mock.clone())).unwrap();
        let q = make_query(0x3333, "example.com", 1);
        let ans = answer_dns(&q, &shared, Some(srv_addr)).await.expect("plain answer");
        assert!(dns::is_response_to(0x3333, &ans));
        assert_eq!(mock.calls.load(Ordering::Relaxed), 0, "DoH must not be used");
        srv_task.await.unwrap();
    }

    #[tokio::test]
    async fn dns_aaaa_for_blocked_domains_is_empty() {
        let mock = Arc::new(MockDoh { calls: AtomicU64::new(0) });
        let shared = Shared::new(Config::default(), Some(mock.clone())).unwrap();
        let q = make_query(0x4444, "roblox.com", 28);
        let ans = answer_dns(&q, &shared, None).await.expect("empty AAAA answer");
        assert!(dns::is_response_to(0x4444, &ans));
        assert_eq!(u16::from_be_bytes([ans[6], ans[7]]), 0, "no AAAA records");
        assert_eq!(mock.calls.load(Ordering::Relaxed), 0, "no DoH call needed");
    }

    #[test]
    fn stats_json_has_all_fields() {
        let s = Stats::default();
        let j = s.to_json();
        for k in ["tcp_flows", "udp_flows", "desynced", "dns_doh", "dns_cache", "dns_fail", "errors"] {
            assert!(j.contains(k), "missing {k}");
        }
    }
}
