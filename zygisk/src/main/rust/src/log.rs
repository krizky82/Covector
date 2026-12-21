//! Logging: `__android_log_write` with tag "CovectorHyos" on Android; collected in memory in tests.

pub const INFO: i32 = 4;
pub const WARN: i32 = 5;
pub const ERROR: i32 = 6;

#[cfg(target_os = "android")]
pub fn log(prio: i32, msg: &str) {
    use std::ffi::CString;
    unsafe extern "C" {
        fn __android_log_write(prio: i32, tag: *const std::os::raw::c_char, text: *const std::os::raw::c_char) -> i32;
    }
    // Interior NULs cannot occur in our messages, but never panic on one.
    let text = CString::new(msg.replace('\0', "?")).unwrap_or_default();
    // Read the patched bytes through the shared accessor so the optimizer cannot bake a stale
    // placeholder literal into the code.
    let tag = CString::new(crate::protocol::install_token()).unwrap_or_default();
    unsafe { __android_log_write(prio, tag.as_ptr(), text.as_ptr()) };
}

#[cfg(not(target_os = "android"))]
pub fn log(_prio: i32, _msg: &str) {}

pub fn info(msg: &str) {
    log(INFO, msg)
}
pub fn warn(msg: &str) {
    log(WARN, msg)
}
pub fn error(msg: &str) {
    log(ERROR, msg)
}
