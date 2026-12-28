//! TLS ClientHello inspection: SNI extraction, SNI rewrite and record splitting.

#[derive(Debug, Clone)]
pub struct SniInfo {
    pub host: String,
    /// Offset of the hostname inside the TCP payload.
    pub host_offset: usize,
    pub host_len: usize,
    /// Payload offsets of the length fields that must be patched when the
    /// hostname length changes.
    pub host_len_field: usize,
    pub list_len_field: usize,
    pub ext_len_field: usize,
    pub exts_len_field: usize,
    pub hs_len_field: usize,
    pub record_len_field: usize,
    pub record_len: usize,
}

fn be16(b: &[u8], off: usize) -> Option<usize> {
    let hi = *b.get(off)? as usize;
    let lo = *b.get(off + 1)? as usize;
    Some((hi << 8) | lo)
}

fn be24(b: &[u8], off: usize) -> Option<usize> {
    let a = *b.get(off)? as usize;
    let b1 = *b.get(off + 1)? as usize;
    let c = *b.get(off + 2)? as usize;
    Some((a << 16) | (b1 << 8) | c)
}

/// Returns SNI information when `payload` starts with a TLS ClientHello
/// record that contains a server_name extension.
pub fn parse_client_hello(payload: &[u8]) -> Option<SniInfo> {
    let b = payload;
    if b.len() < 9 {
        return None;
    }
    if b[0] != 0x16 {
        return None;
    }
    if b[1] != 0x03 || b[2] > 0x04 {
        return None;
    }
    let record_len = be16(b, 3)?;
    if record_len < 4 {
        return None;
    }
    if b[5] != 0x01 {
        return None;
    }
    let hs_len = be24(b, 6)?;
    if hs_len < 38 {
        return None;
    }

    let mut p = 9usize;
    if b.len() < p + 2 + 32 + 1 {
        return None;
    }
    p += 2 + 32;
    let sid_len = b[p] as usize;
    p += 1;
    if b.len() < p + sid_len + 2 {
        return None;
    }
    p += sid_len;
    let cs_len = be16(b, p)?;
    if cs_len == 0 || cs_len % 2 != 0 {
        return None;
    }
    p += 2;
    if b.len() < p + cs_len + 1 {
        return None;
    }
    p += cs_len;
    let comp_len = b[p] as usize;
    p += 1;
    if b.len() < p + comp_len + 2 {
        return None;
    }
    p += comp_len;
    let exts_len_field = p;
    let exts_total = be16(b, p)?;
    p += 2;
    let exts_end = (p + exts_total).min(b.len());
    if exts_total == 0 {
        return None;
    }
    while p + 4 <= exts_end {
        let etype = be16(b, p)?;
        let elen = be16(b, p + 2)?;
        let ebody = p + 4;
        if etype == 0x0000 {
            let list_len = be16(b, ebody)?;
            if list_len < 5 {
                return None;
            }
            let q_end = (ebody + 2 + list_len).min(b.len());
            let mut q = ebody + 2;
            while q + 3 <= q_end {
                let ntype = b[q];
                let nlen = be16(b, q + 1)?;
                let host_offset = q + 3;
                if ntype == 0 {
                    if nlen == 0 || b.len() < host_offset + nlen {
                        return None;
                    }
                    let host = std::str::from_utf8(&b[host_offset..host_offset + nlen])
                        .ok()?
                        .to_ascii_lowercase();
                    if host.is_empty() || host.len() > 253 {
                        return None;
                    }
                    return Some(SniInfo {
                        host,
                        host_offset,
                        host_len: nlen,
                        host_len_field: q + 1,
                        list_len_field: ebody,
                        ext_len_field: p + 2,
                        exts_len_field,
                        hs_len_field: 6,
                        record_len_field: 3,
                        record_len,
                    });
                }
                q += 3 + nlen;
            }
            return None;
        }
        if b.len() < ebody + elen {
            break;
        }
        p = ebody + elen;
    }
    None
}

fn patch_u16(out: &mut [u8], off: usize, old: usize, delta: i64) -> Option<()> {
    let n = old as i64 + delta;
    if !(0..=0xffff).contains(&n) {
        return None;
    }
    out.get_mut(off..off + 2)?
        .copy_from_slice(&(n as u16).to_be_bytes());
    Some(())
}

