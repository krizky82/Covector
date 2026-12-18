//! Crash-safety state under `<state_dir>`: sentinels, disabled markers, strike counts.
//!
//! Layout: `sentinel/<pkg>/<moduleId>` holds `"<pid> <written_ms> <index>\n"` (index = position in
//! the reply; the older `"<pid> <ms>"` form is still read), `disabled/<pkg>/<moduleId>` is an empty
//! marker, `strikes/<pkg>` holds a decimal count. Re-enabling a module (manager toggle) makes the
//! daemon delete `disabled/*/<moduleId>`.
//!
//! Nothing here ever disables a module wholesale: blame always lands on at most one module, the first
//! unfinished one in reply order (modules load strictly in that order and each reports done before
//! the next starts, so only that one can have hung or crashed).

use std::collections::BTreeMap;
use std::fs;
use std::io::Write;
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

use crate::log::{info, warn};
use crate::safe_component;

/// Consecutive early deaths (with an unfinished module) that disable the first unfinished module.
pub const STRIKE_LIMIT: i32 = 3;

pub fn sentinel_path(dir: &Path, pkg: &str, id: &str) -> PathBuf {
    dir.join("sentinel").join(pkg).join(id)
}
pub fn disabled_path(dir: &Path, pkg: &str, id: &str) -> PathBuf {
    dir.join("disabled").join(pkg).join(id)
}
fn strikes_path(dir: &Path, pkg: &str) -> PathBuf {
    dir.join("strikes").join(pkg)
}

/// `mkdir -p` (0700) of `dir/<comps...>`; refuses symlinks along the way below `dir` itself.
fn ensure_dirs(dir: &Path, comps: &[&str]) -> bool {
    if fs::DirBuilder::new().recursive(true).mode(0o700).create(dir).is_err() {
        return false;
    }
    let mut cur = dir.to_path_buf();
    for c in comps {
        cur.push(c);
        match fs::DirBuilder::new().mode(0o700).create(&cur) {
            Ok(()) => {}
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                match fs::symlink_metadata(&cur) {
                    Ok(m) if m.is_dir() => {}
                    _ => return false,
                }
            }
            Err(_) => return false,
        }
    }
    true
}

fn write_small(p: &Path, content: &str) -> bool {
    let mut o = fs::OpenOptions::new();
    o.write(true).create(true).truncate(true).mode(0o600).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC);
    match o.open(p) {
        Ok(mut f) => f.write_all(content.as_bytes()).is_ok(),
        Err(_) => false,
    }
}

/// Reads at most 64 bytes of a small state file (no symlinks).
fn read_small(p: &Path) -> Option<String> {
    use std::io::Read;
    let mut o = fs::OpenOptions::new();
    o.read(true).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC);
    let mut f = o.open(p).ok()?;
    let mut buf = [0u8; 64];
    let n = f.read(&mut buf).ok()?;
    Some(String::from_utf8_lossy(&buf[..n]).into_owned())
}

pub fn path_exists(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok()
}

pub fn mark_disabled(dir: &Path, pkg: &str, id: &str) -> bool {
    if !safe_component(pkg) || !safe_component(id) {
        return false;
    }
    if !ensure_dirs(dir, &["disabled", pkg]) {
        return false;
    }
    let ok = write_small(&disabled_path(dir, pkg, id), "");
    warn(&format!("disabled module {id} for {pkg}"));
    ok
}

/// Parsed sentinel: `(pid, written_ms, index)`; `index` is -1 for the old two-field form.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Sentinel {
    pub pid: i32,
    pub ms: i64,
    pub index: i32,
}

