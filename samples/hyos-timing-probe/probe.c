/* Timing probe (native_init contract v2): logs how long after the process was created the module's
 * native_init ran. Same lib, same measure under any runtime that implements the contract, so the
 * numbers compare runtimes. Tag: HyosProbe. */
#define _GNU_SOURCE
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define TAG "HyosProbe"

typedef int (*HookFunType)(void*, void*, void**);
typedef int (*UnhookFunType)(void*);
typedef void (*NativeOnModuleLoaded)(const char*, void*);
typedef struct {
    uint32_t version;
    HookFunType hookFunc;
    UnhookFunType unhookFunc;
} NativeAPIEntries;

static int64_t g_start_ms = -1;
static int g_first = 1;

/* Process start, ms since boot (starttime, field 22 of /proc/self/stat, in clock ticks). */
static int64_t proc_start_ms(void) {
    char buf[1024];
    FILE* f = fopen("/proc/self/stat", "re");
    if (!f) return -1;
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = 0;
    char* p = strrchr(buf, ')');
    if (!p) return -1;
    unsigned long long ticks = 0;
    /* after ')': state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt cmajflt utime stime
       cutime cstime priority nice num_threads itrealvalue starttime */
    if (sscanf(p + 2, "%*c %*d %*d %*d %*d %*d %*u %*u %*u %*u %*u %*u %*u %*d %*d %*d %*d %*d %*d %llu",
               &ticks) != 1)
        return -1;
    return (int64_t)(ticks * 1000ULL / (unsigned long long)sysconf(_SC_CLK_TCK));
}

static int64_t boot_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void on_loaded(const char* name, void* handle) {
    (void)handle;
    if (!g_first) return;
    g_first = 0;
    __android_log_print(ANDROID_LOG_INFO, TAG, "first library callback %lld ms after process start (%s)",
                        (long long)(boot_ms() - g_start_ms), name ? name : "?");
}

__attribute__((visibility("default")))
NativeOnModuleLoaded native_init(const NativeAPIEntries* entries) {
    g_start_ms = proc_start_ms();
    int64_t now = boot_ms();
    __android_log_print(ANDROID_LOG_INFO, TAG, "native_init v%u pid=%d %lld ms after process start",
                        entries ? entries->version : 0, (int)getpid(),
                        (long long)(g_start_ms < 0 ? -1 : now - g_start_ms));
    return on_loaded;
}
