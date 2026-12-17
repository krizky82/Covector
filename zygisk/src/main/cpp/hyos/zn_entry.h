#pragma once

#include "../include/zygisk_next_api.h"

namespace vector::hyos {

// Log hook. Default is a no-op on host and __android_log_write on Android.
using LogFn = void (*)(int prio, const char* msg);
void SetLogHook(LogFn fn);
void Log(int prio, const char* msg);

// True when the runtime is non-null, HyperOS typed, and api_version is sufficient.
bool ShouldRegister(const ZygiskNextRuntime* rt);

// Handle passed to onModuleLoaded.
void* SelfHandle();

// API passed to onModuleLoaded (null before it ran).
const ZygiskNextAPI* Api();

// Test hook: clears registration state, the stored handle and the stored API.
void ResetForTest();

// Default (weak) definition just logs; a strong definition overrides it.
void OnAppSpecialized(const ZnHyosAppSpecializeArgs* args);

}  // namespace vector::hyos