/// Strict parse of `"<pid> <ms>"` or `"<pid> <ms> <index>"`, optionally followed by ONE `\n`:
/// unsigned decimal digits separated by single spaces, nothing else. pid in 1..=i32::MAX.
pub fn parse_sentinel(s: &str) -> Option<Sentinel> {
    struct R<'a> {
        b: &'a [u8],
        pos: usize,
    }
    impl R<'_> {
        /// 1..=max_digits decimal digits at the cursor.
        fn num(&mut self, max_digits: usize) -> Option<i64> {
            let start = self.pos;
            let mut v: i64 = 0;
            while self.pos < self.b.len() && self.b[self.pos].is_ascii_digit() {
                if self.pos - start >= max_digits {
                    return None;
                }
                v = v * 10 + i64::from(self.b[self.pos] - b'0');
                self.pos += 1;
            }
            (self.pos != start).then_some(v)
        }
        fn eat(&mut self, c: u8) -> bool {
            let hit = self.b.get(self.pos) == Some(&c);
            if hit {
                self.pos += 1;
            }
            hit
        }
    }
    let mut r = R { b: s.as_bytes(), pos: 0 };
    let a = r.num(10)?;
    if a <= 0 || a > i64::from(i32::MAX) || !r.eat(b' ') {
        return None;
    }
    let ms = r.num(18)?;
    let index = if r.eat(b' ') { r.num(9)? } else { -1 };
    r.eat(b'\n');
    (r.pos == r.b.len()).then_some(Sentinel { pid: a as i32, ms, index: index as i32 })
}

pub fn write_sentinel(dir: &Path, pkg: &str, id: &str, pid: i32, written_ms: i64, index: usize) -> bool {
    ensure_dirs(dir, &["sentinel", pkg]) && write_small(&sentinel_path(dir, pkg, id), &format!("{pid} {written_ms} {index}\n"))
}

/// True while `sentinel/<pkg>/<id>` exists and was written for `pid` (module not finished yet).
pub fn sentinel_owned_by(dir: &Path, pkg: &str, id: &str, pid: i32) -> bool {
    read_small(&sentinel_path(dir, pkg, id)).and_then(|s| parse_sentinel(&s)).is_some_and(|s| s.pid == pid)
}

/// Removes the sentinel only if it was written for `pid` (another process of the package may have
/// overwritten it since).
pub fn clear_sentinel(dir: &Path, pkg: &str, id: &str, pid: i32) {
    if sentinel_owned_by(dir, pkg, id, pid) {
        let _ = fs::remove_file(sentinel_path(dir, pkg, id));
    }
}

/// Turns leftover sentinels of `pkg` into a disabled marker for the module that was running when its
/// process died: of one run's leftovers only the FIRST in reply order (smallest recorded index) can be
/// the culprit; the later ones never started and just lose their sentinel. Runs are grouped by
/// `(writer pid, written_ms)` so a reused pid does not merge two runs; unparsable files form one group.
/// If any member of a group lacks a usable index, the lexicographically smallest id is blamed.
/// A sentinel whose writer is alive, is not the connecting process and is younger than
/// `in_progress_ms` belongs to a concurrent process still loading: it is left alone.
pub fn process_leftover_sentinels(
    dir: &Path,
    pkg: &str,
    peer_pid: i32,
    now_ms: i64,
    in_progress_ms: i64,
    pid_alive: &dyn Fn(i32) -> bool,
) {
    let sdir = dir.join("sentinel").join(pkg);
    let Ok(rd) = fs::read_dir(&sdir) else { return };
    let names: Vec<String> = rd.filter_map(|e| e.ok()).filter_map(|e| e.file_name().into_string().ok()).take(256).collect();
    // (writer pid, written_ms) -> (id, index); (0, 0) collects unparsable files.
    let mut runs: BTreeMap<(i32, i64), Vec<(String, i32)>> = BTreeMap::new();
    for id in names {
        let path = sdir.join(&id);
        if !safe_component(&id) {
            let _ = fs::remove_file(&path);
            continue;
        }
        let parsed = read_small(&path).and_then(|s| parse_sentinel(&s));
        if let Some(s) = parsed {
            let age = now_ms - s.ms;
            if s.pid != peer_pid && age >= 0 && age < in_progress_ms && pid_alive(s.pid) {
                continue;
            }
        }
        let (key, index) = match parsed {
            Some(s) => ((s.pid, s.ms), s.index),
            None => ((0, 0), -1),
        };
        runs.entry(key).or_default().push((id, index));
    }
    for left in runs.values() {
        let ordered = left.iter().all(|(_, i)| *i >= 0);
        let first = left
            .iter()
            .min_by(|a, b| if ordered { (a.1, &a.0).cmp(&(b.1, &b.0)) } else { a.0.cmp(&b.0) })
            .map(|l| l.0.clone());
        for (id, _) in left {
            if Some(id) == first.as_ref() {
                warn(&format!("leftover sentinel {pkg}/{id} (first unfinished{})", if ordered { "" } else { ", by id" }));
                mark_disabled(dir, pkg, id);
            } else {
                info(&format!("leftover sentinel {pkg}/{id}: never started, not blamed"));
            }
            let _ = fs::remove_file(sdir.join(id));
        }
    }
}

