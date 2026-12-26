#include <fcntl.h>
#include <jni.h>
#include <sched.h>
#include <stdlib.h>
#include <sys/mount.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdio>
#include <cstring>
#include <string>

#include "logging.h"

// Lightweight RAII wrapper to prevent FD leaks
struct UniqueFd {
    int fd;
    explicit UniqueFd(int fd) : fd(fd) {}
    ~UniqueFd() {
        if (fd >= 0) close(fd);
    }
    operator int() const { return fd; }
};

// Mount targets come from Java strings, but this code runs as root after setns(). Only the APEX
// dex2oat paths the daemon itself discovers are legitimate; never mount over an arbitrary path.
static bool AllowedMountTarget(const char *p) {
    if (!p || p[0] != '/' || strstr(p, "..")) return false;
    static const char *targets[] = {"/apex/com.android.runtime/bin/dex2oat",
                                    "/apex/com.android.runtime/bin/dex2oatd",
                                    "/apex/com.android.runtime/bin/dex2oat64",
                                    "/apex/com.android.runtime/bin/dex2oatd64",
                                    "/apex/com.android.art/bin/dex2oat32",
                                    "/apex/com.android.art/bin/dex2oatd32",
                                    "/apex/com.android.art/bin/dex2oat64",
                                    "/apex/com.android.art/bin/dex2oatd64"};
    for (const char *t : targets) {
        if (strcmp(p, t) == 0) return true;
    }
    return false;
}

static void DeleteInliningProperty() {
    pid_t p = fork();
    if (p == 0) {
        execlp("resetprop", "resetprop", "--delete", "dalvik.vm.dex2oat-flags", nullptr);
        _exit(0);  // best effort: a missing property is not a mount failure
    }
    if (p > 0) waitpid(p, nullptr, 0);
}

