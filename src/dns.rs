//! Tiny DNS wire-format helpers (query parsing, TTL extraction, query builder).

#[derive(Debug, Clone)]
pub struct DnsQuestion {
    pub id: u16,
    pub name: String,
    pub qtype: u16,
    pub qclass: u16,
}

/// Parse a DNS query. Returns `None` if the packet is not a standard single
/// question query or uses compression (queries never need it).
pub fn parse_query(buf: &[u8]) -> Option<DnsQuestion> {
    if buf.len() < 12 {
        return None;
    }
    let id = u16::from_be_bytes([buf[0], buf[1]]);
    let flags = u16::from_be_bytes([buf[2], buf[3]]);
    if flags & 0x8000 != 0 {
        return None; // response, not a query
    }
    let qdcount = u16::from_be_bytes([buf[4], buf[5]]);
    if qdcount != 1 {
        return None;
    }
    let mut p = 12usize;
    let mut labels: Vec<String> = Vec::new();
    let mut total = 0usize;
    loop {
        let len = *buf.get(p)? as usize;
        p += 1;
        if len == 0 {
            break;
        }
        if len & 0xc0 != 0 {
            return None; // compression pointer in question
        }
        total += len + 1;
        if total > 254 || p + len > buf.len() {
            return None;
        }
        let label = std::str::from_utf8(&buf[p..p + len]).ok()?;
        labels.push(label.to_ascii_lowercase());
        p += len;
    }
    if p + 4 > buf.len() {
        return None;
    }
    let qtype = u16::from_be_bytes([buf[p], buf[p + 1]]);
    let qclass = u16::from_be_bytes([buf[p + 2], buf[p + 3]]);
    if labels.is_empty() {
        return None;
    }
    Some(DnsQuestion {
        id,
        name: labels.join("."),
        qtype,
        qclass,
    })
}

/// Skip a (possibly compressed) domain name, returning the offset after it.
fn skip_name(buf: &[u8], mut p: usize) -> Option<usize> {
    let mut hops = 0;
    loop {
        let len = *buf.get(p)? as usize;
        if len == 0 {
            return Some(p + 1);
        }
        if len & 0xc0 == 0xc0 {
            // compression pointer: 2 bytes and done
            let _ = *buf.get(p + 1)?;
            return Some(p + 2);
        }
        if len & 0xc0 != 0 {
            return None;
        }
        p += 1 + len;
        if p > buf.len() {
            return None;
        }
        hops += 1;
        if hops > 128 {
            return None;
        }
    }
}

/// Minimum TTL found in the answer section (seconds). Returns 60 if unknown.
pub fn min_answer_ttl(buf: &[u8]) -> u32 {
    if buf.len() < 12 {
        return 60;
    }
    let qd = u16::from_be_bytes([buf[4], buf[5]]) as usize;
    let an = u16::from_be_bytes([buf[6], buf[7]]) as usize;
    let mut p = 12usize;
    for _ in 0..qd {
        p = match skip_name(buf, p) {
            Some(v) => v,
            None => return 60,
        };
        p += 4;
        if p > buf.len() {
            return 60;
        }
    }
    let mut min = u32::MAX;
    for _ in 0..an {
        p = match skip_name(buf, p) {
            Some(v) => v,
            None => break,
        };
        if p + 10 > buf.len() {
            break;
        }
        let ttl = u32::from_be_bytes([buf[p + 4], buf[p + 5], buf[p + 6], buf[p + 7]]);
        let rdlen = u16::from_be_bytes([buf[p + 8], buf[p + 9]]) as usize;
        p += 10 + rdlen;
        if p > buf.len() {
            break;
        }
        min = min.min(ttl);
    }
    if min == u32::MAX {
        60
    } else {
        min
    }
}

/// Build a DNS query for a single A/AAAA record (used by tests and `check`).
pub fn make_query(id: u16, name: &str, qtype: u16) -> Vec<u8> {
    let mut out = Vec::with_capacity(64);
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&0x0100u16.to_be_bytes()); // RD=1
    out.extend_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    out.extend_from_slice(&[0, 0, 0, 0, 0, 0]); // AN/NS/AR
    for label in name.trim_end_matches('.').split('.') {
        let l = label.as_bytes();
        let n = l.len().min(63);
        out.push(n as u8);
        out.extend_from_slice(&l[..n]);
    }
    out.push(0);
    out.extend_from_slice(&qtype.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes()); // IN
    out
}

/// Check that `response` answers `query` (same ID, QR=1).
pub fn is_response_to(query_id: u16, response: &[u8]) -> bool {
    response.len() >= 12
        && u16::from_be_bytes([response[0], response[1]]) == query_id
        && response[2] & 0x80 != 0
}

