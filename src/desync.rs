//! Socket level DPI desync plans (no root needed, works through ordinary
//! TCP sockets like ByeDPI).
//!
//! `plan_first_payload` is pure and unit tested. `send_fake_ttl` is the only
//! platform specific part (Linux/Android page rewrite trick).

use crate::tls::{self, SniInfo};
use std::str::FromStr;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StrategyKind {
    /// No desync, send as is.
    None,
    /// Split the TLS ClientHello into two valid TLS records around the SNI.
    TlsRecord,
    /// Split the first write into two TCP segments around the SNI.
    Split,
    /// Send a fake ClientHello with a low TTL, then let TCP retransmit the
    /// real bytes (kernel page rewrite trick).
    FakeTtl,
}

impl StrategyKind {
    pub fn as_str(self) -> &'static str {
        match self {
            StrategyKind::None => "none",
            StrategyKind::TlsRecord => "tlsrec",
            StrategyKind::Split => "split",
            StrategyKind::FakeTtl => "fake",
        }
    }
}

impl FromStr for StrategyKind {
    type Err = String;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s.trim().to_ascii_lowercase().as_str() {
            "none" | "off" | "direct" => Ok(StrategyKind::None),
            "tlsrec" | "tls_record" | "tlsrec_split" => Ok(StrategyKind::TlsRecord),
            "split" => Ok(StrategyKind::Split),
            "fake" | "fakettl" | "fake_ttl" => Ok(StrategyKind::FakeTtl),
            other => Err(format!(
                "bilinmeyen strateji '{other}' (gecerli: tlsrec, split, fake, none)"
            )),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum SplitPos {
    /// Split right before the hostname.
    Sni,
    /// Split in the middle of the hostname.
    Middle,
    /// Split at a fixed byte offset inside the first payload.
    Offset(usize),
}

impl FromStr for SplitPos {
    type Err = String;
    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s.trim().to_ascii_lowercase().as_str() {
            "sni" => Ok(SplitPos::Sni),
            "middle" | "mid" => Ok(SplitPos::Middle),
            other => match other.parse::<usize>() {
                Ok(n) => Ok(SplitPos::Offset(n)),
                Err(_) => Err(format!(
                    "bilinmeyen split '{other}' (gecerli: middle, sni veya bayt ofseti)"
                )),
            },
        }
    }
}

#[derive(Debug, Clone)]
pub struct Strategy {
    pub kind: StrategyKind,
    /// TTL / hop limit used for the fake packet.
    pub fake_ttl: u8,
    /// SNI written into the fake ClientHello. `None` => same length random host.
    pub fake_sni: Option<String>,
    pub split: SplitPos,
}

impl Default for Strategy {
    fn default() -> Self {
        Strategy {
            kind: StrategyKind::TlsRecord,
            fake_ttl: 8,
            fake_sni: Some("www.microsoft.com".to_string()),
            split: SplitPos::Middle,
        }
    }
}

/// What the engine should write to the upstream socket for the first payload.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PayloadPlan {
    /// Write the payload unchanged in one write.
    Plain,
    /// Write each part with its own write call (server gets the same byte stream).
    Parts(Vec<Vec<u8>>),
    /// `fake` is queued with a low TTL, then the same kernel buffer is replaced
    /// by `real` so the retransmission carries the real bytes.
    /// `fake.len() == real.len()`.
    FakeTtl { real: Vec<u8>, fake: Vec<u8>, ttl: u8 },
}

/// Cut position (absolute offset in the first payload) for split/tlsrec.
fn cut_position(payload_len: usize, sni: &SniInfo, spec: SplitPos) -> Option<usize> {
    let p = match spec {
        SplitPos::Sni => sni.host_offset,
        SplitPos::Middle => sni.host_offset + (sni.host_len / 2).max(1),
        SplitPos::Offset(n) => n,
    };
    if p == 0 || p >= payload_len {
        None
    } else {
        Some(p)
    }
}

