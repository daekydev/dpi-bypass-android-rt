//! Synthetic TLS ClientHello builder used by unit tests.

fn push_u16(v: &mut Vec<u8>, x: usize) {
    v.extend_from_slice(&(x as u16).to_be_bytes());
}

fn push_u24(v: &mut Vec<u8>, x: usize) {
    v.push(((x >> 16) & 0xff) as u8);
    v.push(((x >> 8) & 0xff) as u8);
    v.push((x & 0xff) as u8);
}

fn extension(ext_type: u16, body: &[u8]) -> Vec<u8> {
    let mut e = Vec::with_capacity(4 + body.len());
    e.extend_from_slice(&ext_type.to_be_bytes());
    e.extend_from_slice(&(body.len() as u16).to_be_bytes());
    e.extend_from_slice(body);
    e
}

/// Build a realistic TLS 1.2/1.3 ClientHello with SNI, ALPN and key share.
pub fn synth_client_hello(host: &str) -> Vec<u8> {
    let mut exts: Vec<u8> = Vec::new();

    // server_name (0x0000)
    let host_bytes = host.as_bytes();
    let mut sni_body = Vec::new();
    push_u16(&mut sni_body, 1 + 2 + host_bytes.len());
    sni_body.push(0);
    push_u16(&mut sni_body, host_bytes.len());
    sni_body.extend_from_slice(host_bytes);
    exts.extend_from_slice(&extension(0x0000, &sni_body));

    // supported_groups (0x000a)
    let mut groups = Vec::new();
    push_u16(&mut groups, 4);
    push_u16(&mut groups, 0x001d);
    push_u16(&mut groups, 0x0017);
    exts.extend_from_slice(&extension(0x000a, &groups));

    // ec_point_formats (0x000b)
    exts.extend_from_slice(&extension(0x000b, &[1, 0]));

    // signature_algorithms (0x000d)
    let mut sigs = Vec::new();
    push_u16(&mut sigs, 8);
    for s in [0x0403usize, 0x0804, 0x0401, 0x0503] {
        push_u16(&mut sigs, s);
    }
    exts.extend_from_slice(&extension(0x000d, &sigs));

    // supported_versions (0x002b)
    exts.extend_from_slice(&extension(0x002b, &[0x02, 0x03, 0x04, 0x03, 0x03]));

    // key_share (0x0033)
    let mut ks = Vec::new();
    push_u16(&mut ks, 36);
    push_u16(&mut ks, 0x001d);
    push_u16(&mut ks, 32);
    for i in 0..32u8 {
        ks.push(i.wrapping_mul(7).wrapping_add(3));
    }
    exts.extend_from_slice(&extension(0x0033, &ks));

    // ALPN (0x0010)
    let mut alpn = Vec::new();
    let protos: [&[u8]; 2] = [b"h2", b"http/1.1"];
    let list_len: usize = protos.iter().map(|p| 1 + p.len()).sum();
    push_u16(&mut alpn, list_len);
    for p in protos {
        alpn.push(p.len() as u8);
        alpn.extend_from_slice(p);
    }
    exts.extend_from_slice(&extension(0x0010, &alpn));

    let mut body = Vec::new();
    body.extend_from_slice(&[0x03, 0x03]);
    for i in 0..32u8 {
        body.push(i.wrapping_mul(13).wrapping_add(1));
    }
    body.push(32);
    for i in 0..32u8 {
        body.push(i ^ 0x5a);
    }
    let suites: [u16; 6] = [0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f, 0xc030];
    push_u16(&mut body, suites.len() * 2);
    for s in suites {
        body.extend_from_slice(&s.to_be_bytes());
    }
    body.extend_from_slice(&[1, 0]);
    push_u16(&mut body, exts.len());
    body.extend_from_slice(&exts);

    let mut hs = Vec::new();
    hs.push(0x01);
    push_u24(&mut hs, body.len());
    hs.extend_from_slice(&body);

    let mut record = Vec::new();
    record.push(0x16);
    record.extend_from_slice(&[0x03, 0x01]);
    push_u16(&mut record, hs.len());
    record.extend_from_slice(&hs);
    record
}
