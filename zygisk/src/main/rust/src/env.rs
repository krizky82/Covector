//! Everything the connection logic needs from the outside world, so tests can swap it. The
//! production values come from [`Env::production`].

use std::ffi::CString;
use std::os::fd::{OwnedFd, RawFd};
use std::path::PathBuf;
use std::sync::{Arc, OnceLock};

use crate::protocol::{daemon_socket_path, state_root};
use crate::sys;

pub type Job = Box<dyn FnOnce() + Send + 'static>;


// Timeout budget (all bounded; see also the loader's recv timeout in loader.h and the daemon's
// EXCHANGE_TIMEOUT_MS in HyosSocketServer.kt):
//   daemon    1000 ms  whole exchange per connection (it gives up first and closes => EOF here)
//   companion 1200 ms  ONE shared deadline for connect + send Request + full Reply from the daemon
//             1500 ms  reading the app's Request; 1500 ms sending the Reply to the app
//   loader    2000 ms  app side: send Request + receive the whole Reply (> companion 1200 + margin)
// Whichever side gives up first closes, and the companion answers the app with an empty reply either
// way; the loader just has to wait longer than the companion's daemon budget.
pub const DAEMON_BUDGET_MS: i32 = 1200;
pub const APP_READ_MS: i32 = 1500;
pub const APP_SEND_MS: i32 = 1500;

/// Max concurrent crash watchers; beyond this, watching is skipped.
pub const MAX_WATCHERS: i32 = 16;

pub type PeerCredFn = Arc<dyn Fn(RawFd) -> Option<(u32, i32)> + Send + Sync>;
pub type LabelLibFn = Arc<dyn Fn(RawFd, &str) + Send + Sync>;
pub type KillVerifiedFn = Arc<dyn Fn(i32, u32) -> Option<bool> + Send + Sync>;

#[derive(Clone)]
pub struct Env {
    /// Root of `sentinel/`, `disabled/`, `strikes/` and the daemon's `scope` snapshot.
    pub state_dir: PathBuf,
    /// A connected stream socket to the daemon, or `None`. The default bounds `connect()`.
    pub connect_daemon: Arc<dyn Fn() -> Option<OwnedFd> + Send + Sync>,
    /// Wall-clock ms (sentinel age).
    pub now_ms: Arc<dyn Fn() -> i64 + Send + Sync>,
    /// Monotonic ms for the watch window; `None`: the real clock.
    pub mono_ms: Option<Arc<dyn Fn() -> i64 + Send + Sync>>,
    /// True while the process exists and is not a zombie.
    pub pid_alive: Arc<dyn Fn(i32) -> bool + Send + Sync>,
    /// Sleep used by the polling watcher.
    pub sleep_ms: Arc<dyn Fn(i32) + Send + Sync>,
    /// Blocks until the pid exits or `ms` passed. `None`: the watcher polls `pid_alive` every step.
    pub wait_exit: Option<Arc<dyn Fn(i32, i32) + Send + Sync>>,
    /// Test-only: replaces SO_PEERCRED (`None` result = failure).
    pub peer_cred_override: Option<PeerCredFn>,
    /// Test-only: replaces the daemon-side SO_PEERCRED check. The real companion requires the daemon
    /// socket peer to be root; tests over socketpairs substitute their own identity.
    pub daemon_peer_cred_override: Option<PeerCredFn>,
    /// Runs a crash-watcher job. `None`: a detached thread.
    pub spawn_watcher: Option<Arc<dyn Fn(Job) + Send + Sync>>,
    /// Runs one connection handler; returns false if it could not be started (the job is then
    /// never run). `None`: a detached thread.
    pub spawn: Option<Arc<dyn Fn(Job) -> bool + Send + Sync>>,
    /// Hung-init recovery: real uid of a live pid (-1 if unknown) and kill(2). Either missing
    /// means a hung app is never killed.
    pub pid_uid_fn: Option<Arc<dyn Fn(i32) -> i64 + Send + Sync>>,
    pub kill_fn: Option<Arc<dyn Fn(i32, i32) -> i32 + Send + Sync>>,
    /// Relabels a memfd library fd (never called for APK-backed entries). `None`: the real relabel.
    pub label_lib_fd: Option<LabelLibFn>,
    /// Signals a hung app through a uid-verified pidfd. `None` result from the hook: pidfd is
    /// unavailable and the caller must fall back to the re-checked kill_fn.
    pub kill_verified_fn: Option<KillVerifiedFn>,

    pub app_read_timeout_ms: i32,
    pub daemon_timeout_ms: i32,
    pub app_send_timeout_ms: i32,
    /// Waiting for the app's kAck after a non-empty reply.
    pub ack_wait_ms: i32,
    /// Waiting for kDone frames (then: hung-init recovery).
    pub done_wait_ms: i32,
    /// Early-death window and watcher poll interval.
    pub watch_window_ms: i32,
    pub watch_step_ms: i32,
    /// A live owner's sentinel younger than this is not a leftover.
    pub sentinel_in_progress_ms: i32,
    pub max_inflight: i32,
    pub max_inflight_per_uid: i32,
}

impl Env {
    /// The real daemon socket, /proc based liveness, pidfd watching, detached threads.
    ///
    /// Built once, not per connection: the state path and the daemon socket path are immutable for
    /// the life of an installed module, and `CString::new` was being paid on every scoped app start.
    /// Clones share the same closures and path, so a watcher keeps the environment cheaply.
    pub fn production() -> Env {
        Self::production_shared().clone()
    }

    /// The shared production environment. Hot paths use this directly; tests clone it and override
    /// individual hooks.
    pub fn production_shared() -> &'static Env {
        static PRODUCTION: OnceLock<Env> = OnceLock::new();
        PRODUCTION.get_or_init(|| {
            let state_dir = PathBuf::from(state_root());
            let socket = CString::new(daemon_socket_path()).ok().map(Arc::new);
            Env {
            state_dir,
            connect_daemon: Arc::new(move || {
                socket.as_ref().and_then(|s| sys::connect_unix_c(s, DAEMON_BUDGET_MS))
            }),
            now_ms: Arc::new(sys::wall_ms),
            mono_ms: None,
            pid_alive: Arc::new(sys::pid_alive),
            sleep_ms: Arc::new(|ms| std::thread::sleep(std::time::Duration::from_millis(ms.max(0) as u64))),
            wait_exit: Some(Arc::new(sys::wait_exit)),
            peer_cred_override: None,
            daemon_peer_cred_override: None,
            spawn_watcher: None,
            spawn: None,
            pid_uid_fn: Some(Arc::new(sys::pid_uid)),
            kill_fn: Some(Arc::new(sys::kill)),
            kill_verified_fn: Some(Arc::new(sys::kill_verified)),
            label_lib_fd: None,
            app_read_timeout_ms: APP_READ_MS,
            daemon_timeout_ms: DAEMON_BUDGET_MS,
            app_send_timeout_ms: APP_SEND_MS,
            ack_wait_ms: 3000,
            done_wait_ms: 10_000,
            watch_window_ms: 10_000,
            watch_step_ms: 1000,
            sentinel_in_progress_ms: 30_000,
            max_inflight: 32,
            max_inflight_per_uid: 4,
            }
        })
    }

    pub fn mono(&self) -> i64 {
        self.mono_ms.as_ref().map_or_else(sys::mono_ms, |f| f())
    }
}
