//! One app connection, from the kernel-verified identity to the end of the module-load watch.
//!
//! Flow ([`serve_connection`]):
//!  1. Identity comes ONLY from SO_PEERCRED on the app socket (uid, pid); the uid in the app's Request
//!     body is ignored. Right after that an in-flight slot is taken: at most `max_inflight` connections
//!     in total and `max_inflight_per_uid` per peer uid, else an empty reply. (Done by the callers.)
//!  2. Read one Request frame (bounded size, bounded time). Non-app uids and unsafe package names get
//!     an empty reply.
//!  3. If a current scope snapshot says nothing is scoped to the package, reply empty (no daemon trip).
//!  4. Otherwise forward a NEW Request {peer uid, package, process} to the daemon and receive the
//!     Reply plus one fd per module (SCM_RIGHTS) within ONE `daemon_timeout_ms` deadline that also
//!     covers connect(). Any problem => empty reply (fail open: the app starts unmodified).
//!  5. Only if the daemon returned at least one module (it verified the package belongs to the peer
//!     uid) are leftover sentinels of the package turned into `disabled` markers; a forged package
//!     name therefore never reaches the state dir.
//!  6. Drop disabled modules and modules with unsafe ids; write a sentinel for each module about to be
//!     sent (recording its index in the reply); send reply bytes + fds in one sendmsg. A memfd library
//!     is relabelled for app domains first; an APK-backed one (lib_offset > 0) is the module's
//!     installed APK and keeps its own label.
//!  7. Wait `ack_wait_ms` for the app's kAck ("reply decoded, loading begins"). No valid kAck is a
//!     delivery failure, not a module fault: the sentinels just written are removed, nothing is
//!     blamed, nothing is watched.
//!  8. After the kAck: start the early-death watcher, then wait (bounded) for kDone frames that clear
//!     sentinels. Hung init: if `done_wait_ms` passes with modules still pending, the app's end is
//!     open and /proc/<pid> is still the peer (same uid), the FIRST pending module gets a disabled
//!     marker, pending sentinels are removed and the app is SIGKILLed.
//!
//! Known small windows (accepted): a late kAck finds the companion gone (modules load unprotected
//! for that one start); the watcher can see the process dead before the last kDone was drained, so a
//! module that finished can look unfinished on exactly the STRIKE_LIMIT-th consecutive death.

use std::collections::HashMap;
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::sync::{Arc, Mutex};

use crate::env::{Env, Job, MAX_WATCHERS};
use crate::log::{error, info, warn};
use crate::protocol::{self, ModuleEntry};
use crate::state;
use crate::sys::{self, Io};
use crate::{is_target_uid, safe_component, scope};

// ---------- connection limits ----------

#[derive(Default)]
struct Inflight {
    total: i32,
    by_uid: HashMap<u32, i32>,
}

static INFLIGHT: Mutex<Option<Inflight>> = Mutex::new(None);

fn with_inflight<R>(f: impl FnOnce(&mut Inflight) -> R) -> R {
    let mut g = INFLIGHT.lock().unwrap_or_else(|e| e.into_inner());
    f(g.get_or_insert_with(Inflight::default))
}

/// One in-flight slot (global + per uid), released on drop or by [`Slot::release`].
pub struct Slot {
    uid: u32,
    held: AtomicBool,
}

impl Slot {
    pub fn acquire(uid: u32, env: &Env) -> Option<Slot> {
        with_inflight(|s| {
            let per_uid = s.by_uid.get(&uid).copied().unwrap_or(0);
            if s.total >= env.max_inflight || per_uid >= env.max_inflight_per_uid {
                return None;
            }
            *s.by_uid.entry(uid).or_insert(0) += 1;
            s.total += 1;
            Some(Slot { uid, held: AtomicBool::new(true) })
        })
    }

    /// Gives the slot back now (idempotent).
    pub fn release(&self) {
        if self.held.swap(false, Ordering::SeqCst) {
            with_inflight(|s| {
                s.total -= 1;
                if let Some(n) = s.by_uid.get_mut(&self.uid) {
                    *n -= 1;
                    if *n <= 0 {
                        s.by_uid.remove(&self.uid);
                    }
                }
            });
        }
    }
}

impl Drop for Slot {
    fn drop(&mut self) {
        self.release();
    }
}

