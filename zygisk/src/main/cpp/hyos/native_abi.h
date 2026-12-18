#pragma once
// Mirror of the public native-module ABI in native/include/core/native_api.h (that header needs
// dobby/lsplant/common headers and cannot be included by the zygisk module). KEEP IN SYNC with it.
#include <cstddef>
#include <cstdint>

using HookFunType = int (*)(void* func, void* replace, void** backup);
using UnhookFunType = int (*)(void* func);
using NativeOnModuleLoaded = void (*)(const char* name, void* handle);

struct NativeAPIEntries {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
};

// Exported by a module library as `native_init`.
using NativeInit = NativeOnModuleLoaded (*)(const NativeAPIEntries* entries);

#if defined(__LP64__)
static_assert(sizeof(NativeAPIEntries) == 24, "NativeAPIEntries ABI");
static_assert(offsetof(NativeAPIEntries, version) == 0, "NativeAPIEntries ABI");
static_assert(offsetof(NativeAPIEntries, hookFunc) == 8, "NativeAPIEntries ABI");
static_assert(offsetof(NativeAPIEntries, unhookFunc) == 16, "NativeAPIEntries ABI");
#endif
