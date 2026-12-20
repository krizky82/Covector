//! HyperOS runtime wire protocol (companion <-> app and companion <-> daemon). Byte-for-byte the one in
//! `zygisk/src/main/cpp/hyos/protocol.{h,cpp}` (app side, C++) and `HyosProtocol.kt` (daemon).
//!
//! Little-endian: u32 magic "VXH2", u32 msg_type, u32 payload_len, payload. Strings are u32 len +
//! bytes (UTF-8, validated). Fds travel out-of-band (SCM_RIGHTS), one per [`ModuleEntry`].
//! A [`ModuleEntry`] is id, lib_name, config, u64 lib_offset, u64 lib_size; offset 0 means the fd *is*
//! the library, otherwise it is the module's APK and the library is the stored zip entry at
//! `[lib_offset, lib_offset + lib_size)`. Offset and size are both zero or both non-zero.
//!
//! Encoders return `None` (never a partial or oversize message) when a limit would be violated.

/// Install-time secret placeholder; customize.sh replaces every occurrence with one fresh value.
///
/// The placeholder must stay ONE literal that is only ever read through [`install_token`]. A `const`
/// string used directly lets the optimizer split a copy of it into immediates (the last byte of a
/// 49-byte path became a constant `c` in the code), which the installer's byte patching of the
/// library then cannot reach: the companion silently used a state directory that differs from the
/// daemon's in its last character.
const INSTALL_TOKEN_LITERAL: &str = "5291374ceda0aef7c5d86cd2a4f6a3ac";

/// The per-install token, opaque to the optimizer so it is always read from the patched bytes.
pub fn install_token() -> &'static str {
    std::hint::black_box(INSTALL_TOKEN_LITERAL)
}

/// `/data/adb/<token>`: the companion's state directory (sentinel/, disabled/, strikes/, scope).
/// A bare token avoids a framework-specific directory name.
pub fn state_root() -> String {
    format!("/data/adb/{}", install_token())
}

/// The daemon's socket, inside [`state_root`].
pub fn daemon_socket_path() -> String {
    format!("{}/s", state_root())
}
pub const MAGIC: u32 = 0x3248_5856; // "VXH2"
pub const MAX_MODULES: usize = 16;
pub const MAX_STR: usize = 4096;
pub const MAX_MSG: usize = 262_144;
pub const HEADER_SIZE: usize = 12;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u32)]
pub enum MsgType {
    Request = 1,
    Reply = 2,
    Done = 3,
    /// app -> companion, no payload: "Reply received and decoded, module loading begins".
    Ack = 4,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Request {
    pub uid: u32,
    pub package: String,
    pub process: String,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct ModuleEntry {
    pub id: String,
    pub lib_name: String,
    pub config: String,
    pub lib_offset: u64,
    pub lib_size: u64,
}

fn put_u32(v: &mut Vec<u8>, x: u32) {
    v.extend_from_slice(&x.to_le_bytes());
}

fn put_u64(v: &mut Vec<u8>, x: u64) {
    v.extend_from_slice(&x.to_le_bytes());
}

fn put_str(v: &mut Vec<u8>, s: &str) -> bool {
    if s.len() > MAX_STR {
        return false;
    }
    put_u32(v, s.len() as u32);
    v.extend_from_slice(s.as_bytes());
    true
}

fn frame(t: MsgType, payload: &[u8]) -> Option<Vec<u8>> {
    if payload.len() > MAX_MSG - HEADER_SIZE {
        return None;
    }
    let mut m = Vec::with_capacity(HEADER_SIZE + payload.len());
    put_u32(&mut m, MAGIC);
    put_u32(&mut m, t as u32);
    put_u32(&mut m, payload.len() as u32);
    m.extend_from_slice(payload);
    Some(m)
}

/// Bounds-checked reader.
struct Cursor<'a>(&'a [u8]);

impl<'a> Cursor<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        if self.0.len() < n {
            return None;
        }
        let (a, b) = self.0.split_at(n);
        self.0 = b;
        Some(a)
    }
    fn u32(&mut self) -> Option<u32> {
        self.take(4).map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    }
    fn u64(&mut self) -> Option<u64> {
        self.take(8).map(|b| u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]))
    }
    fn string(&mut self) -> Option<String> {
        let n = self.u32()? as usize;
        if n > MAX_STR {
            return None;
        }
        String::from_utf8(self.take(n)?.to_vec()).ok()
    }
}

/// Validates the header; on success the cursor spans exactly the payload.
fn open_frame(data: &[u8], want: MsgType) -> Option<Cursor<'_>> {
    if data.len() > MAX_MSG || data.len() < HEADER_SIZE {
        return None;
    }
    let mut c = Cursor(data);
    let magic = c.u32()?;
    let t = c.u32()?;
    let plen = c.u32()? as usize;
    if magic != MAGIC || t != want as u32 || plen != c.0.len() {
        return None;
    }
    Some(c)
}