/// Test hooks: current in-flight counts (global / for one peer uid).
pub fn inflight_total() -> i32 {
    with_inflight(|s| s.total)
}
pub fn inflight_for_uid(uid: u32) -> i32 {
    with_inflight(|s| s.by_uid.get(&uid).copied().unwrap_or(0))
}

// ---------- replies ----------

fn send_empty(app: RawFd, env: &Env) {
    if let Some(b) = protocol::encode_reply(&[]) {
        sys::send_all(app, &b, &[], sys::mono_ms() + env.app_send_timeout_ms as i64);
    }
}

fn peer_cred(fd: RawFd, env: &Env) -> Option<(u32, i32)> {
    match &env.peer_cred_override {
        Some(f) => f(fd),
        None => sys::peer_cred(fd),
    }
}

// ---------- daemon exchange ----------

/// Sends `req` to the daemon and returns its modules with their fds, all within ONE deadline
/// (the connect time is charged to it). EOF counts as failure.
fn query_daemon(env: &Env, req: &[u8]) -> Option<(Vec<ModuleEntry>, Vec<OwnedFd>)> {
    let deadline = sys::mono_ms() + env.daemon_timeout_ms as i64;
    let Some(d) = (env.connect_daemon)() else {
        warn("daemon unreachable");
        return None;
    };
    // The daemon socket is root-owned: never trust a reply from a different peer, even if an
    // attacker managed to create a socket at the path.
    let cred = match &env.daemon_peer_cred_override {
        Some(f) => f(d.as_raw_fd()),
        None => sys::peer_cred(d.as_raw_fd()),
    };
    if !matches!(cred, Some((0, _))) {
        warn("daemon peer is not root, ignoring reply");
        return None;
    }
    if !sys::send_all(d.as_raw_fd(), req, &[], deadline) {
        return None;
    }
    let mut fds = Vec::new();
    let (io, frame) = sys::recv_frame(d.as_raw_fd(), deadline, Some(&mut fds));
    if io != Io::Ok {
        return None;
    }
    let mods = protocol::decode_reply(&frame)?;
    if fds.len() != mods.len() {
        warn(&format!("daemon fd count {} != modules {}", fds.len(), mods.len()));
        return None;
    }
    if fds.iter().any(|f| !sys::is_regular_fd(f.as_raw_fd())) {
        warn("daemon sent a non-regular library fd, ignoring reply");
        return None;
    }
    Some((mods, fds))
}

// ---------- waiting for the app ----------

/// The app's kAck after a non-empty reply: true only for one valid kAck frame within `ack_wait_ms`.
fn wait_for_ack(app: RawFd, env: &Env) -> bool {
    let (io, f) = sys::recv_frame(app, sys::mono_ms() + env.ack_wait_ms as i64, None);
    io == Io::Ok && protocol::decode_ack(&f)
}

/// Hung init (the done wait timed out): disable the first still-pending module (the one whose init
/// never returned; later ones never started and only lose their sentinel), then SIGKILL the app, but
/// only while its connection is open and /proc/<pid> still is the peer (same uid), so a recycled pid
/// or an unrelated process is never killed.
fn recover_hung_app(app: RawFd, env: &Env, pkg: &str, uid: u32, pid: i32, pending: &[String], recovered: &AtomicBool) {
    if pid <= 1 || !sys::peer_open(app) {
        return;
    }
    let Some(hung) = pending.first() else { return };

    // Prefer a pidfd pinned and uid-verified in one shot: a recycled pid can never be signalled.
    // A pre-5.3 kernel has no pidfd: fall through to the hook-based, re-checked kill below.
    if let Some(kill_verified) = &env.kill_verified_fn {
        match kill_verified(pid, uid) {
            Some(true) => {
                // Set only after the kill succeeded: toggling a shared flag the watcher reads can
                // swallow a genuine strike in the window before the kill is attempted.
                recovered.store(true, Ordering::SeqCst);
                state::mark_disabled(&env.state_dir, pkg, hung);
                for id in pending {
                    state::clear_sentinel(&env.state_dir, pkg, id, pid);
                }
                warn(&format!("{pkg} (pid {pid}) hung in init of module {hung} ({} later module(s) not started), killing", pending.len() - 1));
                return;
            }
            Some(false) => {
                warn(&format!("{pkg} (pid {pid}) hung in module init but could not be verified; not killed"));
                return;
            }
            None => {} // pidfd unavailable or signal failed: fall through to kill_fn
        }
    }

    // Hook-based fallback (tests, or kernels without pidfd): re-verify immediately before the
    // irreversible kill to keep the pid-reuse window as small as possible.
    let (Some(pid_uid), Some(kill)) = (&env.pid_uid_fn, &env.kill_fn) else { return };
    let proc_uid = pid_uid(pid);
    if proc_uid < 0 || proc_uid != i64::from(uid) || !sys::peer_open(app) {
        warn(&format!("{pkg} (pid {pid}) hung in module init but could not be verified; not killed"));
        return;
    }
    recovered.store(true, Ordering::SeqCst); // before the kill: the watcher must not count it
    state::mark_disabled(&env.state_dir, pkg, hung);
    for id in pending {
        state::clear_sentinel(&env.state_dir, pkg, id, pid);
    }
    warn(&format!("{pkg} (pid {pid}) hung in init of module {hung} ({} later module(s) not started), killing", pending.len() - 1));
    kill(pid, libc::SIGKILL);
}

