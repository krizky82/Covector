//! The daemon's scope snapshot (`<state_dir>/scope`, format and validity rule in
//! `HyosScopeSnapshot.kt`): lets the companion answer "nothing is scoped to this app" without asking
//! the daemon.
//!
//! ```text
//! VXS1
//! t0 <ms>                      wall clock taken BEFORE the data below was read
//! file <inode> <path>          each config database file (inode 0: absent); journal/WAL included
//! app <user> <package>         every app with at least one enabled module scoped to it
//! ```
//! Valid while none of the listed files was modified at or after t0 (less [`MARGIN_MS`], covering the
//! coarse kernel clock behind file times) and every inode is unchanged. Any doubt is "not unscoped".

use std::collections::HashSet;
use std::fs;
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

/// Keep equal to `HyosScopeSnapshot.MARGIN_MS`.
pub const MARGIN_MS: i64 = 25;
const MAX_BYTES: u64 = 256 * 1024;

#[derive(Clone, Debug, PartialEq, Eq)]
struct ScopeStamp {
    ino: u64,
    mtime: i64,
    mtime_nsec: i64,
    len: u64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct FileStamp {
    ino: u64,
    path: PathBuf,
}

#[derive(Clone)]
struct Parsed {
    t0: i64,
    files: Vec<FileStamp>,
    apps: HashSet<String>,
}

struct Cache {
    dir: PathBuf,
    scope: Option<ScopeStamp>,
    parsed: Parsed,
}

static CACHE: Mutex<Option<Cache>> = Mutex::new(None);

fn cache_lock() -> MutexGuard<'static, Option<Cache>> {
    CACHE.lock().unwrap_or_else(|e| e.into_inner())
}

#[cfg(test)]
fn clear_cache() {
    *cache_lock() = None;
}

fn scope_stamp(path: &Path) -> Option<ScopeStamp> {
    let m = fs::symlink_metadata(path).ok()?;
    if !m.file_type().is_file() {
        return None;
    }
    Some(ScopeStamp { ino: m.ino(), mtime: m.mtime(), mtime_nsec: m.mtime_nsec(), len: m.len() })
}

fn read_whole(p: &Path) -> Option<String> {
    let mut o = fs::OpenOptions::new();
    o.read(true).custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC);
    let mut s = String::new();
    o.open(p).ok()?.take(MAX_BYTES + 1).read_to_string(&mut s).ok()?;
    (s.len() as u64 <= MAX_BYTES).then_some(s)
}

fn parse_u64(s: &str) -> Option<u64> {
    (!s.is_empty() && s.len() <= 19 && s.bytes().all(|b| b.is_ascii_digit())).then(|| s.parse().ok()).flatten()
}

/// Checks the files the snapshot recorded, exactly as the Kotlin writer defines validity.
fn files_current(files: &[FileStamp], t0: i64) -> Result<(), String> {
    for file in files {
        match (file.ino, fs::metadata(&file.path)) {
            (0, Ok(_)) => return Err(format!("{} appeared", file.path.display())),
            (0, Err(_)) => {}
            (_, Err(e)) => return Err(format!("{}: {e}", file.path.display())),
            (ino, Ok(m)) => {
                let mtime_ms = m.mtime() * 1000 + m.mtime_nsec() / 1_000_000;
                if m.ino() != ino {
                    return Err(format!("{} inode changed", file.path.display()));
                }
                if mtime_ms + MARGIN_MS > t0 as i64 {
                    return Err(format!(
                        "{} modified after the snapshot (mtime {mtime_ms} t0 {t0})",
                        file.path.display()
                    ));
                }
            }
        }
    }
    Ok(())
}

fn parse(state_dir: &Path) -> Result<Parsed, String> {
    let text = read_whole(&state_dir.join("scope")).ok_or("cannot read")?;
    // Every line ends in '\n'; a torn file does not.
    if !text.ends_with('\n') {
        return Err("torn file".into());
    }
    let mut lines = text[..text.len() - 1].split('\n');
    if lines.next() != Some("VXS1") {
        return Err("bad magic".into());
    }
    let t0 = lines.next().and_then(|l| l.strip_prefix("t0 ")).and_then(parse_u64).ok_or("bad t0")?;
    let mut files = Vec::new();
    let mut apps = HashSet::new();
    let mut saw_app = false;
    for line in lines {
        if let Some(rest) = line.strip_prefix("file ") {
            if saw_app {
                return Err("file after app".into()); // files come first
            }
            let (ino, path) = rest.split_once(' ').ok_or("bad file line")?;
            files.push(FileStamp { ino: parse_u64(ino).ok_or("bad inode")?, path: PathBuf::from(path) });
        } else if let Some(app) = line.strip_prefix("app ") {
            saw_app = true;
            apps.insert(app.to_string());
        } else {
            return Err("unknown line".into());
        }
    }
    files_current(&files, t0 as i64)?;
    Ok(Parsed { t0: t0 as i64, files, apps })
}

