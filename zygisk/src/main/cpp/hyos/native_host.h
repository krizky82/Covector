#pragma once
// Native host: serves the libxposed native_init contract (native/include/core/native_api.h) over
// the public Zygisk Next API (inlineHook/inlineUnhook + symbol resolver).
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

#include "../include/zygisk_next_api.h"

#include "native_abi.h"

namespace vector::hyos {

// One loaded ELF object as reported by dl_iterate_phdr (dlpi_name, load bias).
struct LoadedLib {
    std::string name;
    uintptr_t base;
};
// Snapshot of the loaded objects (or a fake in tests). The default uses dl_iterate_phdr, which takes
// the linker's lock. Never called with our own mutex held.
using LibLister = std::vector<LoadedLib> (*)();

// An arm64 inline hook overwrites at least 16 bytes; smaller symbols are refused.
inline constexpr size_t kMinHookableSize = 16;

// dlopen(name, RTLD_NOLOAD).
void* HostDefaultNoload(const char* name);

struct HostEnv {
    const ZygiskNextAPI* api = nullptr;
    LibLister list_libs = nullptr;                  // default: dl_iterate_phdr
    void* (*noload_fn)(const char*) = &HostDefaultNoload;  // null: skip replay
    const char* loader_lib = nullptr;               // linker64 / linker
};

// Call once before any other Host* function (tests may call it again after HostResetForTest).
void HostSetEnv(const HostEnv& env);

const NativeAPIEntries* HostEntries();  // version = 2
int HostHook(void* func, void* replace, void** backup);  // 0 ok, -1 failure
int HostUnhook(void* func);                              // 0 ok, -1 failure

// Registers `cb` and synchronously replays every currently loaded library to it. Each handle is
// delivered to a given callback at most once (replay and live loads are deduplicated). The `name`
// differs by source: replay passes the library's dlpi_name (usually a full path), live loads pass the
// exact string given to dlopen. dlopen(RTLD_NOLOAD) is never reported.
//
// `self_name`/`self_handle` (both set, or both null/unset): the module library that owns `cb`. Vector's
// contract calls callback(name, handle) for the module's own lib right after native_init, which neither
// replay (a memfd-backed name cannot be dlopen(RTLD_NOLOAD)ed by path) nor live notification (it fired
// before the callback existed) can cover. So it is delivered to `cb` FIRST (through the same dedup), and
// the host remembers every such (name, handle); later callbacks get these in their replay set, next to
// the lister results (deduplicated by handle).
void HostAddCallback(NativeOnModuleLoaded cb, const char* self_name = nullptr,
                     void* self_handle = nullptr);
// Calls every registered callback (list copied under the lock, invoked outside it).
void HostNotifyLoaded(const char* name, void* handle);
// Lazily hooks __loader_dlopen / __loader_android_dlopen_ext (idempotent).
void HostInstallLoaderHooks();

void HostResetForTest();

}  // namespace vector::hyos