pub fn encode_request(r: &Request) -> Option<Vec<u8>> {
    let mut p = Vec::new();
    put_u32(&mut p, r.uid);
    if !put_str(&mut p, &r.package) || !put_str(&mut p, &r.process) {
        return None;
    }
    frame(MsgType::Request, &p)
}

pub fn decode_request(data: &[u8]) -> Option<Request> {
    let mut c = open_frame(data, MsgType::Request)?;
    let r = Request { uid: c.u32()?, package: c.string()?, process: c.string()? };
    c.0.is_empty().then_some(r)
}

pub fn encode_reply(mods: &[ModuleEntry]) -> Option<Vec<u8>> {
    if mods.len() > MAX_MODULES {
        return None;
    }
    let mut p = Vec::new();
    put_u32(&mut p, mods.len() as u32);
    for m in mods {
        if !put_str(&mut p, &m.id) || !put_str(&mut p, &m.lib_name) || !put_str(&mut p, &m.config) {
            return None;
        }
        if (m.lib_offset == 0) != (m.lib_size == 0) {
            return None;
        }
        put_u64(&mut p, m.lib_offset);
        put_u64(&mut p, m.lib_size);
    }
    frame(MsgType::Reply, &p)
}

pub fn decode_reply(data: &[u8]) -> Option<Vec<ModuleEntry>> {
    let mut c = open_frame(data, MsgType::Reply)?;
    let count = c.u32()? as usize;
    if count > MAX_MODULES {
        return None;
    }
    let mut v = Vec::with_capacity(count);
    for _ in 0..count {
        let m = ModuleEntry {
            id: c.string()?,
            lib_name: c.string()?,
            config: c.string()?,
            lib_offset: c.u64()?,
            lib_size: c.u64()?,
        };
        if (m.lib_offset == 0) != (m.lib_size == 0) {
            return None;
        }
        v.push(m);
    }
    c.0.is_empty().then_some(v)
}

pub fn encode_done(module_id: &str) -> Option<Vec<u8>> {
    let mut p = Vec::new();
    if module_id.is_empty() || !put_str(&mut p, module_id) {
        return None;
    }
    frame(MsgType::Done, &p)
}

pub fn decode_done(data: &[u8]) -> Option<String> {
    let mut c = open_frame(data, MsgType::Done)?;
    let id = c.string()?;
    (!id.is_empty() && c.0.is_empty()).then_some(id)
}

pub fn encode_ack() -> Vec<u8> {
    frame(MsgType::Ack, &[]).expect("an empty frame always fits")
}

