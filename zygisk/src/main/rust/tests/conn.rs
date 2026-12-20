//! Connection-level tests: a fake daemon and a fake app talk to the real companion logic over
//! socketpairs, with the clock, pid liveness, kill and thread spawning replaced where a test needs to
//! control them. The in-module unit tests cover parsing and state-file rules.

use std::fs;
use std::io::Write;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use vector_hyos_companion::conn::{self, handle_connection, handle_connection_async, watch_process};
use vector_hyos_companion::env::{Env, Job};
use vector_hyos_companion::protocol::*;
use vector_hyos_companion::state::{disabled_path, sentinel_path, write_sentinel};
use vector_hyos_companion::sys::{self, Io};

const APP_UID: u32 = 10_123;
const APP_PID: i32 = 4242;

/// The in-flight and watcher counters are process-global (like the real companion), so tests that
/// touch them run one at a time.
fn serial() -> std::sync::MutexGuard<'static, ()> {
    static L: Mutex<()> = Mutex::new(());
    L.lock().unwrap_or_else(|e| e.into_inner())
}

fn new_dir() -> PathBuf {
    static N: AtomicU32 = AtomicU32::new(0);
    let p = std::env::temp_dir().join(format!("vxh-it-{}-{}", std::process::id(), N.fetch_add(1, Ordering::SeqCst)));
    let _ = fs::remove_dir_all(&p);
    fs::create_dir_all(&p).unwrap();
    p
}

fn exists(p: &Path) -> bool {
    fs::symlink_metadata(p).is_ok()
}

fn test_env(dir: &Path) -> Env {
    let mut e = Env::production();
    e.state_dir = dir.to_path_buf();
    e.now_ms = Arc::new(|| 1_000_000);
    e.pid_alive = Arc::new(|_| false);
    e.sleep_ms = Arc::new(|_| {});
    e.wait_exit = None;
    e.spawn_watcher = Some(Arc::new(|job: Job| job())); // watchers run inline unless a test says otherwise
    e.peer_cred_override = Some(Arc::new(|_| Some((APP_UID, APP_PID))));
    e.daemon_peer_cred_override = Some(Arc::new(|_| Some((0, 1)))); // the fake daemon is "root"
    e.pid_uid_fn = None;
    e.kill_fn = None;
    e.kill_verified_fn = None; // use the hook-based fallback so kill assertions still work
    e.label_lib_fd = Some(Arc::new(|_, _| {}));
    e.app_read_timeout_ms = 2000;
    e.daemon_timeout_ms = 2000;
    e.app_send_timeout_ms = 2000;
    e.ack_wait_ms = 500;
    e.done_wait_ms = 500;
    e
}

fn module(id: &str) -> ModuleEntry {
    ModuleEntry { id: id.into(), lib_name: "lib.so".into(), config: "".into(), ..Default::default() }
}

fn app_request() -> Vec<u8> {
    encode_request(&Request { uid: APP_UID, package: "com.a".into(), process: "com.a:remote".into() }).unwrap()
}

// ---------- fake daemon ----------

#[derive(Clone, Copy, PartialEq)]
enum DaemonMode {
    Reply,
    Eof,
    Hang,
    Down,
}

struct FakeDaemon {
    mods: Vec<ModuleEntry>,
    contents: Vec<String>,
    mode: DaemonMode,
    connects: Arc<AtomicI32>,
    got_request: Arc<Mutex<Option<Request>>>,
    handles: Arc<Mutex<Vec<thread::JoinHandle<()>>>>,
}

impl FakeDaemon {
    fn new(mods: Vec<ModuleEntry>, contents: &[&str]) -> FakeDaemon {
        FakeDaemon {
            mods,
            contents: contents.iter().map(|s| s.to_string()).collect(),
            mode: DaemonMode::Reply,
            connects: Arc::new(AtomicI32::new(0)),
            got_request: Arc::new(Mutex::new(None)),
            handles: Arc::new(Mutex::new(Vec::new())),
        }
    }

    fn hook(&self) -> Arc<dyn Fn() -> Option<OwnedFd> + Send + Sync> {
        let (mods, contents, mode) = (self.mods.clone(), self.contents.clone(), self.mode);
        let (connects, got, handles) = (self.connects.clone(), self.got_request.clone(), self.handles.clone());
        Arc::new(move || {
            connects.fetch_add(1, Ordering::SeqCst);
            if mode == DaemonMode::Down {
                return None;
            }
            let (ours, theirs) = UnixStream::pair().unwrap();
            let (mods, contents, got) = (mods.clone(), contents.clone(), got.clone());
            handles.lock().unwrap().push(thread::spawn(move || {
                let fd = theirs.as_raw_fd();
                let (io, f) = sys::recv_frame(fd, sys::mono_ms() + 3000, None);
                if io == Io::Ok {
                    *got.lock().unwrap() = decode_request(&f);
                }
                match mode {
                    DaemonMode::Eof => return,
                    DaemonMode::Hang => {
                        thread::sleep(Duration::from_millis(1500));
                        return;
                    }
                    _ => {}
                }
                let mut files = Vec::new();
                for (i, c) in contents.iter().enumerate() {
                    files.push(regular_file(c, i));
                }
                let raw: Vec<RawFd> = files.iter().map(|f| f.as_raw_fd()).collect();
                let reply = encode_reply(&mods).unwrap();
                // The companion may already have rejected this peer and closed; a failed send is fine then.
                let _ = sys::send_all(fd, &reply, &raw, sys::mono_ms() + 3000);
            }));
            Some(OwnedFd::from(ours))
        })
    }