/// Of `ids` (reply order), the modules whose sentinel for `pid` is still there have not finished
/// init. Only the first is blamed (disabled); the rest never started and just lose their sentinel.
/// Returns the blamed id, if any.
pub fn blame_first_unfinished(dir: &Path, pkg: &str, pid: i32, ids: &[String]) -> Option<String> {
    let mut blamed = None;
    for id in ids {
        if !safe_component(id) || !sentinel_owned_by(dir, pkg, id, pid) {
            continue;
        }
        if blamed.is_none() {
            blamed = Some(id.clone());
            mark_disabled(dir, pkg, id);
        }
        clear_sentinel(dir, pkg, id, pid);
    }
    blamed
}

static STRIKES: Mutex<()> = Mutex::new(());

fn read_strikes(dir: &Path, pkg: &str) -> i32 {
    read_small(&strikes_path(dir, pkg))
        .and_then(|s| s.trim().parse::<i64>().ok())
        .filter(|v| (0..=1000).contains(v))
        .map_or(0, |v| v as i32)
}

/// An early death only counts as a strike if some module of this connection is still unfinished (its
/// sentinel is there and still names `pid`). Nothing unfinished means nobody can be blamed: then no
/// strike is counted and the count resets. On the [`STRIKE_LIMIT`]-th strike only the first
/// unfinished module is disabled; the later ones' sentinels are dropped.
pub fn add_strike(dir: &Path, pkg: &str, pid: i32, ids: &[String]) {
    let _g = STRIKES.lock().unwrap_or_else(|e| e.into_inner());
    let unfinished = ids.iter().any(|id| safe_component(id) && sentinel_owned_by(dir, pkg, id, pid));
    if !unfinished {
        info(&format!("early death of {pkg}: no unfinished module, not a strike"));
        let _ = fs::remove_file(strikes_path(dir, pkg));
        return;
    }
    let n = read_strikes(dir, pkg) + 1;
    warn(&format!("early death of {pkg} (strike {n})"));
    if n >= STRIKE_LIMIT {
        blame_first_unfinished(dir, pkg, pid, ids); // may find nothing if it raced: then no marker
        let _ = fs::remove_file(strikes_path(dir, pkg));
        return;
    }
    if ensure_dirs(dir, &["strikes"]) {
        write_small(&strikes_path(dir, pkg), &format!("{n}\n"));
    }
}

pub fn clear_strikes(dir: &Path, pkg: &str) {
    let _g = STRIKES.lock().unwrap_or_else(|e| e.into_inner());
    let _ = fs::remove_file(strikes_path(dir, pkg));
}

#[cfg(test)]
pub(crate) mod testutil {
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicU32, Ordering};

    pub fn new_state_dir() -> PathBuf {
        static N: AtomicU32 = AtomicU32::new(0);
        let p = std::env::temp_dir().join(format!("vxh-rs-test-{}-{}", std::process::id(), N.fetch_add(1, Ordering::SeqCst)));
        let _ = std::fs::remove_dir_all(&p);
        std::fs::create_dir_all(&p).unwrap();
        p
    }
}

#[cfg(test)]
mod tests {
    use super::testutil::new_state_dir;
    use super::*;