/// True only if a VALID snapshot exists and lists no enabled module scoped to (`user`, `pkg`).
/// Why a snapshot was not usable is logged, so a missing fast path is diagnosable on a device.
pub fn says_unscoped(state_dir: &Path, pkg: &str, user: u32) -> bool {
    let key = format!("{user} {pkg}");
    let stamp = scope_stamp(&state_dir.join("scope"));
    let cached = {
        let cache = cache_lock();
        match cache.as_ref() {
            Some(c) if c.dir == state_dir && c.scope == stamp => {
                Some(files_current(&c.parsed.files, c.parsed.t0).is_ok() && !c.parsed.apps.contains(&key))
            }
            _ => None,
        }
    };
    if let Some(unscoped) = cached {
        return unscoped;
    }

    match parse(state_dir) {
        Ok(parsed) => {
            let unscoped = !parsed.apps.contains(&key);
            *cache_lock() = Some(Cache { dir: state_dir.to_path_buf(), scope: stamp, parsed });
            unscoped
        }
        Err(why) => {
            // A broken snapshot is never cached: the daemon may rewrite it in place without the
            // scope file's identity changing, and the next connection must see that recovery.
            crate::log::info(&format!("companion: scope snapshot not usable: {why}"));
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::state::testutil::new_state_dir;
    use std::os::unix::fs::MetadataExt;
    use std::path::PathBuf;

    fn now_ms() -> i64 {
        crate::sys::wall_ms()
    }

    fn set_mtime_ms(p: &Path, ms: i64) {
        let f = fs::OpenOptions::new().write(true).open(p).unwrap();
        let ts = libc::timespec { tv_sec: ms / 1000, tv_nsec: (ms % 1000) * 1_000_000 };
        let times = [ts, ts];
        assert_eq!(unsafe { libc::futimens(std::os::fd::AsRawFd::as_raw_fd(&f), times.as_ptr()) }, 0);
    }

    struct Fixture {
        dir: PathBuf,
        db: PathBuf,
        t0: i64,
    }

    impl Fixture {
        fn new(apps: &str) -> Fixture {
            let dir = new_state_dir();
            let db = dir.join("db");
            fs::write(&db, "x").unwrap();
            let t0 = now_ms();
            set_mtime_ms(&db, t0 - 10_000);
            let f = Fixture { dir, db, t0 };
            f.write(&f.snapshot(apps));
            f
        }
        /// A complete snapshot body (header included) listing `apps`.
        fn snapshot(&self, apps: &str) -> String {
            format!(
                "VXS1\nt0 {}\nfile {} {}\nfile 0 {}/db-wal\n{}",
                self.t0,
                fs::metadata(&self.db).unwrap().ino(),
                self.db.display(),
                self.dir.display(),
                apps
            )
        }
        fn write(&self, text: &str) {
            clear_cache();
            let scope = self.dir.join("scope");
            fs::write(&scope, text).unwrap();
            set_mtime_ms(&scope, self.t0 + 1000);
        }
    }

    #[test]
    fn unlisted_app_is_unscoped_listed_one_is_not() {
        let f = Fixture::new("app 0 com.other\napp 10 com.a\n");
        assert!(says_unscoped(&f.dir, "com.a", 0)); // listed for user 10 only
        assert!(!says_unscoped(&f.dir, "com.a", 10));
        assert!(!says_unscoped(&f.dir, "com.other", 0));
        assert!(says_unscoped(&f.dir, "com.other2", 0));
        assert!(says_unscoped(&f.dir, "com.oth", 0)); // a prefix is not a match
    }

    #[test]
    fn missing_snapshot_is_never_unscoped() {
        assert!(!says_unscoped(&new_state_dir(), "com.a", 0));
    }

    #[test]
    fn config_modified_after_or_near_t0_invalidates() {
        let f = Fixture::new("app 0 com.other\n");
        set_mtime_ms(&f.db, f.t0 + 5);
        assert!(!says_unscoped(&f.dir, "com.a", 0));
        set_mtime_ms(&f.db, f.t0 - 10); // inside the margin
        assert!(!says_unscoped(&f.dir, "com.a", 0));
        set_mtime_ms(&f.db, f.t0 - MARGIN_MS); // boundary: valid
        assert!(says_unscoped(&f.dir, "com.a", 0));
    }

    #[test]
    fn cached_snapshot_invalidates_when_config_changes() {
        let f = Fixture::new("app 0 com.other\n");
        assert!(says_unscoped(&f.dir, "com.a", 0)); // warm the cache
        set_mtime_ms(&f.db, f.t0 + 5);
        assert!(!says_unscoped(&f.dir, "com.a", 0));
        set_mtime_ms(&f.db, f.t0 - MARGIN_MS);
        assert!(says_unscoped(&f.dir, "com.a", 0));
    }

    #[test]
    fn cached_snapshot_invalidates_when_rewritten() {
        let f = Fixture::new("app 0 com.a\n");
        assert!(!says_unscoped(&f.dir, "com.a", 0)); // warm the cache
        f.write(&f.snapshot("app 0 com.other\n"));
        assert!(says_unscoped(&f.dir, "com.a", 0));
    }

    #[test]
    fn appearing_wal_or_replaced_db_invalidates() {
        let f = Fixture::new("app 0 com.other\n");
        fs::write(f.dir.join("db-wal"), "w").unwrap();
        assert!(!says_unscoped(&f.dir, "com.a", 0));

        let g = Fixture::new("app 0 com.other\n");
        let wrong_ino = fs::metadata(&g.db).unwrap().ino() + 1;
        g.write(&format!("VXS1\nt0 {}\nfile {} {}\n", g.t0, wrong_ino, g.db.display()));
        assert!(!says_unscoped(&g.dir, "com.a", 0));
    }

    #[test]
    fn malformed_files_are_never_unscoped() {
        let f = Fixture::new("app 0 com.other\n");
        for bad in [
            "VXS2\nt0 1\n".to_string(),
            "VXS1\nt0 notanumber\n".to_string(),
            format!("VXS1\nt0 {}", f.t0), // torn: no trailing newline
            format!("VXS1\nt0 {}\nbogus line\n", f.t0),
            format!("VXS1\nt0 {}\napp 0 com.o\nfile 0 /x\n", f.t0), // file after app
            String::new(),
        ] {
            f.write(&bad);
            assert!(!says_unscoped(&f.dir, "com.a", 0), "{bad:?}");
        }
    }
}