    fn join(&self) {
        for h in self.handles.lock().unwrap().drain(..) {
            h.join().unwrap();
        }
    }
}

/// The real daemon sends regular files (memfd copies or installed APKs); the companion rejects any
/// other fd type, so the fake daemon must do the same.
fn regular_file(contents: &str, n: usize) -> OwnedFd {
    let p = new_dir().join(format!("lib{n}"));
    fs::write(&p, contents).unwrap();
    OwnedFd::from(std::fs::OpenOptions::new().read(true).open(&p).unwrap())
}

fn read_all(fd: &OwnedFd) -> String {
    use std::io::Read;
    let mut s = String::new();
    std::fs::File::from(fd.try_clone().unwrap()).read_to_string(&mut s).unwrap();
    s
}

// ---------- fake app ----------

#[derive(Default)]
struct AppResult {
    got: bool,
    mods: Vec<ModuleEntry>,
    fds: Vec<OwnedFd>,
}

/// Runs `handle_connection` on a thread while this thread plays the app: send `req`, read the reply
/// (and fds), then call `after` with the stream (to send kAck / kDone), and wait for the companion.
fn run_app(env: &Env, req: &[u8], after: impl FnOnce(&mut UnixStream)) -> AppResult {
    let (mut app, comp) = UnixStream::pair().unwrap();
    let env2 = env.clone();
    let t = thread::spawn(move || handle_connection(comp.as_raw_fd(), &env2));
    let _ = app.write_all(req); // the companion may already have answered (over-cap) and closed
    let mut fds = Vec::new();
    let (io, f) = sys::recv_frame(app.as_raw_fd(), sys::mono_ms() + 3000, Some(&mut fds));
    let mut r = AppResult::default();
    if io == Io::Ok {
        if let Some(m) = decode_reply(&f) {
            r.got = true;
            r.mods = m;
            r.fds = fds;
        }
    }
    after(&mut app);
    t.join().unwrap();
    r
}

fn send_ack(s: &mut UnixStream) {
    s.write_all(&encode_ack()).unwrap();
}

fn send_done(s: &mut UnixStream, id: &str) {
    s.write_all(&encode_done(id).unwrap()).unwrap();
}

fn expect_empty(r: &AppResult) {
    assert!(r.got && r.mods.is_empty() && r.fds.is_empty());
}

fn two_mods() -> Vec<ModuleEntry> {
    vec![module("m1"), module("m2")]
}

// ---------- bridge ----------

#[test]
fn daemon_down_eof_and_fd_count_mismatch_give_an_empty_reply() {
    let _g = serial();
    for mode in [DaemonMode::Down, DaemonMode::Eof] {
        let mut env = test_env(&new_dir());
        let mut d = FakeDaemon::new(two_mods(), &["A", "B"]);
        d.mode = mode;
        env.connect_daemon = d.hook();
        let r = run_app(&env, &app_request(), |_| {});
        d.join();
        expect_empty(&r);
        assert_eq!(d.connects.load(Ordering::SeqCst), 1);
    }
    // two modules announced, one fd sent
    let mut env = test_env(&new_dir());
    let d = FakeDaemon::new(two_mods(), &["only-one"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |_| {});
    d.join();
    expect_empty(&r);
}

#[test]
fn a_non_root_daemon_peer_is_rejected_without_forwarding_the_request() {
    let _g = serial();
    let mut env = test_env(&new_dir());
    env.daemon_peer_cred_override = Some(Arc::new(|_| Some((APP_UID, 1))));
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |_| {});
    d.join();
    expect_empty(&r);
    assert!(d.got_request.lock().unwrap().is_none(), "request must not reach an unauthenticated daemon");
}

#[test]
fn daemon_fd_type_check_distinguishes_regular_files_from_pipes() {
    let mut p = [0; 2];
    assert_eq!(unsafe { libc::pipe2(p.as_mut_ptr(), libc::O_CLOEXEC) }, 0);
    let read_end = unsafe { OwnedFd::from_raw_fd(p[0]) };
    let _write_end = unsafe { OwnedFd::from_raw_fd(p[1]) };
    let file = regular_file("x", 0);
    assert!(!sys::is_regular_fd(read_end.as_raw_fd()));
    assert!(sys::is_regular_fd(file.as_raw_fd()));
}