    #[test]
    fn parse_sentinel_is_strict() {
        let s = |pid, ms, index| Some(Sentinel { pid, ms, index });
        assert_eq!(parse_sentinel("123 456 7\n"), s(123, 456, 7));
        assert_eq!(parse_sentinel("123 456 7"), s(123, 456, 7));
        assert_eq!(parse_sentinel("123 456\n"), s(123, 456, -1));
        assert_eq!(parse_sentinel("123 456"), s(123, 456, -1));
        for bad in ["", " 1 2", "1  2", "1 2 ", "1 2 3 4", "-1 2", "0 5", "2147483648 5", "1 2\n\n", "1 2\n ", "a 2", "1 b", "1 2 x", "12345678901 1", "1 2 1234567890"] {
            assert_eq!(parse_sentinel(bad), None, "{bad:?}");
        }
    }

    #[test]
    fn sentinel_write_owner_and_clear() {
        let d = new_state_dir();
        assert!(write_sentinel(&d, "com.a", "m1", 42, 1000, 0));
        assert_eq!(fs::read_to_string(sentinel_path(&d, "com.a", "m1")).unwrap(), "42 1000 0\n");
        assert!(sentinel_owned_by(&d, "com.a", "m1", 42));
        assert!(!sentinel_owned_by(&d, "com.a", "m1", 43));
        clear_sentinel(&d, "com.a", "m1", 43); // someone else's: untouched
        assert!(path_exists(&sentinel_path(&d, "com.a", "m1")));
        clear_sentinel(&d, "com.a", "m1", 42);
        assert!(!path_exists(&sentinel_path(&d, "com.a", "m1")));
    }

    #[test]
    fn mark_disabled_refuses_unsafe_names() {
        let d = new_state_dir();
        assert!(!mark_disabled(&d, "..", "m"));
        assert!(!mark_disabled(&d, "com.a", "a/b"));
        assert!(mark_disabled(&d, "com.a", "com.m:lib.so"));
        assert!(path_exists(&disabled_path(&d, "com.a", "com.m:lib.so")));
    }

    fn write_raw(d: &Path, pkg: &str, id: &str, text: &str) {
        assert!(ensure_dirs(d, &["sentinel", pkg]));
        fs::write(sentinel_path(d, pkg, id), text).unwrap();
    }
    fn dead(_: i32) -> bool {
        false
    }