fn wait_for_done(app: RawFd, env: &Env, pkg: &str, uid: u32, pid: i32, ids: &[String], recovered: &AtomicBool) {
    let mut pending: Vec<String> = ids.to_vec(); // reply order
    let deadline = sys::mono_ms() + env.done_wait_ms as i64;
    while !pending.is_empty() {
        let (io, f) = sys::recv_frame(app, deadline, None);
        if io != Io::Ok {
            // EOF / junk: the next start decides via the sentinels. Timeout: hung init.
            if io == Io::Fail && sys::mono_ms() >= deadline {
                recover_hung_app(app, env, pkg, uid, pid, &pending, recovered);
            }
            return;
        }
        let Some(id) = protocol::decode_done(&f) else { return };
        let Some(at) = pending.iter().position(|p| *p == id) else { continue };
        pending.remove(at);
        state::clear_sentinel(&env.state_dir, pkg, &id, pid);
    }
}

// ---------- early-death watcher ----------

static WATCHERS: AtomicI32 = AtomicI32::new(0);

/// Releases a watcher slot on every exit path: normal completion, panic inside a test hook, or a
/// job that was queued but never run (the hook drops the job, which drops this guard).
struct WatcherGuard;

impl Drop for WatcherGuard {
    fn drop(&mut self) {
        WATCHERS.fetch_sub(1, Ordering::SeqCst);
    }
}

/// Early-death watcher body (normally a detached thread). Polls (or pidfd-waits for) the app pid for
/// up to `watch_window_ms` after the reply was sent. Death inside the window adds a strike only if
/// some module of that connection is still unfinished; otherwise nobody can be blamed and strikes
/// reset. A death caused by our own hung-init SIGKILL (`recovered`) is never a strike. Surviving the
/// window deletes the strikes file.
pub fn watch_process(env: &Env, pid: i32, pkg: &str, ids: &[String], reply_sent_mono_ms: i64, recovered: Option<&AtomicBool>) {
    let step = if env.watch_step_ms > 0 { env.watch_step_ms } else { 1000 };
    let steps = (env.watch_window_ms / step).clamp(1, 600);
    for _ in 0..steps {
        if let Some(wait) = &env.wait_exit {
            let left = i64::from(env.watch_window_ms) - (env.mono() - reply_sent_mono_ms);
            wait(pid, left.clamp(1, i64::from(i32::MAX)) as i32);
        } else {
            (env.sleep_ms)(step);
        }
        let elapsed = env.mono() - reply_sent_mono_ms;
        if !(env.pid_alive)(pid) {
            if recovered.is_some_and(|r| r.load(Ordering::SeqCst)) {
                state::clear_strikes(&env.state_dir, pkg); // our own kill: not a strike, reset old ones
                return;
            }
            if elapsed < i64::from(env.watch_window_ms) {
                state::add_strike(&env.state_dir, pkg, pid, ids);
            } else {
                state::clear_strikes(&env.state_dir, pkg);
            }
            return;
        }
        if elapsed >= i64::from(env.watch_window_ms) {
            break;
        }
    }
    state::clear_strikes(&env.state_dir, pkg); // survived the window (or the bounded loop ran out)
}

fn spawn_detached(job: Job) -> bool {
    std::thread::Builder::new().spawn(job).is_ok()
}