/// Build a fake ClientHello with the same byte length as the real one:
/// different SNI, all TLS length fields valid.
fn fake_hello(payload: &[u8], sni: &SniInfo, fake_sni: Option<&str>) -> Vec<u8> {
    let rewritten = fake_sni
        .map(|h| h.trim().trim_end_matches('.'))
        .filter(|h| !h.is_empty() && !h.eq_ignore_ascii_case(&sni.host))
        .and_then(|h| tls::rewrite_sni(payload, sni, h));

    let mut fake = match rewritten {
        Some(v) => v,
        None => {
            // Same-length generated host: keeps every length field untouched.
            let host = tls::fake_host_like(sni.host_len);
            let mut v = payload.to_vec();
            if sni.host_offset + sni.host_len <= v.len() && host.len() == sni.host_len {
                v[sni.host_offset..sni.host_offset + sni.host_len].copy_from_slice(host.as_bytes());
            }
            v
        }
    };
    // The queued fake must have exactly the length of the real payload so the
    // kernel's retransmission carries exactly the real bytes.
    if fake.len() > payload.len() {
        fake.truncate(payload.len());
    } else if fake.len() < payload.len() {
        fake.resize(payload.len(), 0);
    }
    fake
}

/// Decide how to send the first payload of a connection.
/// Only TLS ClientHello payloads are desynced; anything else is sent as is.
pub fn plan_first_payload(payload: &[u8], strategy: &Strategy) -> PayloadPlan {
    if payload.is_empty() || strategy.kind == StrategyKind::None {
        return PayloadPlan::Plain;
    }
    let Some(sni) = tls::parse_client_hello(payload) else {
        return PayloadPlan::Plain;
    };

    match strategy.kind {
        StrategyKind::None => PayloadPlan::Plain,
        StrategyKind::TlsRecord => {
            let Some(cut) = cut_position(payload.len(), &sni, strategy.split) else {
                return PayloadPlan::Plain;
            };
            match tls::split_into_records(payload, &sni, cut) {
                Some((a, b)) => PayloadPlan::Parts(vec![a, b]),
                None => PayloadPlan::Plain,
            }
        }
        StrategyKind::Split => {
            let Some(cut) = cut_position(payload.len(), &sni, strategy.split) else {
                return PayloadPlan::Plain;
            };
            PayloadPlan::Parts(vec![payload[..cut].to_vec(), payload[cut..].to_vec()])
        }
        StrategyKind::FakeTtl => {
            let fake = fake_hello(payload, &sni, strategy.fake_sni.as_deref());
            if fake == payload {
                return PayloadPlan::Plain;
            }
            let ttl = strategy.fake_ttl.clamp(1, 64);
            PayloadPlan::FakeTtl {
                real: payload.to_vec(),
                fake,
                ttl,
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Platform specific: fake packet via low TTL + page rewrite (Linux / Android).
// ---------------------------------------------------------------------------

#[cfg(unix)]
mod sys {
    use std::io;
    use std::os::fd::RawFd;

    const SPLICE_F_GIFT: u32 = 8;

    extern "C" {
        fn vmsplice(fd: i32, iov: *const libc::iovec, nr_segs: usize, flags: u32) -> isize;
        fn splice(
            fd_in: i32,
            off_in: *mut i64,
            fd_out: i32,
            off_out: *mut i64,
            len: usize,
            flags: u32,
        ) -> isize;
    }

    fn set_ttl(fd: RawFd, ttl: u8) -> io::Result<()> {
        let v = ttl as i32;
        let mut ok = false;
        unsafe {
            if libc::setsockopt(
                fd,
                libc::IPPROTO_IP,
                libc::IP_TTL,
                &v as *const i32 as *const libc::c_void,
                std::mem::size_of::<i32>() as libc::socklen_t,
            ) == 0
            {
                ok = true;
            }
            if libc::setsockopt(
                fd,
                libc::IPPROTO_IPV6,
                libc::IPV6_UNICAST_HOPS,
                &v as *const i32 as *const libc::c_void,
                std::mem::size_of::<i32>() as libc::socklen_t,
            ) == 0
            {
                ok = true;
            }
        }
        if ok {
            Ok(())
        } else {
            Err(io::Error::last_os_error())
        }
    }

    /// Send `fake` (same length as `real`) on `fd` with a low TTL, then put
    /// `real` into the same memory page before TCP retransmits it. The kernel
    /// keeps a reference to the page (`SPLICE_F_GIFT`), so the retransmission
    /// carries the real bytes while the first (low TTL) packet carried the
    /// fake ones and died in the network before reaching the server.
    ///
    /// Requires Linux (works on Android without root; same trick as ByeDPI).
    pub fn send_fake_ttl(fd: RawFd, real: &[u8], fake: &[u8], ttl: u8) -> io::Result<()> {
        let len = real.len();
        if len == 0 || fake.len() != len {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "fake and real payload lengths must match",
            ));
        }
        unsafe {
            let page = libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED | libc::MAP_ANONYMOUS,
                -1,
                0,
            );
            if page == libc::MAP_FAILED {
                return Err(io::Error::last_os_error());
            }
            std::ptr::copy_nonoverlapping(fake.as_ptr(), page as *mut u8, len);

            if let Err(e) = set_ttl(fd, ttl) {
                libc::munmap(page, len);
                return Err(e);
            }

            let mut fds = [0i32; 2];
            if libc::pipe(fds.as_mut_ptr()) != 0 {
                let e = io::Error::last_os_error();
                let _ = set_ttl(fd, 64);
                libc::munmap(page, len);
                return Err(e);
            }

            let iov = libc::iovec {
                iov_base: page,
                iov_len: len,
            };
            let mut result: io::Result<()> = Ok(());
            let n = vmsplice(fds[1], &iov, 1, SPLICE_F_GIFT);
            if n != len as isize {
                result = Err(if n < 0 {
                    io::Error::last_os_error()
                } else {
                    io::Error::new(io::ErrorKind::WriteZero, "vmsplice kisa yazdi")
                });
            } else {
                let mut done = 0usize;
                let mut spins = 0u32;
                while done < len {
                    let n = splice(fds[0], std::ptr::null_mut(), fd, std::ptr::null_mut(), len - done, 0);
                    if n > 0 {
                        done += n as usize;
                        spins = 0;
                        continue;
                    }
                    let e = io::Error::last_os_error();
                    let would_block = matches!(
                        e.raw_os_error(),
                        Some(libc::EAGAIN) | Some(libc::EINTR)
                    );
                    if would_block && spins < 500 {
                        spins += 1;
                        std::thread::sleep(std::time::Duration::from_millis(1));
                        continue;
                    }
                    result = Err(e);
                    break;
                }
            }

            // Replace the page content with the real bytes before the TCP
            // retransmission timer fires (RTO is at least ~200 ms).
            std::ptr::copy_nonoverlapping(real.as_ptr(), page as *mut u8, len);
            // Restore a normal TTL for the retransmission and all later data.
            let _ = set_ttl(fd, 64);

            libc::close(fds[0]);
            libc::close(fds[1]);
            libc::munmap(page, len);
            result
        }
    }
}

#[cfg(not(unix))]
mod sys {
    use std::io;
    use std::os::fd::RawFd;

    pub fn send_fake_ttl(_fd: RawFd, _real: &[u8], _fake: &[u8], _ttl: u8) -> io::Result<()> {
        Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "fake TTL stratejisi sadece Linux/Android uzerinde calisir",
        ))
    }
}

