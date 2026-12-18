#pragma once
// Root companion bridge: HyperOS app (via ZN connectCompanion) <-> Vector daemon socket.
// Host-testable: all OS-facing behaviour that tests need to control goes through CompanionEnv.
#include <sys/types.h>

#include <atomic>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

namespace vector::hyos {

inline constexpr const char* kDefaultStateDir = "/data/adb/vector/hyos";

// Timeout budget (all bounded; see also loader.h kLoaderRecvTimeoutMs and the daemon's
// EXCHANGE_TIMEOUT_MS in HyosSocketServer.kt):
//   daemon    1000 ms  whole exchange per connection (it gives up first and closes => EOF here)
//   companion 1200 ms  ONE shared deadline for connect + send Request + full Reply from the daemon
//             1500 ms  reading the app's Request; 1500 ms sending the Reply to the app
//   loader    2000 ms  app side: send Request + receive the whole Reply (> companion 1200 + margin)
// The companion's daemon budget does not have to exceed the daemon's: whichever side gives up first
// closes, and the companion answers the app with an empty reply either way. What matters is that the
// loader waits longer than the companion's daemon budget, so a slow-but-successful daemon answer
// still reaches the app instead of being dropped by a loader that already gave up.
inline constexpr int kCompanionDaemonBudgetMs = 1200;
inline constexpr int kCompanionAppReadMs = 1500;
inline constexpr int kCompanionAppSendMs = 1500;

struct CompanionEnv {
    // Returns a connected stream socket to the daemon, or -1. The default bounds connect() by
    // daemon_timeout_ms; the time it takes is charged to the same shared daemon deadline.
    std::function<int()> connect_daemon;
    // Root of sentinel/, disabled/, strikes/.
    std::string state_dir = kDefaultStateDir;
    // Wall-clock milliseconds (used for sentinel age and the early-death window).
    std::function<int64_t()> now_ms;
    // Monotonic milliseconds for durations (watch window). Empty: steady_clock.
    std::function<int64_t()> mono_ms;
    // True while the process exists and is not a zombie.
    std::function<bool(pid_t)> pid_alive;
    // Sleep used by the crash watcher.
    std::function<void(int ms)> sleep_ms;
    // Optional: blocks until `pid` exits or `ms` elapsed, whichever is first (the default uses a
    // pidfd, so the watcher wakes once). Empty: the watcher polls pid_alive every watch_step_ms.
    std::function<void(pid_t pid, int ms)> wait_exit;
    // Test-only: replaces SO_PEERCRED. Return false to simulate a failure.
    std::function<bool(int fd, uid_t* uid, pid_t* pid)> peer_cred_override;
    // Runs a crash-watcher job. Default (empty): a detached std::thread. Tests can capture the job
    // and run it synchronously.
    std::function<void(std::function<void()>)> spawn_watcher;
    // Runs one connection handler (HandleConnectionAsync). Returns false (or throws) if the job
    // could not be started; the job is then never run. Default (empty): a detached std::thread.
    std::function<bool(std::function<void()>)> spawn;
    // Hung-init recovery. pid_uid_fn: real uid of the live process `pid` (from /proc/<pid>/status),
    // or -1 if it does not exist / cannot be read. kill_fn: kill(2). When either is empty (the
    // default for a hand-built env), a hung app is never killed. DefaultEnv() sets both.
    std::function<int64_t(pid_t)> pid_uid_fn;
    std::function<int(pid_t, int)> kill_fn;

    int app_read_timeout_ms = kCompanionAppReadMs;  // reading the app's Request
    int daemon_timeout_ms = kCompanionDaemonBudgetMs;  // ONE deadline: connect + send + full reply
    int app_send_timeout_ms = kCompanionAppSendMs;  // sending the reply to the app
    int ack_wait_ms = 3000;           // waiting for the app's kAck after a non-empty reply
    int done_wait_ms = 10000;         // waiting for kDone frames (then: hung-init recovery)
    int watch_window_ms = 10000;      // early-death window
    int watch_step_ms = 1000;         // watcher poll interval
    int sentinel_in_progress_ms = 30000;  // a live owner's sentinel younger than this is not leftover
    // Concurrency limits, checked right after SO_PEERCRED; over a cap => empty reply.
    int max_inflight = 32;          // all connections being handled
    int max_inflight_per_uid = 4;   // per peer uid
};

// Production environment (real daemon socket, /proc based liveness, detached watcher threads).
CompanionEnv DefaultEnv();

// Connects to a unix stream socket at `path` with a timeout. Returns fd or -1.
int ConnectUnix(const char* path, int timeout_ms);

// Serves one app connection synchronously. Does NOT close app_fd (the caller does).
void HandleConnection(int app_fd, const CompanionEnv& env);

// What onModuleConnected runs (the provider calls it synchronously in its single poll loop, so it
// must not block): reads SO_PEERCRED, takes the in-flight slot, then hands the rest of the
// connection to env.spawn (default: a detached thread), which closes app_fd when done. Takes
// ownership of app_fd on every path: PeerCred failure, over-cap or spawn failure => bounded empty
// reply + close, right here. Returns true iff a handler was started.
bool HandleConnectionAsync(int app_fd, const CompanionEnv& env);

// Early-death watcher body (normally run on a detached thread). Exposed for tests.
// reply_sent_mono_ms is the monotonic time (env.mono_ms / steady_clock) the reply was sent.
// `recovered` (may be null) is set by the hung-init recovery of the same connection before it
// SIGKILLs the app; a death seen after that is not a strike.
void WatchProcess(const CompanionEnv& env, pid_t pid, const std::string& package,
                  const std::vector<std::string>& sent_ids, int64_t reply_sent_mono_ms,
                  const std::atomic<bool>* recovered = nullptr);

// Test hooks: current in-flight connection counts (global / for one peer uid).
int InflightForTest();
int InflightForUidForTest(uid_t uid);

// Max concurrent crash watchers; beyond this, watching is skipped.
inline constexpr int kMaxWatchers = 16;
// Strikes that trigger disabling the first unfinished module of the connection. Deaths with no
// unfinished module are not strikes (and reset the count): nothing is ever disabled wholesale.
//
// Known small windows (accepted, not handled):
//   * Late ack: an app whose kAck arrives after ack_wait_ms finds the companion gone (sentinels
//     already removed, no watcher); its modules still load, unprotected for that one start.
//   * Drain ordering: the watcher may see the process dead before WaitForDone has read the last
//     kDone(s) already in the socket; a module that actually finished can then still look
//     unfinished to the strike check (it only matters on the kStrikeLimit-th consecutive death).
inline constexpr int kStrikeLimit = 3;

// True when `s` is safe as a single path component (non-empty, no '/', no "..", not ".", no NUL).
bool SafeComponent(const std::string& s);

}  // namespace vector::hyos