/// Strict: magic, type Ack, payload_len 0, and `data.len() == 12` exactly.
pub fn decode_ack(data: &[u8]) -> bool {
    data.len() == HEADER_SIZE && open_frame(data, MsgType::Ack).is_some_and(|c| c.0.is_empty())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tframe(t: u32, payload: &[u8]) -> Vec<u8> {
        let mut m = Vec::new();
        put_u32(&mut m, MAGIC);
        put_u32(&mut m, t);
        put_u32(&mut m, payload.len() as u32);
        m.extend_from_slice(payload);
        m
    }
    fn tstr(v: &mut Vec<u8>, s: &str) {
        put_u32(v, s.len() as u32);
        v.extend_from_slice(s.as_bytes());
    }

    #[test]
    fn request_round_trip_and_exact_bytes() {
        let r = Request { uid: 10143, package: "com.a".into(), process: "com.a:r".into() };
        let b = encode_request(&r).unwrap();
        // Same bytes as the C++ and Kotlin golden vectors.
        let exp: Vec<u8> = [
            b"VXH2".as_slice(),
            &[1, 0, 0, 0, 24, 0, 0, 0, 0x9f, 0x27, 0, 0, 5, 0, 0, 0],
            b"com.a",
            &[7, 0, 0, 0],
            b"com.a:r",
        ]
        .concat();
        assert_eq!(b, exp);
        assert_eq!(decode_request(&b), Some(r));
    }

    #[test]
    fn reply_round_trip_exact_bytes_and_offsets() {
        let e = ModuleEntry {
            id: "m".into(),
            lib_name: "l.so".into(),
            config: "".into(),
            lib_offset: 0x11_2233_4455,
            lib_size: 0x0a0b_0c0d,
        };
        let b = encode_reply(std::slice::from_ref(&e)).unwrap();
        assert_eq!(decode_reply(&b), Some(vec![e]));
        let n = b.len();
        assert_eq!(&b[n - 16..n - 8], &[0x55, 0x44, 0x33, 0x22, 0x11, 0, 0, 0]);
        assert_eq!(&b[n - 8..], &[0x0d, 0x0c, 0x0b, 0x0a, 0, 0, 0, 0]);
        // Empty reply is the bare frame with count 0.
        assert_eq!(encode_reply(&[]).unwrap(), tframe(2, &[0, 0, 0, 0]));
        assert_eq!(decode_reply(&encode_reply(&[]).unwrap()), Some(vec![]));
    }

    #[test]
    fn reply_rejects_offset_without_size_and_old_format() {
        for which in 0..2 {
            let mut p = Vec::new();
            put_u32(&mut p, 1);
            tstr(&mut p, "m");
            tstr(&mut p, "l.so");
            tstr(&mut p, "");
            put_u64(&mut p, if which == 0 { 1 } else { 0 });
            put_u64(&mut p, if which == 1 { 1 } else { 0 });
            assert_eq!(decode_reply(&tframe(2, &p)), None);
        }
        let mut p = Vec::new();
        put_u32(&mut p, 1);
        tstr(&mut p, "m");
        tstr(&mut p, "l.so");
        tstr(&mut p, "");
        assert_eq!(decode_reply(&tframe(2, &p)), None, "pre-offset format");
        let bad = ModuleEntry { id: "m".into(), lib_name: "l".into(), config: "".into(), lib_offset: 5, lib_size: 0 };
        assert_eq!(encode_reply(&[bad]), None);
    }

    #[test]
    fn install_token_is_the_shared_secret() {
        assert_eq!(install_token().len(), 32);
        assert!(state_root().ends_with(install_token()));
        assert_eq!(daemon_socket_path(), format!("{}/s", state_root()));
    }

    #[test]
    fn limits() {
        let m = ModuleEntry { id: "a".into(), lib_name: "b".into(), config: "c".into(), ..Default::default() };
        assert!(encode_reply(&vec![m.clone(); 17]).is_none());
        assert!(encode_reply(&vec![m.clone(); 16]).is_some());
        let big = ModuleEntry { config: "c".repeat(MAX_STR + 1), ..m.clone() };
        assert!(encode_reply(&[big]).is_none());
        let s = "x".repeat(MAX_STR);
        let max = ModuleEntry { id: s.clone(), lib_name: s.clone(), config: s, ..Default::default() };
        let enc = encode_reply(&vec![max; 16]).unwrap();
        assert!(enc.len() <= MAX_MSG);
        assert_eq!(decode_reply(&enc).unwrap().len(), 16);
        let mut count17 = Vec::new();
        put_u32(&mut count17, 17);
        assert_eq!(decode_reply(&tframe(2, &count17)), None);
        assert!(encode_request(&Request { uid: 1, package: "a".repeat(MAX_STR + 1), process: "p".into() }).is_none());
    }

    #[test]
    fn decoders_reject_malformed_input() {
        let r = Request { uid: 1, package: "p".into(), process: "q".into() };
        let b = encode_request(&r).unwrap();
        for n in 0..b.len() {
            assert_eq!(decode_request(&b[..n]), None, "truncated at {n}");
        }
        let mut bad = b.clone();
        bad[3] = b'1'; // old magic
        assert_eq!(decode_request(&bad), None);
        let mut wrong_type = b.clone();
        wrong_type[4] = 2;
        assert_eq!(decode_request(&wrong_type), None);
        let mut trailing = b.clone();
        trailing.push(0);
        assert_eq!(decode_request(&trailing), None);
        // payload_len disagreeing with the frame
        let mut lie = b.clone();
        lie[8] = lie[8].wrapping_add(1);
        assert_eq!(decode_request(&lie), None);
        // invalid UTF-8 in a string
        let mut p = Vec::new();
        put_u32(&mut p, 1);
        put_u32(&mut p, 1);
        p.push(0xff);
        put_u32(&mut p, 0);
        assert_eq!(decode_request(&tframe(1, &p)), None);
        // string longer than MAX_STR
        let mut p = Vec::new();
        put_u32(&mut p, 1);
        put_u32(&mut p, (MAX_STR + 1) as u32);
        p.extend(std::iter::repeat_n(b'a', MAX_STR + 1));
        put_u32(&mut p, 0);
        assert_eq!(decode_request(&tframe(1, &p)), None);
    }

    #[test]
    fn done_and_ack() {
        let d = encode_done("com.mod:lib.so").unwrap();
        assert_eq!(decode_done(&d).as_deref(), Some("com.mod:lib.so"));
        assert!(encode_done("").is_none());
        assert!(encode_done(&"a".repeat(MAX_STR + 1)).is_none());
        let mut empty = Vec::new();
        tstr(&mut empty, "");
        assert_eq!(decode_done(&tframe(3, &empty)), None);
        let mut trailing = Vec::new();
        tstr(&mut trailing, "a");
        trailing.push(1);
        assert_eq!(decode_done(&tframe(3, &trailing)), None);

        let a = encode_ack();
        assert_eq!(a, tframe(4, &[]));
        assert!(decode_ack(&a));
        let mut long = a.clone();
        long.push(0);
        assert!(!decode_ack(&long));
        assert!(!decode_ack(&a[..11]));
        assert!(!decode_ack(&tframe(3, &[])));
        assert!(!decode_ack(&tframe(4, &[0])));
    }
}