/// Rewrite the SNI hostname and all dependent TLS length fields.
/// The payload length changes by `new_host.len() - old_host.len()`.
pub fn rewrite_sni(payload: &[u8], sni: &SniInfo, new_host: &str) -> Option<Vec<u8>> {
    let new_host = new_host.to_ascii_lowercase();
    let nl = new_host.len();
    if nl == 0 || nl > 253 {
        return None;
    }
    if !new_host
        .bytes()
        .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'.')
    {
        return None;
    }
    if payload.len() < sni.host_offset + sni.host_len {
        return None;
    }
    if nl == sni.host_len {
        let mut out = payload.to_vec();
        out[sni.host_offset..sni.host_offset + nl].copy_from_slice(new_host.as_bytes());
        return Some(out);
    }
    let delta = nl as i64 - sni.host_len as i64;
    let new_len = payload.len() as i64 + delta;
    if new_len <= 0 || new_len > 16384 {
        return None;
    }

    let old_host_len = be16(payload, sni.host_len_field)?;
    let old_list_len = be16(payload, sni.list_len_field)?;
    let old_ext_len = be16(payload, sni.ext_len_field)?;
    let old_exts_len = be16(payload, sni.exts_len_field)?;
    let old_hs_len = be24(payload, sni.hs_len_field)?;
    let old_record_len = be16(payload, sni.record_len_field)?;

    let mut out = Vec::with_capacity(new_len as usize);
    out.extend_from_slice(&payload[..sni.host_offset]);
    out.extend_from_slice(new_host.as_bytes());
    out.extend_from_slice(&payload[sni.host_offset + sni.host_len..]);

    patch_u16(&mut out, sni.host_len_field, old_host_len, delta)?;
    patch_u16(&mut out, sni.list_len_field, old_list_len, delta)?;
    patch_u16(&mut out, sni.ext_len_field, old_ext_len, delta)?;
    patch_u16(&mut out, sni.exts_len_field, old_exts_len, delta)?;
    patch_u16(&mut out, sni.record_len_field, old_record_len, delta)?;

    let hs = old_hs_len as i64 + delta;
    if !(0..=0xffffff).contains(&hs) {
        return None;
    }
    let hs = hs as usize;
    let off = sni.hs_len_field;
    out[off] = ((hs >> 16) & 0xff) as u8;
    out[off + 1] = ((hs >> 8) & 0xff) as u8;
    out[off + 2] = (hs & 0xff) as u8;
    Some(out)
}

/// Fill `n` bytes with dot separated labels of 'a' (1..=4 chars, no leading,
/// trailing or double dots).
fn fill_labels(n: usize) -> String {
    let mut s = String::with_capacity(n);
    let mut left = n;
    while left > 0 {
        if !s.is_empty() {
            s.push('.');
            left -= 1;
        }
        let mut take = left.min(4);
        if left - take == 1 {
            take = left - 2;
        }
        if take == 0 {
            take = 1;
        }
        for _ in 0..take {
            s.push('a');
        }
        left -= take;
    }
    s
}

/// Generate a harmless hostname of exactly `len` bytes.
pub fn fake_host_like(len: usize) -> String {
    if len == 0 {
        return String::new();
    }
    if len >= 6 {
        let host = format!("{}.com", fill_labels(len - 4));
        if host.len() == len {
            return host;
        }
        return "a".repeat(len);
    }
    let s = fill_labels(len);
    if s.len() == len {
        s
    } else {
        "a".repeat(len)
    }
}

/// Split the first TLS record of `payload` into two valid TLS records at
/// payload offset `cut` (which must lie inside the handshake data).
///
/// TLS allows one handshake message (the ClientHello) to span several
/// records, so servers accept this. A DPI that only parses the first record
/// sees a truncated SNI.
///
/// Bytes after the first record (if any) are appended to the second part
/// unchanged. The concatenated bytes received by the server are identical to
/// the original stream for TLS, except for the two extra record headers.
pub fn split_into_records(payload: &[u8], sni: &SniInfo, cut: usize) -> Option<(Vec<u8>, Vec<u8>)> {
    if payload.len() < 5 {
        return None;
    }
    let record_end = 5 + sni.record_len;
    if record_end > payload.len() || cut <= 5 || cut >= record_end {
        return None;
    }
    let len1 = cut - 5;
    let len2 = record_end - cut;
    if len1 == 0 || len2 == 0 || len1 > 16384 || len2 > 16384 {
        return None;
    }
    let ver = [payload[1], payload[2]];
    let mut rec1 = Vec::with_capacity(5 + len1);
    rec1.push(0x16);
    rec1.extend_from_slice(&ver);
    rec1.extend_from_slice(&(len1 as u16).to_be_bytes());
    rec1.extend_from_slice(&payload[5..cut]);

    let mut rec2 = Vec::with_capacity(5 + len2 + (payload.len() - record_end));
    rec2.push(0x16);
    rec2.extend_from_slice(&ver);
    rec2.extend_from_slice(&(len2 as u16).to_be_bytes());
    rec2.extend_from_slice(&payload[cut..record_end]);
    rec2.extend_from_slice(&payload[record_end..]);
    Some((rec1, rec2))
}