extern "C" JNIEXPORT jboolean JNICALL Java_org_matrix_vector_daemon_env_Dex2OatServer_doMountNative(
    JNIEnv *env, jobject, jboolean enabled, jstring r32, jstring d32, jstring r64, jstring d64) {
    char dex2oat32[PATH_MAX] = {}, dex2oat64[PATH_MAX] = {};  // 32-bit wrapper is not shipped (arm64-only build)
    // The daemon's CWD is the module dir at boot, but never assume it: a manual start can run from
    // anywhere, and mounting from an empty buffer would be a silent failure.
    const char *module_root = "/data/adb/modules/zygisk_covector";
    char src32[PATH_MAX], src64[PATH_MAX];
    snprintf(src32, sizeof(src32), "%s/bin/dex2oat32", module_root);
    snprintf(src64, sizeof(src64), "%s/bin/dex2oat64", module_root);
    if (realpath(src32, dex2oat32) == nullptr) {
        LOGW("no bin/dex2oat32 (arm64-only build)");
        r32 = d32 = nullptr;
    }
    if (realpath(src64, dex2oat64) == nullptr) {
        PLOGE("resolve realpath for %s", src64);
        r64 = d64 = nullptr;
    }

    const char *r32p = r32 ? env->GetStringUTFChars(r32, nullptr) : nullptr;
    const char *d32p = d32 ? env->GetStringUTFChars(d32, nullptr) : nullptr;
    const char *r64p = r64 ? env->GetStringUTFChars(r64, nullptr) : nullptr;
    const char *d64p = d64 ? env->GetStringUTFChars(d64, nullptr) : nullptr;

    pid_t pid = fork();
    jboolean ok = JNI_FALSE;
    if (pid > 0) {  // Parent process
        int status = 0;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
        ok = (WIFEXITED(status) && WEXITSTATUS(status) == 0) ? JNI_TRUE : JNI_FALSE;

        // Safely release JNI strings in the parent
        if (r32p) env->ReleaseStringUTFChars(r32, r32p);
        if (d32p) env->ReleaseStringUTFChars(d32, d32p);
        if (r64p) env->ReleaseStringUTFChars(r64, r64p);
        if (d64p) env->ReleaseStringUTFChars(d64, d64p);
    } else if (pid == 0) {  // Child process
        // Leave with _exit(): exit() would run the handlers and destructors of a multithreaded
        // runtime whose other threads, and the locks they held, do not exist here.
        // The Java daemon runs with euid 1000 (real/saved uid 0), which clears its effective
        // capabilities. Restoring euid 0 in the child puts CAP_SYS_ADMIN back without changing the
        // parent, so setns() and mount() can actually work.
        if (seteuid(0) != 0) {
            PLOGE("seteuid(0) for dex2oat wrapper");
            _exit(1);
        }
        UniqueFd ns(open("/proc/1/ns/mnt", O_RDONLY));
        if (ns < 0 || setns(ns, CLONE_NEWNS) != 0) {
            PLOGE("setns(/proc/1/ns/mnt) for dex2oat wrapper");
            _exit(1);
        }

        if (enabled) {
            LOGI("Enable dex2oat wrapper");
            if (!AllowedMountTarget(r32p)) r32p = nullptr;
            if (!AllowedMountTarget(d32p)) d32p = nullptr;
            if (!AllowedMountTarget(r64p)) r64p = nullptr;
            if (!AllowedMountTarget(d64p)) d64p = nullptr;
            auto bind_ro = [](const char* src, const char* dst) {
                if (mount(src, dst, nullptr, MS_BIND, nullptr) != 0) {
                    LOGE("bind mount %s -> %s failed with %d: %s", src, dst, errno, strerror(errno));
                    return false;
                }
                if (mount(nullptr, dst, nullptr, MS_BIND | MS_REMOUNT | MS_RDONLY, nullptr) != 0) {
                    LOGE("remount ro %s failed with %d: %s", dst, errno, strerror(errno));
                    return false;
                }
                return true;
            };
            if (r32p && !bind_ro(dex2oat32, r32p)) _exit(1);
            if (d32p && !bind_ro(dex2oat32, d32p)) _exit(1);
            if (r64p && !bind_ro(dex2oat64, r64p)) _exit(1);
            if (d64p && !bind_ro(dex2oat64, d64p)) _exit(1);
            DeleteInliningProperty();
            _exit(0);
        } else {
            LOGI("Disable dex2oat wrapper");
            if (!AllowedMountTarget(r32p)) r32p = nullptr;
            if (!AllowedMountTarget(d32p)) d32p = nullptr;
            if (!AllowedMountTarget(r64p)) r64p = nullptr;
            if (!AllowedMountTarget(d64p)) d64p = nullptr;
            int unmount_failed = 0;
            if (r32p && umount(r32p) != 0) unmount_failed = 1;
            if (d32p && umount(d32p) != 0) unmount_failed = 1;
            if (r64p && umount(r64p) != 0) unmount_failed = 1;
            if (d64p && umount(d64p) != 0) unmount_failed = 1;
            if (unmount_failed) {
                LOGE("could not unmount every dex2oat wrapper; state may not match the device");
                _exit(1);
            }
            // The global inlining flag is a well-known framework fingerprint. Fail open instead:
            // no wrapper and no property, so hooking loses some compiled methods but the device
            // carries no marker an app can read.
            DeleteInliningProperty();
            _exit(0);
        }

        _exit(1);
    }
    return ok;
}

static int setsockcreatecon_raw(const char *context) {
    std::string path = "/proc/self/task/" + std::to_string(gettid()) + "/attr/sockcreate";
    UniqueFd fd(open(path.c_str(), O_RDWR | O_CLOEXEC));
    if (fd < 0) return -1;

    int ret;
    if (context) {
        do {
            ret = write(fd, context, strlen(context) + 1);
        } while (ret < 0 && errno == EINTR);
    } else {
        do {
            ret = write(fd, nullptr, 0);  // clear
        } while (ret < 0 && errno == EINTR);
    }
    return ret < 0 ? -1 : 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_matrix_vector_daemon_env_Dex2OatServer_setSockCreateContext(JNIEnv *env, jclass,
                                                                     jstring contextStr) {
    const char *context = contextStr ? env->GetStringUTFChars(contextStr, nullptr) : nullptr;
    if (contextStr && !context) {
        // Only OutOfMemoryError puts us here, and it is pending: returning into Java with it still
        // set would surface it at the next unrelated call.
        env->ExceptionClear();
        return false;
    }
    int ret = setsockcreatecon_raw(context);
    if (context) env->ReleaseStringUTFChars(contextStr, context);
    return ret == 0;
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_matrix_vector_daemon_env_Dex2OatServer_getSockPath(JNIEnv *env, jobject) {
    return env->NewStringUTF("5291374ceda0aef7c5d86cd2a4f6a3ac\0");
}
