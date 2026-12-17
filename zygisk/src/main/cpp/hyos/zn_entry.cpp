#include "zn_entry.h"

#if defined(__ANDROID__) && !defined(VECTOR_HOST_TEST)
#include <android/log.h>
#endif

namespace vector::hyos {
namespace {

#if defined(__ANDROID__) && !defined(VECTOR_HOST_TEST)
void DefaultLog(int prio, const char* msg) { __android_log_write(prio, "VectorHyos", msg); }
LogFn g_log = &DefaultLog;
#else
LogFn g_log = nullptr;
#endif

void* g_self_handle = nullptr;
const ZygiskNextAPI* g_api = nullptr;
bool g_registered = false;

void OnModuleLoaded(void* self_handle, const ZygiskNextAPI* api) {
    g_self_handle = self_handle;
    g_api = api;
    if (!api || !api->getRuntime) return;
    const ZygiskNextRuntime* rt = api->getRuntime();
    if (!ShouldRegister(rt) || !rt->registerModule) {
        Log(4, "not a HyperOS runtime, skipping registration");
        return;
    }
    if (g_registered) return;
    ZygiskNextHyosModule mod{ZYGISK_NEXT_HYOS_API_VERSION, &OnAppSpecialized};
    if (rt->registerModule(&mod) == ZN_SUCCESS) {
        g_registered = true;
    } else {
        Log(6, "registerModule failed");
    }
}

}  // namespace

void SetLogHook(LogFn fn) { g_log = fn; }
void Log(int prio, const char* msg) {
    if (g_log) g_log(prio, msg);
}

bool ShouldRegister(const ZygiskNextRuntime* rt) {
    return rt != nullptr && rt->type == ZN_RUNTIME_HYOS &&
           rt->api_version >= ZYGISK_NEXT_HYOS_API_VERSION;
}

void* SelfHandle() { return g_self_handle; }

const ZygiskNextAPI* Api() { return g_api; }

void ResetForTest() {
    g_self_handle = nullptr;
    g_api = nullptr;
    g_registered = false;
}

__attribute__((weak)) void OnAppSpecialized(const ZnHyosAppSpecializeArgs*) {
    Log(4, "OnAppSpecialized (default no-op)");
}

}  // namespace vector::hyos

extern "C" __attribute__((visibility("default"), used)) ZygiskNextModule zn_module = {
    ZYGISK_NEXT_API_VERSION, &vector::hyos::OnModuleLoaded};
