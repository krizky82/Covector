#pragma once
// In-app loader for HyperOS native modules (runs in the app process, post-specialization).
//
// OnAppSpecialized (strong definition, overrides the weak default in zn_entry.cpp):
//   target uid check -> connectCompanion -> Request -> Reply + one lib fd per entry (SCM_RIGHTS,
//   bounded by recv_timeout_ms) -> (non-empty Reply only) one kAck frame -> HostInstallLoaderHooks()
//   once -> for each entry in order:
//   android_dlopen_ext(fd, "/vxh/<modulePkg>/<lib_name>"), dlsym native_init, call it with
//   HostEntries(), register a non-null returned callback via HostAddCallback (which delivers the module's own
//   (/vxh/<pkg>/<lib>, handle) first, then replays the libraries already loaded, including earlier
//   modules' libs), close the fd, send one kDone frame
//   -> close the connection.
// kDone is sent exactly once per entry after native_init RETURNS (whatever it returned) and also
// when dlopen/dlsym failed: only a crash/hang during load or init leaves the companion's sentinel.
// kAck is sent exactly once, after the Reply was decoded and its fds matched, before the first
// module is loaded; never for an empty Reply. If it cannot be sent, no module is loaded.
//
// fd fallback: the lib fd is a memfd created by the daemon in ITS SELinux domain, which the app
// domain may be unable to map executable (or the module's APK, with lib_offset > 0). If
// android_dlopen_ext(fd) fails, the loader copies the library's bytes ([lib_offset, +lib_size) of an
// APK fd, else the whole fd; at most max_copy_bytes) into an app-side memfd_create(MFD_CLOEXEC) and retries
// android_dlopen_ext ONCE with that fd. Both fds are closed afterwards; kDone is sent either way.
#include <sys/types.h>

#include <cstddef>
#include <cstdint>
#include <string>

#include "../include/zygisk_next_api.h"
#include "native_host.h"

namespace vector::hyos {

// Loader side of the timeout budget (see rust/src/env.rs): must exceed the companion's shared
// connect+daemon deadline (DAEMON_BUDGET_MS, 1200 ms) plus a margin for reading the
// Request and sending the Reply; pinned by loader_test.
inline constexpr int kLoaderRecvTimeoutMs = 2000;
// Largest lib copied into an app-side memfd by the dlopen fallback.
inline constexpr size_t kMaxLibCopyBytes = size_t{64} * 1024 * 1024;

// OS-facing operations, injectable for host tests. Null members use the production default.
struct LoaderEnv {
    uid_t (*get_uid)() = nullptr;                             // default: getuid
    // default: android_dlopen_ext; offset > 0 maps the library stored at [offset, ..) of the fd (an APK)
    void* (*dlopen_fd)(const char* name, int fd, uint64_t offset) = nullptr;
    void* (*dlsym)(void* handle, const char* sym) = nullptr;  // default: dlsym
    int (*memfd_create_fn)(const char* name, unsigned flags) = nullptr;  // default: memfd_create
    ssize_t (*read_fn)(int fd, void* buf, size_t n) = nullptr;           // default: read
    ssize_t (*write_fn)(int fd, const void* buf, size_t n) = nullptr;    // default: write
    ssize_t (*send_fn)(int fd, const void* buf, size_t n, int flags) = nullptr;  // default: send
    size_t max_copy_bytes = kMaxLibCopyBytes;  // fallback copy cap
    int recv_timeout_ms = kLoaderRecvTimeoutMs;  // send Request + receive whole Reply and fds
    int done_timeout_ms = 1000;  // per kDone frame send
    const HostEnv* host_env = nullptr;  // tests: lib lister / noload seams for the native host
};

// Runs the whole load sequence. Never throws.
void RunLoader(const ZnHyosAppSpecializeArgs* args, const ZygiskNextAPI* api, void* self_handle,
               const LoaderEnv& env);

// Module package of a daemon module id "<modulePkg>:<lib>": everything before the last ':' (empty
// if there is none).
std::string ModulePkgFromId(const std::string& id);
// Name given to the linker for the module lib: "/vxh/<modulePkg>/<lib_name>". Unique per module
// (two modules may ship the same basename) and ends with the basename.
std::string LinkerNameFor(const std::string& id, const std::string& lib_name);

// Test hooks. SetLoaderEnvForTest(nullptr) restores the default env.
void SetLoaderEnvForTest(const LoaderEnv* env);
void ResetLoaderForTest();

void OnAppSpecialized(const ZnHyosAppSpecializeArgs* args);

}  // namespace vector::hyos
