#define VECTOR_HOST_TEST 1  // Termux clang defines __ANDROID__; keep the log hook a no-op on host
#include <cassert>
#include <cstdio>

#include "main/cpp/hyos/zn_entry.cpp"  // single-TU host test (run.sh compiles one file)

static int g_register_calls = 0;
static int g_last_target_version = -1;
static void (*g_last_cb)(const ZnHyosAppSpecializeArgs*) = nullptr;

static int FakeRegister(const void* m) {
    auto* mod = static_cast<const ZygiskNextHyosModule*>(m);
    ++g_register_calls;
    g_last_target_version = mod->target_api_version;
    g_last_cb = mod->onAppSpecialized;
    return ZN_SUCCESS;
}

static ZygiskNextRuntime g_rt = {ZN_RUNTIME_HYOS, ZYGISK_NEXT_HYOS_API_VERSION, &FakeRegister};
static const ZygiskNextRuntime* g_rt_ret = &g_rt;
static const ZygiskNextRuntime* FakeGetRuntime() { return g_rt_ret; }

static void Reset() {
    g_register_calls = 0;
    g_last_target_version = -1;
    g_last_cb = nullptr;
    vector::hyos::ResetForTest();
}

static ZygiskNextAPI MakeApi() {
    ZygiskNextAPI api{};
    api.getRuntime = &FakeGetRuntime;
    return api;
}

static void ShouldRegister_Null_False() { assert(!vector::hyos::ShouldRegister(nullptr)); }
static void ShouldRegister_WrongType_False() {
    ZygiskNextRuntime r = g_rt;
    r.type = static_cast<ZygiskNextRuntimeType>(99);
    assert(!vector::hyos::ShouldRegister(&r));
}
static void ShouldRegister_ApiVersion0_False() {
    ZygiskNextRuntime r = g_rt;
    r.api_version = 0;
    assert(!vector::hyos::ShouldRegister(&r));
}
static void ShouldRegister_Hyos_True() { assert(vector::hyos::ShouldRegister(&g_rt)); }

static void OnModuleLoaded_RegistersExactlyOnce_WhenHyos() {
    Reset();
    g_rt_ret = &g_rt;
    ZygiskNextAPI api = MakeApi();
    int handle;
    assert(zn_module.target_api_version == ZYGISK_NEXT_API_VERSION);
    zn_module.onModuleLoaded(&handle, &api);
    zn_module.onModuleLoaded(&handle, &api);
    assert(g_register_calls == 1);
    assert(g_last_target_version == ZYGISK_NEXT_HYOS_API_VERSION);
    assert(g_last_cb == &vector::hyos::OnAppSpecialized);
    assert(vector::hyos::SelfHandle() == &handle);
}

static void OnModuleLoaded_NoRegister_WhenRuntimeNull() {
    Reset();
    g_rt_ret = nullptr;
    ZygiskNextAPI api = MakeApi();
    int handle;
    zn_module.onModuleLoaded(&handle, &api);
    assert(g_register_calls == 0);
    g_rt_ret = &g_rt;
}

int main() {
    ShouldRegister_Null_False();
    ShouldRegister_WrongType_False();
    ShouldRegister_ApiVersion0_False();
    ShouldRegister_Hyos_True();
    OnModuleLoaded_RegistersExactlyOnce_WhenHyos();
    OnModuleLoaded_NoRegister_WhenRuntimeNull();
    std::puts("zn_entry_test ok");
    return 0;
}
