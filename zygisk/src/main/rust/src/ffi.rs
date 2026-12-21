//! The Zygisk Next companion entry points (`zn_companion_module`, see `zygisk_next_api.h`).
//!
//! The provider calls `onModuleConnected` synchronously from its single poll loop, so it must return
//! quickly: it duplicates the connection fd (the provider closes `fd` as soon as the callback returns,
//! whatever the header says; a detached handler reading the original would get EBADF) and hands the
//! copy to [`conn::handle_connection_async`], which owns it from then on. No panic may cross this
//! boundary.

use std::os::fd::RawFd;
use std::panic::catch_unwind;

use crate::env::Env;
use crate::log::{error, info};
use crate::{conn, sys};

/// `ZYGISK_NEXT_API_VERSION` of the header this was written against.
pub const TARGET_API_VERSION: i32 = 4;

#[repr(C)]
pub struct ZygiskNextCompanionModule {
    pub target_api_version: i32,
    pub on_companion_loaded: extern "C" fn(),
    pub on_module_connected: extern "C" fn(fd: i32),
}

extern "C" fn on_companion_loaded() {
    let _ = catch_unwind(|| info("hyos companion loaded (rust)"));
}

extern "C" fn on_module_connected(fd: i32) {
    let r = catch_unwind(|| connected(fd));
    if r.is_err() {
        error("companion: panic while dispatching connection");
    }
}

fn connected(fd: RawFd) {
    let Some(own) = sys::dup_cloexec(fd) else {
        error("companion: cannot duplicate connection fd");
        return;
    };
    conn::handle_connection_async(own, Env::production_shared());
}

#[unsafe(no_mangle)]
#[used]
pub static zn_companion_module: ZygiskNextCompanionModule = ZygiskNextCompanionModule {
    target_api_version: TARGET_API_VERSION,
    on_companion_loaded,
    on_module_connected,
};