fn start_watcher(env: &Env, pid: i32, pkg: &str, ids: Vec<String>, sent_mono_ms: i64, recovered: Arc<AtomicBool>) {
    let mut cur = WATCHERS.load(Ordering::SeqCst);
    loop {
        if cur >= MAX_WATCHERS {
            warn("watcher cap reached, not watching");
            return;
        }
        match WATCHERS.compare_exchange_weak(cur, cur + 1, Ordering::SeqCst, Ordering::SeqCst) {
            Ok(_) => break,
            Err(c) => cur = c,
        }
    }
    let (e, pkg) = (env.clone(), pkg.to_string());
    let guard = WatcherGuard; // owns the slot just acquired
    let job: Job = Box::new(move || {
        let _guard = guard; // released when the job finishes, panics, or is dropped unrun
        let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            watch_process(&e, pid, &pkg, &ids, sent_mono_ms, Some(&recovered));
        }));
    });
    match &env.spawn_watcher {
        Some(f) => f(job),
        None => {
            let _ = spawn_detached(job); // a failed spawn drops the job and its guard
        }
    }
}

/// Test hook: currently running watchers.
pub fn watchers_running() -> i32 {
    WATCHERS.load(Ordering::SeqCst)
}

// ---------- the connection ----------

fn label_lib(env: &Env, fd: RawFd, id: &str) {
    match &env.label_lib_fd {
        Some(f) => f(fd, id),
        None => {
            #[cfg(target_os = "android")]
            if let Err(e) = sys::label_fd_for_apps(fd) {
                warn(&format!("companion: cannot relabel lib fd of {id} (errno={})", e.raw_os_error().unwrap_or(0)));
            }
            #[cfg(not(target_os = "android"))]
            let _ = (fd, id);
        }
    }
}

/// Serves one app connection synchronously (identity and slot already settled). Does not close
/// `app`; the caller owns it.
pub fn serve_connection(app: RawFd, env: &Env, uid: u32, pid: i32) {
    let (io, frame) = sys::recv_frame(app, sys::mono_ms() + env.app_read_timeout_ms as i64, None);
    let body = if io == Io::Ok { protocol::decode_request(&frame) } else { None };
    let Some(body) = body else {
        warn(&format!("bad app request (io={io:?} frame={} peer uid={uid} pid={pid})", frame.len()));
        send_empty(app, env);
        return;
    };
    if !is_target_uid(uid) || !safe_component(&body.package) {
        warn(&format!("companion: request rejected (uid={uid} package={})", body.package));
        send_empty(app, env);
        return;
    }
    let pkg = body.package.as_str();
    info(&format!("companion: request uid={uid} package={pkg} process={}", body.process));

    // Nothing scoped to this app (per a snapshot of the config that is still current): no daemon trip.
    if scope::says_unscoped(&env.state_dir, pkg, uid / 100_000) {
        info(&format!("companion: {pkg} has no scoped modules (snapshot)"));
        send_empty(app, env);
        return;
    }

    // Identity from the kernel, never from the body.
    let Some(fwd) = protocol::encode_request(&protocol::Request { uid, package: pkg.to_string(), process: body.process.clone() }) else {
        send_empty(app, env);
        return;
    };
    let Some((mods, lib_fds)) = query_daemon(env, &fwd) else {
        warn(&format!("companion: daemon query failed for {pkg}"));
        send_empty(app, env);
        return;
    };
    info(&format!("companion: daemon returned {} module(s) for {pkg}", mods.len()));
    if mods.is_empty() {
        send_empty(app, env);
        return;
    }
    // Only a package the daemon confirmed (owned by the peer uid, with modules) touches state files.
    state::process_leftover_sentinels(&env.state_dir, pkg, pid, (env.now_ms)(), i64::from(env.sentinel_in_progress_ms), &*env.pid_alive);

    let mut kept: Vec<ModuleEntry> = Vec::new();
    let mut kept_fds: Vec<OwnedFd> = Vec::new();
    let mut kept_ids: Vec<String> = Vec::new();
    let written_ms = (env.now_ms)(); // one timestamp for the whole run
    for (m, fd) in mods.into_iter().zip(lib_fds) {
        if !safe_component(&m.id)
            || state::path_exists(&state::disabled_path(&env.state_dir, pkg, &m.id))
            || !state::write_sentinel(&env.state_dir, pkg, &m.id, pid, written_ms, kept_ids.len())
        {
            continue; // `fd` closes here
        }
        if m.lib_offset == 0 {
            // A memfd copy; an APK fd keeps its own label.
            label_lib(env, fd.as_raw_fd(), &m.id);
        }
        kept_ids.push(m.id.clone());
        kept_fds.push(fd);
        kept.push(m);
    }

    // `kept` is a subset of a decoded reply: within limits.
    let reply = protocol::encode_reply(&kept);
    let raw: Vec<RawFd> = kept_fds.iter().map(|f| f.as_raw_fd()).collect();
    let sent = reply.as_ref().is_some_and(|r| sys::send_all(app, r, &raw, sys::mono_ms() + env.app_send_timeout_ms as i64));
    let send_errno = if sent { 0 } else { std::io::Error::last_os_error().raw_os_error().unwrap_or(0) };
    drop(kept_fds); // the app has its own copies now
    info(&format!("companion: reply to {pkg} sent={} kept={} errno={}", u8::from(sent), kept.len(), send_errno));
    if !sent {
        for id in &kept_ids {
            state::clear_sentinel(&env.state_dir, pkg, id, pid);
        }
        if reply.is_none() {
            send_empty(app, env);
        }
        return;
    }
    if kept_ids.is_empty() {
        return;
    }
    let sent_mono_ms = env.mono();

    // No kAck (timeout, EOF, wrong frame): the app never got to loading modules, so nothing that
    // happens to it can be blamed on a module. Drop the sentinels; no markers, strikes or watcher.
    if !wait_for_ack(app, env) {
        for id in &kept_ids {
            state::clear_sentinel(&env.state_dir, pkg, id, pid);
        }
        warn(&format!("companion: no ack from {pkg} (pid {pid}): reply not delivered, nothing blamed"));
        return;
    }
    let recovered = Arc::new(AtomicBool::new(false)); // set by the hung-init recovery
    start_watcher(env, pid, pkg, kept_ids.clone(), sent_mono_ms, recovered.clone());
    wait_for_done(app, env, pkg, uid, pid, &kept_ids, &recovered);
}