/// Build an empty NOERROR response for a query (no answer records). Used to
/// suppress AAAA answers so tunneled apps keep using IPv4.
pub fn empty_response(query: &[u8], q: &DnsQuestion) -> Option<Vec<u8>> {
    let qend = question_end(query)?;
    let mut out = Vec::with_capacity(qend);
    let mut header = [0u8; 12];
    header[0..2].copy_from_slice(&q.id.to_be_bytes());
    // QR=1, RD copied from query, RA=1, RCODE=0 (NOERROR).
    header[2] = 0x80 | (query[2] & 0x01);
    header[3] = 0x80;
    header[4..6].copy_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    out.extend_from_slice(&header);
    out.extend_from_slice(&query[12..qend]);
    Some(out)
}

/// Rewrite the transaction ID of a cached response.
pub fn set_id(mut response: Vec<u8>, id: u16) -> Vec<u8> {
    if response.len() >= 2 {
        response[0..2].copy_from_slice(&id.to_be_bytes());
    }
    response
}

/// Offset right after the question section of a single-question query.
fn question_end(query: &[u8]) -> Option<usize> {
    if query.len() < 12 {
        return None;
    }
    let mut p = 12usize;
    loop {
        let len = *query.get(p)? as usize;
        p += 1;
        if len == 0 {
            break;
        }
        if len & 0xc0 != 0 {
            return None;
        }
        p += len;
        if p > query.len() {
            return None;
        }
    }
    let end = p + 4;
    if end > query.len() {
        return None;
    }
    Some(end)
}

/// Build a minimal truncated (TC=1) response from a query and a full response,
/// asking the client to retry over TCP.
pub fn truncated_response(query: &[u8], response: &[u8]) -> Option<Vec<u8>> {
    if response.len() < 12 {
        return None;
    }
    let qend = question_end(query)?;
    let mut out = Vec::with_capacity(12 + (qend - 12));
    out.extend_from_slice(&response[..12]);
    // Keep the response flags, set TC (0x0200).
    out[2] |= 0x02;
    out[4..6].copy_from_slice(&1u16.to_be_bytes()); // QDCOUNT
    out[6..12].copy_from_slice(&[0, 0, 0, 0, 0, 0]); // AN/NS/AR = 0
    out.extend_from_slice(&query[12..qend]);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_query_roundtrip() {
        let q = make_query(0xabcd, "cdn.Discord.com", 1);
        let parsed = parse_query(&q).expect("query");
        assert_eq!(parsed.id, 0xabcd);
        assert_eq!(parsed.name, "cdn.discord.com");
        assert_eq!(parsed.qtype, 1);
        assert_eq!(parsed.qclass, 1);
    }

    #[test]
    fn rejects_responses_and_garbage() {
        let mut q = make_query(1, "discord.com", 1);
        q[2] |= 0x80;
        assert!(parse_query(&q).is_none());
        assert!(parse_query(&[0u8; 5]).is_none());
        assert!(parse_query(&[0u8; 12]).is_none());
    }

    #[test]
    fn ttl_extraction() {
        // Header + question + one answer with TTL 120.
        let mut msg = make_query(7, "roblox.com", 1);
        msg[2] = 0x81;
        msg[3] = 0x80;
        msg[6..8].copy_from_slice(&1u16.to_be_bytes());
        msg.extend_from_slice(&[0xc0, 0x0c]); // name pointer
        msg.extend_from_slice(&1u16.to_be_bytes()); // type A
        msg.extend_from_slice(&1u16.to_be_bytes()); // class IN
        msg.extend_from_slice(&120u32.to_be_bytes()); // TTL
        msg.extend_from_slice(&4u16.to_be_bytes()); // RDLENGTH
        msg.extend_from_slice(&[1, 2, 3, 4]);
        assert_eq!(min_answer_ttl(&msg), 120);
    }

    #[test]
    fn empty_response_answers_question() {
        let q = make_query(0x7777, "roblox.com", 28);
        let parsed = parse_query(&q).unwrap();
        let r = empty_response(&q, &parsed).expect("empty answer");
        assert!(is_response_to(0x7777, &r));
        assert_eq!(r[3] & 0x0f, 0, "NOERROR");
        assert_eq!(u16::from_be_bytes([r[4], r[5]]), 1, "QDCOUNT");
        assert_eq!(u16::from_be_bytes([r[6], r[7]]), 0, "ANCOUNT=0");
        assert_eq!(&r[12..], &q[12..]);
    }

    #[test]
    fn truncated_response_keeps_question() {
        let query = make_query(0x4242, "discord.com", 1);
        let mut resp = query.clone();
        resp[2] = 0x81;
        resp[3] = 0x80;
        resp[6..8].copy_from_slice(&1u16.to_be_bytes());
        resp.extend_from_slice(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]);
        let t = truncated_response(&query, &resp).expect("truncated");
        assert_eq!(u16::from_be_bytes([t[0], t[1]]), 0x4242);
        assert_ne!(t[2] & 0x02, 0, "TC bit set");
        assert_eq!(u16::from_be_bytes([t[6], t[7]]), 0);
        assert_eq!(&t[12..], &query[12..]);
        // Question section of the truncated answer still ends with the QTYPE/QCLASS.
        assert_eq!(&t[t.len() - 4..], &[0, 1, 0, 1]);
        assert!(is_response_to(0x4242, &t));
    }
}
