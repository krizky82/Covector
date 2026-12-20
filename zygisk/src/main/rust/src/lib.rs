//! Root companion of the Vector HyperOS runtime, loaded by the Zygisk Next provider in its companion
//! process. See `docs/superpowers/notes/` for the design; behaviour is documented on each module.

pub mod c_api;
pub mod conn;
pub mod elf;
pub mod env;
pub mod ffi;
pub mod log;
pub mod protocol;
pub mod scope;
pub mod state;
pub mod sys;

/// True when `s` is safe as a single path component (non-empty, no '/', no "..", not ".", no NUL).
pub fn safe_component(s: &str) -> bool {
    !(s.is_empty() || s == "." || s.contains('/') || s.contains("..") || s.contains('\0'))
}

/// True for regular app uids: excludes system uids (< 10000), app-zygote/isolated (90000-99999)
/// and 1037.
pub fn is_target_uid(uid: u32) -> bool {
    let app_id = uid % 100_000;
    !(app_id < 10_000 || (90_000..=99_999).contains(&app_id) || app_id == 1037)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn safe_component_cases() {
        for ok in ["com.a", "com.a:lib.so", "a-b_c", "x.y"] {
            assert!(safe_component(ok), "{ok}");
        }
        for bad in ["", ".", "..", "a/b", "/a", "a/", "a..b", "a\0b"] {
            assert!(!safe_component(bad), "{bad:?}");
        }
    }

    #[test]
    fn target_uids() {
        assert!(is_target_uid(10_000) && is_target_uid(10_143) && is_target_uid(1_010_143));
        assert!(!is_target_uid(0) && !is_target_uid(1000) && !is_target_uid(9_999));
        assert!(!is_target_uid(90_000) && !is_target_uid(99_999) && !is_target_uid(1_090_001));
        assert!(!is_target_uid(1037) && !is_target_uid(101_037));
    }
}
