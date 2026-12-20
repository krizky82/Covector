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

use std::fs;
use std::io::Read;
use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
use std::path::Path;

/// Keep equal to `HyosScopeSnapshot.MARGIN_MS`.
pub const MARGIN_MS: i64 = 25;
const MAX_BYTES: u64 = 256 * 1024;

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

/// True only if a VALID snapshot exists and lists no enabled module scoped to (`user`, `pkg`).
/// Why a snapshot was not usable is logged, so a missing fast path is diagnosable on a device.
pub fn says_unscoped(state_dir: &Path, pkg: &str, user: u32) -> bool {
    match check(state_dir, pkg, user) {
        Ok(unscoped) => unscoped,
        Err(why) => {
            crate::log::info(&format!("companion: scope snapshot not usable: {why}"));
            false
        }
    }
}

fn check(state_dir: &Path, pkg: &str, user: u32) -> Result<bool, String> {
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
    let want = format!("{user} {pkg}");
    let mut listed = false;
    let mut saw_app = false;
    for line in lines {
        if let Some(rest) = line.strip_prefix("file ") {
            if saw_app {
                return Err("file after app".into()); // files come first
            }
            let (ino, path) = rest.split_once(' ').ok_or("bad file line")?;
            let ino = parse_u64(ino).ok_or("bad inode")?;
            match (ino, fs::metadata(path)) {
                (0, Ok(_)) => return Err(format!("{path} appeared")),
                (0, Err(_)) => {}
                (_, Err(e)) => return Err(format!("{path}: {e}")),
                (ino, Ok(m)) => {
                    let mtime_ms = m.mtime() * 1000 + m.mtime_nsec() / 1_000_000;
                    if m.ino() != ino {
                        return Err(format!("{path} inode changed"));
                    }
                    if mtime_ms + MARGIN_MS > t0 as i64 {
                        return Err(format!("{path} modified after the snapshot (mtime {mtime_ms} t0 {t0})"));
                    }
                }
            }
        } else if let Some(app) = line.strip_prefix("app ") {
            saw_app = true;
            listed |= app == want;
        } else {
            return Err("unknown line".into());
        }
    }
    Ok(!listed)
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
            f.write(&format!(
                "VXS1\nt0 {}\nfile {} {}\nfile 0 {}/db-wal\n{}",
                t0,
                fs::metadata(&f.db).unwrap().ino(),
                f.db.display(),
                f.dir.display(),
                apps
            ));
            f
        }
        fn write(&self, text: &str) {
            fs::write(self.dir.join("scope"), text).unwrap();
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
