#pragma once
// In-app loader for HyperOS native modules (runs in the app process, post-specialization).
//
// OnAppSpecialized (strong definition, overrides the weak default in zn_entry.cpp):
//   target uid check -> connectCompanion -> Request -> Reply + one lib fd per module (SCM_RIGHTS,
//   bounded by recv_timeout_ms) -> for each module in order: android_dlopen_ext(fd), dlsym
//   vxh_module_init, call it, close the fd, send one kDone frame -> close the connection.
// kDone is sent after init RETURNS (whatever it returned) and also when dlopen/dlsym failed: only a
// crash/hang during load or init leaves the companion's sentinel in place.
//
// fd fallback: the lib fd is a memfd created by the daemon in ITS SELinux domain, which the app
// domain may be unable to map executable. If android_dlopen_ext(fd) fails, the loader copies the
// fd's contents (at most max_copy_bytes) into an app-side memfd_create(MFD_CLOEXEC) and retries
// android_dlopen_ext ONCE with that fd. Both fds are closed afterwards; kDone is sent either way.
#include <sys/types.h>

#include <cstddef>
#include <string>

#include "../include/zygisk_next_api.h"

namespace vector::hyos {

// Loader side of the timeout budget (see companion.h): must exceed the companion's shared
// connect+daemon deadline (kCompanionDaemonBudgetMs, 1200 ms) plus a margin for reading the
// Request and sending the Reply; pinned by loader_test.
inline constexpr int kLoaderRecvTimeoutMs = 2000;
// Largest lib copied into an app-side memfd by the dlopen fallback.
inline constexpr size_t kMaxLibCopyBytes = size_t{64} * 1024 * 1024;

// OS-facing operations, injectable for host tests. Null members use the production default.
struct LoaderEnv {
    uid_t (*get_uid)() = nullptr;                             // default: getuid
    void* (*dlopen_fd)(const char* name, int fd) = nullptr;   // default: android_dlopen_ext
    void* (*dlsym)(void* handle, const char* sym) = nullptr;  // default: dlsym
    int (*memfd_create_fn)(const char* name, unsigned flags) = nullptr;  // default: memfd_create
    ssize_t (*read_fn)(int fd, void* buf, size_t n) = nullptr;           // default: read
    ssize_t (*write_fn)(int fd, const void* buf, size_t n) = nullptr;    // default: write
    size_t max_copy_bytes = kMaxLibCopyBytes;  // fallback copy cap
    int recv_timeout_ms = kLoaderRecvTimeoutMs;  // send Request + receive whole Reply and fds
    int done_timeout_ms = 1000;  // per kDone frame send
};

// Runs the whole load sequence. Never throws.
void RunLoader(const ZnHyosAppSpecializeArgs* args, const ZygiskNextAPI* api, void* self_handle,
               const LoaderEnv& env);

// Name passed to android_dlopen_ext: unique per module so that two modules whose libs share a
// soname (all are libvxh_module.so) are not deduplicated by the linker. Only [A-Za-z0-9._-].
std::string SyntheticLibName(const std::string& id, const std::string& lib_name);

// Test hooks. SetLoaderEnvForTest(nullptr) restores the default env.
void SetLoaderEnvForTest(const LoaderEnv* env);
void ResetLoaderForTest();

void OnAppSpecialized(const ZnHyosAppSpecializeArgs* args);

}  // namespace vector::hyos