#[test]
fn daemon_timeout_gives_an_empty_reply_within_the_budget() {
    let _g = serial();
    let mut env = test_env(&new_dir());
    env.daemon_timeout_ms = 200;
    let mut d = FakeDaemon::new(two_mods(), &["A", "B"]);
    d.mode = DaemonMode::Hang;
    env.connect_daemon = d.hook();
    let t0 = sys::mono_ms();
    let r = run_app(&env, &app_request(), |_| {});
    assert!(sys::mono_ms() - t0 < 1400, "answered after the daemon budget, not after the daemon");
    d.join();
    expect_empty(&r);
}

#[test]
fn the_daemon_sees_the_peer_uid_not_the_one_in_the_body() {
    let _g = serial();
    let mut env = test_env(&new_dir());
    let d = FakeDaemon::new(vec![], &[]);
    env.connect_daemon = d.hook();
    let forged = encode_request(&Request { uid: 0, package: "com.a".into(), process: "p".into() }).unwrap();
    let r = run_app(&env, &forged, |_| {});
    d.join();
    expect_empty(&r);
    let seen = d.got_request.lock().unwrap().clone().unwrap();
    assert_eq!((seen.uid, seen.package.as_str(), seen.process.as_str()), (APP_UID, "com.a", "p"));
}

#[test]
fn rejected_requests_never_reach_the_daemon() {
    let _g = serial();
    // non-target uid, failing SO_PEERCRED, malformed bytes, traversal in the package name
    type Case = (&'static str, Box<dyn Fn(&mut Env)>, Vec<u8>);
    let cases: Vec<Case> = vec![
        ("system uid", Box::new(|e| e.peer_cred_override = Some(Arc::new(|_| Some((1000, 99))))), app_request()),
        ("peercred fails", Box::new(|e| e.peer_cred_override = Some(Arc::new(|_| None))), app_request()),
        ("malformed", Box::new(|_| {}), b"not a frame at all".to_vec()),
        (
            "traversal",
            Box::new(|_| {}),
            encode_request(&Request { uid: APP_UID, package: "..".into(), process: "x".into() }).unwrap(),
        ),
    ];
    for (name, tweak, req) in cases {
        let mut env = test_env(&new_dir());
        tweak(&mut env);
        let d = FakeDaemon::new(two_mods(), &["A", "B"]);
        env.connect_daemon = d.hook();
        let r = run_app(&env, &req, |_| {});
        d.join();
        assert!(r.got && r.mods.is_empty(), "{name}");
        assert_eq!(d.connects.load(Ordering::SeqCst), 0, "{name}");
    }
}

#[test]
fn happy_path_relays_the_reply_fds_and_apk_offsets() {
    let _g = serial();
    let mut env = test_env(&new_dir());
    let labelled = Arc::new(Mutex::new(Vec::<String>::new()));
    let l2 = labelled.clone();
    env.label_lib_fd = Some(Arc::new(move |_, id| l2.lock().unwrap().push(id.to_string())));
    let mut mods = two_mods();
    mods[0].config = "cfg1".into();
    mods[1].lib_offset = 8192; // APK-backed: must not be relabelled
    mods[1].lib_size = 4096;
    let d = FakeDaemon::new(mods, &["content-of-m1", "apk-bytes"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m1");
        send_done(s, "m2");
    });
    d.join();
    assert!(r.got && r.mods.len() == 2 && r.fds.len() == 2);
    assert_eq!(r.mods[0].config, "cfg1");
    assert_eq!((r.mods[1].lib_offset, r.mods[1].lib_size), (8192, 4096));
    assert_eq!(read_all(&r.fds[0]), "content-of-m1");
    assert_eq!(read_all(&r.fds[1]), "apk-bytes");
    assert_eq!(*labelled.lock().unwrap(), vec!["m1".to_string()]);
}

// ---------- scope snapshot ----------

fn write_snapshot(dir: &Path, apps: &str, db_mtime_offset_ms: i64) {
    let db = dir.join("db");
    fs::write(&db, "x").unwrap();
    let t0 = sys::wall_ms();
    let ts = libc::timespec { tv_sec: (t0 + db_mtime_offset_ms) / 1000, tv_nsec: ((t0 + db_mtime_offset_ms) % 1000) * 1_000_000 };
    let f = fs::OpenOptions::new().write(true).open(&db).unwrap();
    assert_eq!(unsafe { libc::futimens(f.as_raw_fd(), [ts, ts].as_ptr()) }, 0);
    use std::os::unix::fs::MetadataExt;
    fs::write(dir.join("scope"), format!("VXS1\nt0 {t0}\nfile {} {}\n{apps}", fs::metadata(&db).unwrap().ino(), db.display())).unwrap();
}

#[test]
fn unscoped_app_skips_the_daemon_scoped_or_stale_does_not() {
    let _g = serial();
    // current snapshot, app not listed: no daemon trip
    let dir = new_dir();
    write_snapshot(&dir, "app 0 com.other\n", -10_000);
    let mut env = test_env(&dir);
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    expect_empty(&run_app(&env, &app_request(), |_| {}));
    assert_eq!(d.connects.load(Ordering::SeqCst), 0);

    // listed: the daemon is asked
    let dir = new_dir();
    write_snapshot(&dir, "app 0 com.a\n", -10_000);
    let mut env = test_env(&dir);
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m1");
        send_done(s, "m2");
    });
    d.join();
    assert_eq!(d.connects.load(Ordering::SeqCst), 1);
    assert_eq!(r.mods.len(), 2);

    // config changed after the snapshot: stale, the daemon is asked
    let dir = new_dir();
    write_snapshot(&dir, "app 0 com.other\n", 50);
    let mut env = test_env(&dir);
    let mut d = FakeDaemon::new(vec![], &[]);
    d.mode = DaemonMode::Eof;
    env.connect_daemon = d.hook();
    expect_empty(&run_app(&env, &app_request(), |_| {}));
    d.join();
    assert_eq!(d.connects.load(Ordering::SeqCst), 1);
}