    #[test]
    fn leftover_only_first_in_reply_order_is_disabled() {
        let d = new_state_dir();
        write_raw(&d, "com.a", "z-first", "9 1000 0\n");
        write_raw(&d, "com.a", "a-second", "9 1000 1\n");
        write_raw(&d, "com.a", "m-third", "9 1000 2\n");
        process_leftover_sentinels(&d, "com.a", 77, 5000, 30000, &dead);
        assert!(path_exists(&disabled_path(&d, "com.a", "z-first")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "a-second")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "m-third")));
        assert!(fs::read_dir(d.join("sentinel/com.a")).unwrap().next().is_none());
    }

    #[test]
    fn leftover_without_index_falls_back_to_smallest_id() {
        let d = new_state_dir();
        write_raw(&d, "com.a", "b", "9 1000\n");
        write_raw(&d, "com.a", "a", "9 1000 1\n");
        process_leftover_sentinels(&d, "com.a", 77, 5000, 30000, &dead);
        assert!(path_exists(&disabled_path(&d, "com.a", "a")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "b")));
    }

    #[test]
    fn leftover_runs_are_grouped_by_pid_and_time() {
        let d = new_state_dir();
        // two different writer pids, and the same pid at two different times: each run blames its own first
        write_raw(&d, "com.a", "r1-a", "9 1000 0\n");
        write_raw(&d, "com.a", "r1-b", "9 1000 1\n");
        write_raw(&d, "com.a", "r2-a", "9 2000 0\n");
        write_raw(&d, "com.a", "r2-b", "9 2000 1\n");
        write_raw(&d, "com.a", "r3-a", "11 1000 0\n");
        process_leftover_sentinels(&d, "com.a", 77, 5000, 30000, &dead);
        for ok in ["r1-a", "r2-a", "r3-a"] {
            assert!(path_exists(&disabled_path(&d, "com.a", ok)), "{ok}");
        }
        for no in ["r1-b", "r2-b"] {
            assert!(!path_exists(&disabled_path(&d, "com.a", no)), "{no}");
        }
    }

    #[test]
    fn leftover_live_recent_owner_is_left_alone_but_stale_or_self_is_not() {
        let d = new_state_dir();
        write_raw(&d, "com.a", "live", "9 4000 0\n");
        process_leftover_sentinels(&d, "com.a", 77, 5000, 30000, &|p| p == 9);
        assert!(path_exists(&sentinel_path(&d, "com.a", "live")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "live")));
        // older than the in-progress window: leftover even though the pid is "alive"
        process_leftover_sentinels(&d, "com.a", 77, 100_000, 30000, &|p| p == 9);
        assert!(path_exists(&disabled_path(&d, "com.a", "live")));
        // the connecting process itself never counts as a concurrent loader
        let d2 = new_state_dir();
        write_raw(&d2, "com.a", "me", "9 4000 0\n");
        process_leftover_sentinels(&d2, "com.a", 9, 5000, 30000, &|_| true);
        assert!(path_exists(&disabled_path(&d2, "com.a", "me")));
    }

    #[test]
    fn leftover_junk_and_unsafe_names_are_removed() {
        let d = new_state_dir();
        write_raw(&d, "com.a", "junk", "not a sentinel");
        process_leftover_sentinels(&d, "com.a", 77, 5000, 30000, &dead);
        assert!(path_exists(&disabled_path(&d, "com.a", "junk"))); // sole unparsable member is blamed
        assert!(!path_exists(&sentinel_path(&d, "com.a", "junk")));
    }

    #[test]
    fn blame_first_unfinished_disables_only_the_first() {
        let d = new_state_dir();
        let ids: Vec<String> = ["c", "a", "b"].iter().map(|s| s.to_string()).collect();
        assert!(write_sentinel(&d, "com.a", "c", 5, 1, 0));
        // "a" already finished (no sentinel); "b" unfinished
        assert!(write_sentinel(&d, "com.a", "b", 5, 1, 2));
        assert_eq!(blame_first_unfinished(&d, "com.a", 5, &ids).as_deref(), Some("c"));
        assert!(path_exists(&disabled_path(&d, "com.a", "c")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "b")));
        assert!(!path_exists(&sentinel_path(&d, "com.a", "b")));
        assert_eq!(blame_first_unfinished(&d, "com.a", 5, &ids), None);
    }

    #[test]
    fn strikes_three_early_deaths_blame_first_unfinished_only() {
        let d = new_state_dir();
        let ids: Vec<String> = vec!["m1".into(), "m2".into()];
        for n in 1..=2 {
            assert!(write_sentinel(&d, "com.a", "m1", 5, 1, 0));
            assert!(write_sentinel(&d, "com.a", "m2", 5, 1, 1));
            add_strike(&d, "com.a", 5, &ids);
            assert_eq!(fs::read_to_string(strikes_path(&d, "com.a")).unwrap(), format!("{n}\n"));
            assert!(!path_exists(&disabled_path(&d, "com.a", "m1")));
        }
        add_strike(&d, "com.a", 5, &ids);
        assert!(path_exists(&disabled_path(&d, "com.a", "m1")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "m2")));
        assert!(!path_exists(&strikes_path(&d, "com.a")));
    }

    #[test]
    fn strikes_without_unfinished_module_reset_and_never_disable() {
        let d = new_state_dir();
        assert!(ensure_dirs(&d, &["strikes"]));
        fs::write(strikes_path(&d, "com.a"), "2\n").unwrap();
        add_strike(&d, "com.a", 5, &["m1".to_string()]); // no sentinel: all finished / already processed
        assert!(!path_exists(&strikes_path(&d, "com.a")));
        assert!(!path_exists(&disabled_path(&d, "com.a", "m1")));
    }
}