/// Reassemble the handshake bytes of a stream that may contain several TLS
/// records (used by tests and by the `tlsrec` verification logic).
pub fn handshake_bytes_from_records(stream: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut p = 0usize;
    while p < stream.len() {
        if p + 5 > stream.len() {
            return None;
        }
        if stream[p] != 0x16 || stream[p + 1] != 0x03 {
            return None;
        }
        let len = u16::from_be_bytes([stream[p + 3], stream[p + 4]]) as usize;
        if p + 5 + len > stream.len() {
            return None;
        }
        out.extend_from_slice(&stream[p + 5..p + 5 + len]);
        p += 5 + len;
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_synth_hello() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let sni = parse_client_hello(&hello).expect("sni");
        assert_eq!(sni.host, "discord.com");
        assert_eq!(&hello[sni.host_offset..sni.host_offset + sni.host_len], b"discord.com");
        assert_eq!(sni.host_len, 11);
    }

    #[test]
    fn rejects_non_tls() {
        assert!(parse_client_hello(b"GET / HTTP/1.1\r\nHost: discord.com\r\n\r\n").is_none());
        assert!(parse_client_hello(&[]).is_none());
        assert!(parse_client_hello(&[0x16, 0x03, 0x01, 0x00, 0x05, 0x01, 0, 0, 1, 0, 0]).is_none());
    }

    #[test]
    fn rewrite_changes_lengths_consistently() {
        for real in ["discord.com", "roblox.com", "a.io", "very-long-subdomain.example.org"] {
            let hello = crate::synth::synth_client_hello(real);
            let sni = parse_client_hello(&hello).unwrap();
            for fake in ["www.microsoft.com", "x.co", "cdn.example.net"] {
                let out = rewrite_sni(&hello, &sni, fake).unwrap();
                assert_eq!(out.len(), hello.len() - real.len() + fake.len());
                let sni2 = parse_client_hello(&out).expect("re-parse");
                assert_eq!(sni2.host, fake);
                assert_eq!(be16(&out, 3).unwrap(), out.len() - 5, "record length");
                assert_eq!(be24(&out, 6).unwrap(), out.len() - 9, "handshake length");
            }
        }
    }

    #[test]
    fn partial_hello_still_yields_sni() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let cut = &hello[..180];
        let sni = parse_client_hello(cut).expect("partial sni");
        assert_eq!(sni.host, "discord.com");
    }

    #[test]
    fn fake_host_lengths_are_exact_and_valid() {
        for len in 1..=80 {
            let h = fake_host_like(len);
            assert_eq!(h.len(), len, "len {len}");
            assert!(!h.starts_with('.') && !h.ends_with('.') && !h.contains(".."), "{h}");
            for label in h.split('.') {
                assert!(!label.is_empty() && label.len() <= 63, "{h}");
            }
        }
    }

    #[test]
    fn record_split_keeps_handshake_and_hides_sni() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let sni = parse_client_hello(&hello).unwrap();
        let cut = sni.host_offset + sni.host_len / 2;
        let (rec1, rec2) = split_into_records(&hello, &sni, cut).unwrap();
        // Both parts are complete TLS records.
        assert_eq!(rec1[0], 0x16);
        assert_eq!(rec2[0], 0x16);
        assert_eq!(u16::from_be_bytes([rec1[3], rec1[4]]) as usize, rec1.len() - 5);
        assert_eq!(u16::from_be_bytes([rec2[3], rec2[4]]) as usize, rec2.len() - 5);
        // First record does not contain the full hostname and is not a parseable ClientHello.
        assert!(!rec1.windows(11).any(|w| w == b"discord.com"));
        assert!(parse_client_hello(&rec1).is_none());
        // The server reassembles the handshake byte stream to the original one.
        let mut stream = rec1.clone();
        stream.extend_from_slice(&rec2);
        let hs = handshake_bytes_from_records(&stream).unwrap();
        assert_eq!(hs, &hello[5..]);
        // Original bytes (handshake) are preserved exactly.
        assert_eq!(&hs[..], &hello[5..]);
    }

    #[test]
    fn record_split_handles_trailing_bytes() {
        let mut hello = crate::synth::synth_client_hello("roblox.com");
        let sni = parse_client_hello(&hello).unwrap();
        hello.extend_from_slice(&[0xde, 0xad, 0xbe, 0xef]);
        let cut = sni.host_offset + 3;
        let (rec1, rec2) = split_into_records(&hello, &sni, cut).unwrap();
        let mut stream = rec1;
        stream.extend_from_slice(&rec2);
        assert!(stream.ends_with(&[0xde, 0xad, 0xbe, 0xef]));
        let hs = handshake_bytes_from_records(&stream[..stream.len() - 4]).unwrap();
        assert_eq!(hs.len(), 5 + sni.record_len - 5);
    }

    #[test]
    fn record_split_rejects_bad_cut() {
        let hello = crate::synth::synth_client_hello("discord.com");
        let sni = parse_client_hello(&hello).unwrap();
        assert!(split_into_records(&hello, &sni, 5).is_none());
        assert!(split_into_records(&hello, &sni, 0).is_none());
        assert!(split_into_records(&hello, &sni, hello.len()).is_none());
    }
}