// ---------- sentinels, done, disabled ----------

#[test]
fn sentinels_are_written_before_the_send_with_one_timestamp_and_cleared_by_done() {
    let _g = serial();
    let dir = new_dir();
    let env = test_env(&dir);
    let mut env = env;
    env.now_ms = Arc::new(|| 7_000_000);
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    let dir2 = dir.clone();
    let r = run_app(&env, &app_request(), move |s| {
        // by now the reply was sent, so the sentinels exist (one run = one timestamp, index = order)
        assert_eq!(fs::read_to_string(sentinel_path(&dir2, "com.a", "m1")).unwrap(), format!("{APP_PID} 7000000 0\n"));
        assert_eq!(fs::read_to_string(sentinel_path(&dir2, "com.a", "m2")).unwrap(), format!("{APP_PID} 7000000 1\n"));
        send_ack(s);
        send_done(s, "m1");
        send_done(s, "m2");
    });
    d.join();
    assert_eq!(r.mods.len(), 2);
    assert!(!exists(&sentinel_path(&dir, "com.a", "m1")) && !exists(&sentinel_path(&dir, "com.a", "m2")));
}

#[test]
fn disabled_and_unsafe_modules_are_not_sent() {
    let _g = serial();
    let dir = new_dir();
    fs::create_dir_all(dir.join("disabled/com.a")).unwrap();
    fs::write(disabled_path(&dir, "com.a", "m1"), "").unwrap();
    let mut env = test_env(&dir);
    let mods = vec![module("m1"), module("../evil"), module("com.mod:lib.so")];
    let d = FakeDaemon::new(mods, &["A", "B", "C"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "com.mod:lib.so");
    });
    d.join();
    assert_eq!(r.mods.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(), vec!["com.mod:lib.so"]);
    assert_eq!(read_all(&r.fds[0]), "C");
    assert!(!exists(&dir.join("sentinel/com.a/m1")));
}

#[test]
fn leftover_sentinels_of_a_confirmed_package_disable_the_first_module_and_it_is_skipped() {
    let _g = serial();
    let dir = new_dir();
    fs::create_dir_all(dir.join("sentinel/com.a")).unwrap();
    fs::write(sentinel_path(&dir, "com.a", "m1"), "9 500000 0\n").unwrap();
    fs::write(sentinel_path(&dir, "com.a", "m2"), "9 500000 1\n").unwrap();
    let mut env = test_env(&dir);
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m2");
    });
    d.join();
    assert!(exists(&disabled_path(&dir, "com.a", "m1")));
    assert!(!exists(&disabled_path(&dir, "com.a", "m2")));
    assert_eq!(r.mods.iter().map(|m| m.id.as_str()).collect::<Vec<_>>(), vec!["m2"]);
}

#[test]
fn a_package_the_daemon_did_not_confirm_never_touches_state() {
    let _g = serial();
    // The daemon returns no modules (e.g. the package does not belong to the peer): the victim's
    // sentinels stay exactly as they were.
    let dir = new_dir();
    fs::create_dir_all(dir.join("sentinel/com.a")).unwrap();
    fs::write(sentinel_path(&dir, "com.a", "m1"), "9 500000 0\n").unwrap();
    let mut env = test_env(&dir);
    let d = FakeDaemon::new(vec![], &[]);
    env.connect_daemon = d.hook();
    expect_empty(&run_app(&env, &app_request(), |_| {}));
    d.join();
    assert!(exists(&sentinel_path(&dir, "com.a", "m1")));
    assert!(!exists(&disabled_path(&dir, "com.a", "m1")));
}

