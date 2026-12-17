#pragma once
// vxh_api implementation over the public Zygisk Next API (inlineHook + symbol resolver).
#include <cstdint>
#include <string>
#include <vector>

#include "../include/zygisk_next_api.h"

namespace vector::hyos {

// One loaded ELF object as reported by dl_iterate_phdr: dlpi_name and dlpi_addr (load bias).
struct LoadedLib {
    std::string name;
    uintptr_t base;
};
// Snapshot of the loaded objects (or a fake in tests). The default uses dl_iterate_phdr, which
// takes the linker's lock, so a library another thread is still loading (relocations,
// constructors) is not seen until that dlopen has finished. Never called with our own mutex held.
using LibLister = std::vector<LoadedLib> (*)();

struct SdkEnv {
    const ZygiskNextAPI* api = nullptr;
    LibLister list_libs = nullptr;  // default: dl_iterate_phdr
    // Library whose dynamic-load entry points are hooked for on_lib_loaded (linker64 / linker).
    const char* loader_lib = nullptr;
};

void SdkSetEnv(const SdkEnv& env);

// Finds `lib` among loaded objects; *base = dlpi_addr, *name = dlpi_name. Without '/', `lib` must
// equal the part after the last '/' of dlpi_name exactly (so "<apk>!/lib/<abi>/libfoo.so" matches
// "libfoo.so"); with '/', dlpi_name must equal it or end with it at a '/' boundary. Objects that were
// already unloaded (dlclose) are not listed, so they never match. Returns false if not loaded.
bool FindLibBase(const std::vector<LoadedLib>& libs, const char* lib, uintptr_t* base,
                 std::string* name);

// vxh_api entry points.
int SdkHookSymbol(const char* lib, const char* sym, void* repl, void** orig);
int SdkHookOffset(const char* lib, uintptr_t off, void* repl, void** orig);
void SdkOnLibLoaded(const char* lib, void (*cb)(void* base, void* arg), void* arg);
void SdkLog(int prio, const char* msg);

// Fires pending on_lib_loaded entries whose lib is now loaded (called after every hooked dlopen
// returns, outside our lock).
void SdkScanPending();

// Minimum reported size of a linker entry point that may be inline-hooked (arm64 hooks patch about
// 16 bytes). A reported size of 0 means unknown and is accepted with a warning.
inline constexpr size_t kMinHookableSize = 16;

// Test hooks.
void SdkResetForTest();
size_t SdkPendingCountForTest();

}  // namespace vector::hyos