pub use sys::send_fake_ttl;

#[cfg(test)]
mod tests {
    use super::*;

    fn strat(kind: StrategyKind) -> Strategy {
        Strategy {
            kind,
            ..Default::default()
        }
    }

    #[test]
    fn tlsrec_plan_splits_around_sni() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let _sni = tls::parse_client_hello(&hello).unwrap();
        let plan = plan_first_payload(&hello, &strat(StrategyKind::TlsRecord));
        let PayloadPlan::Parts(parts) = plan else {
            panic!("expected Parts, got {plan:?}");
        };
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0][0], 0x16);
        assert!(!parts[0].windows(11).any(|w| w == b"discord.com"));
        assert!(tls::parse_client_hello(&parts[0]).is_none());
        // Server-side reassembly: same handshake bytes.
        let mut stream = parts[0].clone();
        stream.extend_from_slice(&parts[1]);
        let hs = tls::handshake_bytes_from_records(&stream).unwrap();
        assert_eq!(hs, &hello[5..]);
    }

    #[test]
    fn split_plan_splits_at_sni() {
        let hello = crate::synth::synth_client_hello("roblox.com");
        let sni = tls::parse_client_hello(&hello).expect("sni");
        let plan = plan_first_payload(&hello, &strat(StrategyKind::Split));
        let PayloadPlan::Parts(parts) = plan else {
            panic!("expected Parts");
        };
        assert_eq!(parts.len(), 2);
        assert_eq!(parts[0].len(), sni.host_offset + sni.host_len / 2);
        let mut joined = parts[0].clone();
        joined.extend_from_slice(&parts[1]);
        assert_eq!(joined, hello);
    }

    #[test]
    fn fixed_offset_and_sni_positions() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let sni = tls::parse_client_hello(&hello).unwrap();
        let mut s = strat(StrategyKind::Split);
        s.split = SplitPos::Sni;
        let PayloadPlan::Parts(parts) = plan_first_payload(&hello, &s) else {
            panic!()
        };
        assert_eq!(parts[0].len(), sni.host_offset);
        s.split = SplitPos::Offset(10);
        let PayloadPlan::Parts(parts) = plan_first_payload(&hello, &s) else {
            panic!()
        };
        assert_eq!(parts[0].len(), 10);
        // Out of range offset falls back to plain.
        s.split = SplitPos::Offset(99999);
        assert_eq!(plan_first_payload(&hello, &s), PayloadPlan::Plain);
    }

    #[test]
    fn fake_plan_has_same_length_and_fake_sni() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let plan = plan_first_payload(&hello, &strat(StrategyKind::FakeTtl));
        let PayloadPlan::FakeTtl { real, fake, ttl } = plan else {
            panic!("expected FakeTtl");
        };
        assert_eq!(real, hello);
        assert_eq!(fake.len(), real.len());
        assert_ne!(fake, real);
        assert_eq!(ttl, 8);
        let fsni = tls::parse_client_hello(&fake).unwrap();
        assert_eq!(fsni.host, "www.microsoft.com");
        // The real hello kept its SNI.
        assert_eq!(tls::parse_client_hello(&real).unwrap().host, "discord.com");
    }

    #[test]
    fn fake_plan_with_same_length_generated_host() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let mut s = strat(StrategyKind::FakeTtl);
        s.fake_sni = None;
        s.fake_ttl = 5;
        let PayloadPlan::FakeTtl { real, fake, ttl } = plan_first_payload(&hello, &s) else {
            panic!()
        };
        assert_eq!(fake.len(), real.len());
        assert_eq!(ttl, 5);
        let fsni = tls::parse_client_hello(&fake).unwrap();
        assert_eq!(fsni.host.len(), 11);
        assert_ne!(fsni.host, "discord.com");
    }

    #[test]
    fn non_tls_and_none_are_plain() {
        let http = b"GET / HTTP/1.1\r\nHost: discord.com\r\n\r\n";
        for k in [StrategyKind::TlsRecord, StrategyKind::Split, StrategyKind::FakeTtl] {
            assert_eq!(plan_first_payload(http, &strat(k)), PayloadPlan::Plain);
        }
        let hello = crate::synth::synth_client_hello("discord.com");
        assert_eq!(
            plan_first_payload(&hello, &strat(StrategyKind::None)),
            PayloadPlan::Plain
        );
        assert_eq!(plan_first_payload(&[], &strat(StrategyKind::TlsRecord)), PayloadPlan::Plain);
    }
}