#[test]
fn missing_ack_clears_the_sentinels_and_blames_nobody() {
    let _g = serial();
    let dir = new_dir();
    let mut env = test_env(&dir);
    env.ack_wait_ms = 150;
    let watchers = Arc::new(AtomicI32::new(0));
    let w = watchers.clone();
    env.spawn_watcher = Some(Arc::new(move |_job: Job| {
        w.fetch_add(1, Ordering::SeqCst);
    }));
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    let r = run_app(&env, &app_request(), |_| {}); // the app never acks
    d.join();
    assert_eq!(r.mods.len(), 2);
    assert!(!exists(&sentinel_path(&dir, "com.a", "m1")) && !exists(&sentinel_path(&dir, "com.a", "m2")));
    assert!(!exists(&dir.join("disabled")) && !exists(&dir.join("strikes")));
    assert_eq!(watchers.load(Ordering::SeqCst), 0);
    assert_eq!(conn::watchers_running(), 0);
}

// ---------- hung init ----------

fn hang_env(dir: &Path, uid_of_pid: i64, kills: Arc<Mutex<Vec<(i32, i32)>>>) -> Env {
    let mut env = test_env(dir);
    env.done_wait_ms = 150;
    env.pid_uid_fn = Some(Arc::new(move |_| uid_of_pid));
    env.kill_fn = Some(Arc::new(move |pid, sig| {
        kills.lock().unwrap().push((pid, sig));
        0
    }));
    env
}

#[test]
fn hung_init_disables_the_first_pending_module_and_kills_the_app() {
    let _g = serial();
    let dir = new_dir();
    let kills = Arc::new(Mutex::new(Vec::new()));
    let mut env = hang_env(&dir, i64::from(APP_UID), kills.clone());
    let mods = vec![module("m1"), module("m2"), module("m3")];
    let d = FakeDaemon::new(mods, &["A", "B", "C"]);
    env.connect_daemon = d.hook();
    // m1 finishes, m2 hangs (never reports done), m3 never starts; the app keeps its socket open
    let r = run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m1");
        thread::sleep(Duration::from_millis(400));
    });
    d.join();
    assert_eq!(r.mods.len(), 3);
    assert!(exists(&disabled_path(&dir, "com.a", "m2")), "first pending is blamed");
    assert!(!exists(&disabled_path(&dir, "com.a", "m1")) && !exists(&disabled_path(&dir, "com.a", "m3")));
    for id in ["m1", "m2", "m3"] {
        assert!(!exists(&sentinel_path(&dir, "com.a", id)), "{id}");
    }
    assert_eq!(*kills.lock().unwrap(), vec![(APP_PID, libc::SIGKILL)]);
}

#[test]
fn hung_init_is_not_acted_on_when_unverifiable_finished_or_the_peer_is_gone() {
    let _g = serial();
    // pid's uid does not match
    let dir = new_dir();
    let kills = Arc::new(Mutex::new(Vec::new()));
    let mut env = hang_env(&dir, 99, kills.clone());
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    run_app(&env, &app_request(), |s| {
        send_ack(s);
        thread::sleep(Duration::from_millis(400));
    });
    d.join();
    assert!(kills.lock().unwrap().is_empty());
    assert!(exists(&sentinel_path(&dir, "com.a", "m1")), "sentinels stay for the next start");
    assert!(!exists(&dir.join("disabled")));

    // everything reported done: nothing to recover
    let dir = new_dir();
    let kills = Arc::new(Mutex::new(Vec::new()));
    let mut env = hang_env(&dir, i64::from(APP_UID), kills.clone());
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m1");
        send_done(s, "m2");
    });
    d.join();
    assert!(kills.lock().unwrap().is_empty());

    // the app closed its end before the timeout: not killed (the next start decides)
    let dir = new_dir();
    let kills = Arc::new(Mutex::new(Vec::new()));
    let mut env = hang_env(&dir, i64::from(APP_UID), kills.clone());
    env.done_wait_ms = 300;
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    run_app(&env, &app_request(), |s| {
        send_ack(s);
        s.shutdown(std::net::Shutdown::Both).unwrap();
    });
    d.join();
    assert!(kills.lock().unwrap().is_empty());
    assert!(!exists(&dir.join("disabled")));
}

// ---------- watcher ----------

struct Clock {
    t: AtomicI32,
    sleeps: AtomicI32,
}

