//! C ABI shims so the C++ app-side loader can use the Rust wire codec. All allocations made here
//! are freed through the matching `vxh_free_*` calls from C++. Every entry catches panics.

use std::panic::catch_unwind;
use std::ptr;

use crate::protocol::{self, ModuleEntry, Request};

#[repr(C)]
#[derive(Clone, Copy)]
pub struct CBuffer {
    pub ptr: *mut u8,
    pub len: usize,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct CRequest {
    pub uid: u32,
    pub package: CBuffer,
    pub process: CBuffer,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct CModuleEntry {
    pub id: CBuffer,
    pub lib_name: CBuffer,
    pub config: CBuffer,
    pub lib_offset: u64,
    pub lib_size: u64,
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct CReply {
    pub modules: *mut CModuleEntry,
    pub count: usize,
}

unsafe fn bytes<'a>(ptr: *const u8, len: usize) -> &'a [u8] { unsafe {
    if len == 0 || ptr.is_null() { &[] } else { std::slice::from_raw_parts(ptr, len) }
}}

// A boxed slice, because only the length travels: a Vec rebuilt from it has to have that capacity.
fn into_buffer(v: Vec<u8>) -> CBuffer {
    let len = v.len();
    let ptr = Box::into_raw(v.into_boxed_slice()).cast::<u8>();
    CBuffer { ptr, len }
}

fn free_buffer(buf: CBuffer) {
    if !buf.ptr.is_null() {
        unsafe { drop(Vec::from_raw_parts(buf.ptr, buf.len, buf.len)) }
    }
}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_encode_request(
    uid: u32,
    pkg: *const u8,
    pkg_len: usize,
    proc: *const u8,
    proc_len: usize,
    out: *mut CBuffer,
) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| {
        let package = std::str::from_utf8(bytes(pkg, pkg_len)).ok()?.to_string();
        let process = std::str::from_utf8(bytes(proc, proc_len)).ok()?.to_string();
        let req = Request { uid, package, process };
        protocol::encode_request(&req).map(into_buffer)
    });
    match r {
        Ok(Some(b)) if !out.is_null() => { *out = b; true }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_decode_request(data: *const u8, len: usize, out: *mut CRequest) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| protocol::decode_request(bytes(data, len)));
    match r {
        Ok(Some(req)) if !out.is_null() => {
            *out = CRequest {
                uid: req.uid,
                package: into_buffer(req.package.into_bytes()),
                process: into_buffer(req.process.into_bytes()),
            };
            true
        }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_encode_reply(mods: *const CModuleEntry, count: usize, out: *mut CBuffer) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| {
        if count > protocol::MAX_MODULES || (count != 0 && mods.is_null()) { return None }
        if count == 0 {
            return protocol::encode_reply(&[]).map(into_buffer)
        }
        let mut entries = Vec::with_capacity(count);
        for m in std::slice::from_raw_parts(mods, count) {
            entries.push(ModuleEntry {
                id: std::str::from_utf8(bytes(m.id.ptr, m.id.len)).ok()?.to_string(),
                lib_name: std::str::from_utf8(bytes(m.lib_name.ptr, m.lib_name.len)).ok()?.to_string(),
                config: std::str::from_utf8(bytes(m.config.ptr, m.config.len)).ok()?.to_string(),
                lib_offset: m.lib_offset,
                lib_size: m.lib_size,
            });
        }
        protocol::encode_reply(&entries).map(into_buffer)
    });
    match r {
        Ok(Some(b)) if !out.is_null() => { *out = b; true }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_decode_reply(data: *const u8, len: usize, out: *mut CReply) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| protocol::decode_reply(bytes(data, len)));
    match r {
        Ok(Some(mods)) if !out.is_null() => {
            let mut entries = mods
                .into_iter()
                .map(|m| CModuleEntry {
                    id: into_buffer(m.id.into_bytes()),
                    lib_name: into_buffer(m.lib_name.into_bytes()),
                    config: into_buffer(m.config.into_bytes()),
                    lib_offset: m.lib_offset,
                    lib_size: m.lib_size,
                })
                .collect::<Vec<_>>();
            // Empty replies have no allocation: emit a true null pointer, not a dangling one.
            let (ptr, count) =
                if entries.is_empty() { (ptr::null_mut(), 0) }
                else { (entries.as_mut_ptr(), entries.len()) };
            std::mem::forget(entries);
            *out = CReply { modules: ptr, count };
            true
        }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_encode_done(id: *const u8, id_len: usize, out: *mut CBuffer) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| {
        let id = std::str::from_utf8(bytes(id, id_len)).ok()?;
        protocol::encode_done(id).map(into_buffer)
    });
    match r {
        Ok(Some(b)) if !out.is_null() => { *out = b; true }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_decode_done(data: *const u8, len: usize, out: *mut CBuffer) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| protocol::decode_done(bytes(data, len)).map(|s| into_buffer(s.into_bytes())));
    match r {
        Ok(Some(b)) if !out.is_null() => { *out = b; true }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_encode_ack(out: *mut CBuffer) -> bool { unsafe {
    if out.is_null() { return false }
    let r = catch_unwind(|| into_buffer(protocol::encode_ack()));
    match r {
        Ok(b) if !out.is_null() => { *out = b; true }
        _ => false,
    }
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_decode_ack(data: *const u8, len: usize) -> bool { unsafe {
    catch_unwind(|| protocol::decode_ack(bytes(data, len))).unwrap_or(false)
}}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_free_buffer(buf: CBuffer) {
    let _ = catch_unwind(|| free_buffer(buf));
}

#[unsafe(no_mangle)]
/// # Safety
/// Every pointer must be null or valid for the length passed alongside it, and any buffer or
/// reply handed back must be freed exactly once with the matching `vxh_free_*` function.
pub unsafe extern "C" fn vxh_free_reply(reply: CReply) { unsafe {
    let _ = catch_unwind(|| {
        if reply.modules.is_null() { return }
        let entries = Vec::from_raw_parts(reply.modules, reply.count, reply.count);
        for e in entries {
            free_buffer(e.id);
            free_buffer(e.lib_name);
            free_buffer(e.config);
        }
    });
}}