/// Synchronous variant: reads the peer, takes a slot, serves, releases. Does not close `app`.
pub fn handle_connection(app: RawFd, env: &Env) {
    let Some((uid, pid)) = peer_cred(app, env) else {
        warn("SO_PEERCRED failed");
        send_empty(app, env);
        return;
    };
    info(&format!("companion: connection from uid={uid} pid={pid}"));
    let Some(slot) = Slot::acquire(uid, env) else {
        warn(&format!("too many connections (uid {uid}), empty reply"));
        send_empty(app, env);
        return;
    };
    serve_connection(app, env, uid, pid);
    drop(slot);
}

/// What `onModuleConnected` runs. The provider calls it synchronously in its single poll loop, so it
/// must not block: it reads SO_PEERCRED, takes the slot, then hands the rest to `env.spawn` (default:
/// a detached thread), which closes `app` when done. Takes ownership of `app` on every path:
/// PeerCred failure, over-cap or spawn failure => bounded empty reply + close, right here. Returns
/// true iff a handler was started.
pub fn handle_connection_async(app: OwnedFd, env: &Env) -> bool {
    let Some((uid, pid)) = peer_cred(app.as_raw_fd(), env) else {
        warn("SO_PEERCRED failed");
        send_empty(app.as_raw_fd(), env);
        return false;
    };
    info(&format!("companion: connection from uid={uid} pid={pid}"));
    let Some(slot) = Slot::acquire(uid, env) else {
        warn(&format!("too many connections (uid {uid}), empty reply"));
        send_empty(app.as_raw_fd(), env);
        return false;
    };
    let app = Arc::new(app);
    let slot = Arc::new(slot);
    let job: Job = {
        let (app, slot, env) = (app.clone(), slot.clone(), env.clone());
        Box::new(move || {
            let r = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| serve_connection(app.as_raw_fd(), &env, uid, pid)));
            if r.is_err() {
                error("companion: exception while handling connection");
            }
            slot.release(); // the job object may outlive the run (a test keeps it)
            drop(app);
        })
    };
    let started = match &env.spawn {
        Some(f) => std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| f(job))).unwrap_or(false),
        None => spawn_detached(job),
    };
    if !started {
        error("companion: cannot start a connection handler, empty reply");
        slot.release();
        send_empty(app.as_raw_fd(), env);
    }
    started
}