fn watch_env(dir: &Path, clock: &Arc<Clock>, alive: bool) -> Env {
    let mut env = test_env(dir);
    env.wait_exit = None;
    let c = clock.clone();
    env.mono_ms = Some(Arc::new({
        let c = c.clone();
        move || i64::from(c.t.load(Ordering::SeqCst))
    }));
    env.sleep_ms = Arc::new({
        let c = c.clone();
        move |ms| {
            c.t.fetch_add(ms, Ordering::SeqCst);
            c.sleeps.fetch_add(1, Ordering::SeqCst);
        }
    });
    env.pid_alive = Arc::new(move |_| alive);
    env
}

fn clock() -> Arc<Clock> {
    Arc::new(Clock { t: AtomicI32::new(1000), sleeps: AtomicI32::new(0) })
}

fn unfinished(dir: &Path, ids: &[&str]) -> Vec<String> {
    for (i, id) in ids.iter().enumerate() {
        assert!(write_sentinel(dir, "com.a", id, APP_PID, 1000, i));
    }
    ids.iter().map(|s| s.to_string()).collect()
}

#[test]
fn three_early_deaths_with_unfinished_modules_disable_only_the_first() {
    let _g = serial();
    let dir = new_dir();
    let c = clock();
    let env = watch_env(&dir, &c, false);
    let ids = unfinished(&dir, &["m1", "m2"]);
    for n in 1..=2 {
        watch_process(&env, APP_PID, "com.a", &ids, 1000, None);
        assert_eq!(fs::read_to_string(dir.join("strikes/com.a")).unwrap(), format!("{n}\n"));
        assert!(!exists(&disabled_path(&dir, "com.a", "m1")));
    }
    watch_process(&env, APP_PID, "com.a", &ids, 1000, None);
    assert!(exists(&disabled_path(&dir, "com.a", "m1")) && !exists(&disabled_path(&dir, "com.a", "m2")));
    assert!(!exists(&dir.join("strikes/com.a")));
}

#[test]
fn early_death_with_everything_finished_is_not_a_strike() {
    let _g = serial();
    let dir = new_dir();
    let c = clock();
    let env = watch_env(&dir, &c, false);
    for _ in 0..5 {
        watch_process(&env, APP_PID, "com.a", &["m1".to_string()], 1000, None);
    }
    assert!(!exists(&dir.join("strikes")) && !exists(&dir.join("disabled")));
}

#[test]
fn surviving_the_window_or_dying_after_it_clears_the_strikes() {
    let _g = serial();
    for alive in [true, false] {
        let dir = new_dir();
        fs::create_dir_all(dir.join("strikes")).unwrap();
        fs::write(dir.join("strikes/com.a"), "2\n").unwrap();
        let c = clock();
        let env = watch_env(&dir, &c, alive);
        let ids = unfinished(&dir, &["m1"]);
        // the reply was sent more than a window ago: a death now is outside the window
        let sent = if alive { 1000 } else { 1000 - i64::from(env.watch_window_ms) - 1 };
        watch_process(&env, APP_PID, "com.a", &ids, sent, None);
        assert!(!exists(&dir.join("strikes/com.a")), "alive={alive}");
        assert!(!exists(&disabled_path(&dir, "com.a", "m1")));
    }
}

#[test]
fn the_watcher_is_bounded_even_with_a_stuck_clock() {
    let _g = serial();
    let dir = new_dir();
    let c = clock();
    let mut env = watch_env(&dir, &c, true);
    env.sleep_ms = Arc::new({
        let c = c.clone();
        move |_| {
            c.sleeps.fetch_add(1, Ordering::SeqCst); // never advances time
        }
    });
    watch_process(&env, APP_PID, "com.a", &["m1".to_string()], 1000, None);
    assert!(c.sleeps.load(Ordering::SeqCst) <= (env.watch_window_ms / env.watch_step_ms));
}

#[test]
fn with_wait_exit_the_watcher_waits_once_for_the_whole_window() {
    let _g = serial();
    let dir = new_dir();
    let c = clock();
    let mut env = watch_env(&dir, &c, false);
    let asked = Arc::new(AtomicI32::new(0));
    let waits = Arc::new(AtomicI32::new(0));
    let (a, w, c2) = (asked.clone(), waits.clone(), c.clone());
    env.wait_exit = Some(Arc::new(move |_, ms| {
        w.fetch_add(1, Ordering::SeqCst);
        a.store(ms, Ordering::SeqCst);
        c2.t.fetch_add(2000, Ordering::SeqCst); // died 2 s into the window
    }));
    let ids = unfinished(&dir, &["m1"]);
    watch_process(&env, APP_PID, "com.a", &ids, 1000, None);
    assert_eq!((waits.load(Ordering::SeqCst), c.sleeps.load(Ordering::SeqCst)), (1, 0));
    assert_eq!(asked.load(Ordering::SeqCst), env.watch_window_ms);
    assert_eq!(fs::read_to_string(dir.join("strikes/com.a")).unwrap(), "1\n");
}

