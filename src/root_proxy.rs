//! Root mode transparent proxy (Linux/Android, requires root).
//!
//! The app runs iptables/ip6tables OUTPUT REDIRECT rules for the selected
//! apps' UIDs:
//!   * TCP  -> 127.0.0.1:<tcp_port>  (original destination recovered via SO_ORIGINAL_DST)
//!   * UDP/53 -> 127.0.0.1:<dns_port> (DoH for blocked domains, plain DNS otherwise)
//!
//! Uses the same desync engine as the VPN mode, so it works alongside another
//! VPN app (no VPN slot needed).

use crate::engine::{answer_dns, run_tcp_flow, Shared};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::fd::{AsRawFd, RawFd};
use std::sync::Arc;
use tokio::net::{TcpListener, UdpSocket};
use tokio::sync::watch;

const SO_ORIGINAL_DST: i32 = 80;

/// Recover the pre-REDIRECT destination of an accepted TCP socket.
fn original_dst(fd: RawFd) -> Option<SocketAddr> {
    unsafe {
        let mut addr: libc::sockaddr_in = std::mem::zeroed();
        let mut len = std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t;
        if libc::getsockopt(
            fd,
            libc::IPPROTO_IP,
            SO_ORIGINAL_DST,
            &mut addr as *mut libc::sockaddr_in as *mut libc::c_void,
            &mut len,
        ) == 0
            && (len as usize) >= std::mem::size_of::<libc::sockaddr_in>()
        {
            let ip = Ipv4Addr::from(u32::from_be(addr.sin_addr.s_addr));
            let port = u16::from_be(addr.sin_port);
            if port != 0 {
                return Some(SocketAddr::new(IpAddr::V4(ip), port));
            }
        }
        let mut addr6: libc::sockaddr_in6 = std::mem::zeroed();
        let mut len6 = std::mem::size_of::<libc::sockaddr_in6>() as libc::socklen_t;
        if libc::getsockopt(
            fd,
            libc::IPPROTO_IPV6,
            SO_ORIGINAL_DST,
            &mut addr6 as *mut libc::sockaddr_in6 as *mut libc::c_void,
            &mut len6,
        ) == 0
            && (len6 as usize) >= std::mem::size_of::<libc::sockaddr_in6>()
        {
            let ip = Ipv6Addr::from(addr6.sin6_addr.s6_addr);
            let port = u16::from_be(addr6.sin6_port);
            if port != 0 {
                return Some(SocketAddr::new(IpAddr::V6(ip), port));
            }
        }
    }
    None
}

pub async fn run_root_proxy(
    shared: Arc<Shared>,
    tcp_port: u16,
    dns_port: u16,
    mut shutdown: watch::Receiver<bool>,
) -> anyhow::Result<()> {
    let tcp = TcpListener::bind(("127.0.0.1", tcp_port)).await?;
    let dns = Arc::new(UdpSocket::bind(("127.0.0.1", dns_port)).await?);
    crate::log_line(&format!(
        "root proxy hazir: tcp=127.0.0.1:{tcp_port} dns=127.0.0.1:{dns_port}"
    ));

    let mut buf = vec![0u8; 4096];
    loop {
        tokio::select! {
            changed = shutdown.changed() => {
                if changed.is_err() || *shutdown.borrow() {
                    break;
                }
            }
            r = tcp.accept() => {
                match r {
                    Ok((sock, peer)) => {
                        shared.stats.touch();
                        let dst = original_dst(sock.as_raw_fd());
                        match dst {
                            Some(dst) => {
                                let sh = shared.clone();
                                tokio::spawn(async move {
                                    run_tcp_flow(sock, dst, sh).await;
                                });
                            }
                            None => {
                                // Should not happen with REDIRECT; keep going.
                                crate::log_line(&format!("root: SO_ORIGINAL_DST yok ({peer})"));
                            }
                        }
                    }
                    Err(_) => tokio::time::sleep(std::time::Duration::from_millis(5)).await,
                }
            }
            r = dns.recv_from(&mut buf) => {
                if let Ok((n, from)) = r {
                    shared.stats.touch();
                    let query = buf[..n].to_vec();
                    let sh = shared.clone();
                    let sock = dns.clone();
                    tokio::spawn(async move {
                        if let Some(ans) = answer_dns(&query, &sh, None).await {
                            let _ = sock.send_to(&ans, from).await;
                        }
                    });
                }
            }
        }
    }
    Ok(())
}