#[test]
fn our_own_hung_init_kill_is_never_a_strike() {
    let _g = serial();
    let dir = new_dir();
    let c = clock();
    let env = watch_env(&dir, &c, false);
    let ids = unfinished(&dir, &["m1"]);
    let recovered = AtomicBool::new(true);
    watch_process(&env, APP_PID, "com.a", &ids, 1000, Some(&recovered));
    assert!(!exists(&dir.join("strikes")));
}

#[test]
fn watchers_are_scheduled_after_the_ack_with_the_sent_ids_and_capped_at_16() {
    let _g = serial();
    // scheduled with the ids of the connection
    let dir = new_dir();
    let mut env = test_env(&dir);
    let jobs = Arc::new(Mutex::new(Vec::<Job>::new()));
    let j = jobs.clone();
    env.spawn_watcher = Some(Arc::new(move |job: Job| j.lock().unwrap().push(job)));
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    run_app(&env, &app_request(), |s| {
        send_ack(s);
        send_done(s, "m1");
        send_done(s, "m2");
    });
    d.join();
    assert_eq!(jobs.lock().unwrap().len(), 1);
    let before = conn::watchers_running();
    assert_eq!(before, 1);
    for job in jobs.lock().unwrap().drain(..) {
        job(); // runs against the (dead-pid) test env; releases the watcher slot
    }
    assert_eq!(conn::watchers_running(), 0);

    // cap: the 17th concurrent watcher is skipped
    let held = Arc::new(Mutex::new(Vec::<Job>::new()));
    for i in 0..18 {
        let dir = new_dir();
        let mut env = test_env(&dir);
        let h = held.clone();
        env.spawn_watcher = Some(Arc::new(move |job: Job| h.lock().unwrap().push(job)));
        let d = FakeDaemon::new(vec![module("m1")], &["A"]);
        env.connect_daemon = d.hook();
        env.peer_cred_override = Some(Arc::new(move |_| Some((APP_UID + (i as u32) * 100_000, APP_PID))));
        run_app(&env, &app_request(), |s| {
            send_ack(s);
            send_done(s, "m1");
        });
        d.join();
    }
    assert_eq!(held.lock().unwrap().len(), 16);
    for job in held.lock().unwrap().drain(..) {
        job();
    }
    assert_eq!(conn::watchers_running(), 0);
}

// ---------- limits and the async entry ----------

#[test]
fn per_uid_and_global_caps_give_empty_replies_and_counters_return_to_zero() {
    let _g = serial();
    let dir = new_dir();
    let mut env = test_env(&dir);
    env.max_inflight_per_uid = 2;
    let base = conn::inflight_total();
    // hold two slots of this uid
    let s1 = conn::Slot::acquire(APP_UID, &env).unwrap();
    let s2 = conn::Slot::acquire(APP_UID, &env).unwrap();
    assert!(conn::Slot::acquire(APP_UID, &env).is_none());
    assert_eq!(conn::inflight_for_uid(APP_UID), 2);
    let d = FakeDaemon::new(two_mods(), &["A", "B"]);
    env.connect_daemon = d.hook();
    expect_empty(&run_app(&env, &app_request(), |_| {}));
    assert_eq!(d.connects.load(Ordering::SeqCst), 0, "over the per-uid cap: no work at all");
    drop(s1);
    drop(s2);
    assert_eq!(conn::inflight_for_uid(APP_UID), 0);

    // global cap
    let mut env = test_env(&dir);
    env.max_inflight = base + 1;
    let other = conn::Slot::acquire(APP_UID + 100_000, &env).unwrap();
    assert!(conn::Slot::acquire(APP_UID, &env).is_none());
    other.release();
    other.release(); // idempotent
    assert_eq!(conn::inflight_total(), base);

    // normal and error exits both release
    let mut env = test_env(&dir);
    let d = FakeDaemon::new(vec![], &[]);
    env.connect_daemon = d.hook();
    expect_empty(&run_app(&env, &app_request(), |_| {}));
    expect_empty(&run_app(&env, b"garbage", |_| {}));
    d.join();
    assert_eq!(conn::inflight_total(), base);
}

#[test]
fn async_entry_returns_immediately_while_the_handler_blocks() {
    let _g = serial();
    let dir = new_dir();
    let mut env = test_env(&dir);
    let gate = Arc::new((Mutex::new(false), std::sync::Condvar::new()));
    let g = gate.clone();
    env.spawn = Some(Arc::new(move |job: Job| {
        let g = g.clone();
        thread::spawn(move || {
            let (m, cv) = &*g;
            let mut open = m.lock().unwrap();
            while !*open {
                open = cv.wait(open).unwrap();
            }
            drop(open);
            job();
        });
        true
    }));
    let d = FakeDaemon::new(vec![], &[]);
    env.connect_daemon = d.hook();
    let (mut app, comp) = UnixStream::pair().unwrap();
    let t0 = sys::mono_ms();
    assert!(handle_connection_async(OwnedFd::from(comp), &env));
    assert!(sys::mono_ms() - t0 < 100, "the provider's poll loop must not be held up");
    app.write_all(&app_request()).unwrap();
    let (m, cv) = &*gate;
    *m.lock().unwrap() = true;
    cv.notify_all();
    let (io, f) = sys::recv_frame(app.as_raw_fd(), sys::mono_ms() + 3000, None);
    assert_eq!(io, Io::Ok);
    assert_eq!(decode_reply(&f), Some(vec![]));
    d.join();
}

#[test]
fn async_entry_over_cap_or_spawn_failure_replies_empty_and_runs_nothing() {
    let _g = serial();
    // spawn fails
    let dir = new_dir();
    let mut env = test_env(&dir);
    env.spawn = Some(Arc::new(|_job: Job| false));
    let base = conn::inflight_total();
    let (mut app, comp) = UnixStream::pair().unwrap();
    assert!(!handle_connection_async(OwnedFd::from(comp), &env));
    let (io, f) = sys::recv_frame(app.as_raw_fd(), sys::mono_ms() + 1000, None);
    assert_eq!((io, decode_reply(&f)), (Io::Ok, Some(vec![])));
    assert!(app.write(b"x").is_err(), "companion side is closed");
    assert_eq!(conn::inflight_total(), base, "slot released");

    // over the cap: the spawn hook is never called
    let mut env = test_env(&dir);
    env.max_inflight_per_uid = 0;
    let called = Arc::new(AtomicBool::new(false));
    let c = called.clone();
    env.spawn = Some(Arc::new(move |_job: Job| {
        c.store(true, Ordering::SeqCst);
        true
    }));
    let (app, comp) = UnixStream::pair().unwrap();
    assert!(!handle_connection_async(OwnedFd::from(comp), &env));
    let (io, f) = sys::recv_frame(app.as_raw_fd(), sys::mono_ms() + 1000, None);
    assert_eq!((io, decode_reply(&f)), (Io::Ok, Some(vec![])));
    assert!(!called.load(Ordering::SeqCst));
}

#[test]
fn the_handler_keeps_serving_after_the_provider_closes_its_copy_of_the_fd() {
    let _g = serial();
    // OnModuleConnected duplicates the fd before returning because the provider closes the original
    // right after the callback; this is the same shape: close the original, serve through the dup.
    let dir = new_dir();
    let env = test_env(&dir);
    let d = FakeDaemon::new(vec![], &[]);
    let mut env = env;
    env.connect_daemon = d.hook();
    let (mut app, comp) = UnixStream::pair().unwrap();
    let own = sys::dup_cloexec(comp.as_raw_fd()).unwrap();
    drop(comp); // the provider's close
    assert!(handle_connection_async(own, &env));
    app.write_all(&app_request()).unwrap();
    let (io, f) = sys::recv_frame(app.as_raw_fd(), sys::mono_ms() + 3000, None);
    assert_eq!((io, decode_reply(&f)), (Io::Ok, Some(vec![])));
    d.join();
}

// ---------- sockets ----------

#[test]
fn connect_unix_missing_and_listening() {
    let _g = serial();
    assert!(sys::connect_unix("/nonexistent/vxh.sock", 100).is_none());
    assert!(sys::connect_unix("", 100).is_none());
    let dir = new_dir();
    let path = dir.join("s.sock");
    let l = std::os::unix::net::UnixListener::bind(&path).unwrap();
    let fd = sys::connect_unix(path.to_str().unwrap(), 500).expect("connects");
    let (srv, _) = l.accept().unwrap();
    // the returned fd is blocking again: a write/read round trip works
    let mut c = UnixStream::from(fd);
    c.write_all(b"hi").unwrap();
    let mut buf = [0u8; 2];
    std::io::Read::read_exact(&mut &srv, &mut buf).unwrap();
    assert_eq!(&buf, b"hi");
}

#[test]
fn companion_module_is_exported_with_the_zygisk_next_layout() {
    let _g = serial();
    let m = &vector_hyos_companion::ffi::zn_companion_module;
    assert_eq!(m.target_api_version, 4);
    assert_eq!(std::mem::size_of::<vector_hyos_companion::ffi::ZygiskNextCompanionModule>(), 24);
    (m.on_companion_loaded)(); // must not panic
}

#[test]
fn proc_helpers_read_this_process() {
    let _g = serial();
    let me = std::process::id() as i32;
    assert!(sys::pid_alive(me));
    assert!(!sys::pid_alive(0x7fff_fffe));
    assert_eq!(sys::pid_uid(me), i64::from(unsafe { libc::getuid() }));
    assert_eq!(sys::pid_uid(0x7fff_fffe), -1);
}
