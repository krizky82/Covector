#pragma once
#include <sys/types.h>

#include <cstdint>
#include <string>

namespace vector::hyos {

// Strip the ":suffix" of a process name to get the package name.
inline std::string PackageOf(const std::string& process) {
    auto pos = process.find(':');
    return pos == std::string::npos ? process : process.substr(0, pos);
}

// True for regular app uids. Excludes system uids (< 10000), app-zygote/isolated
// (90000-99999) and 1037 (per-user appId).
inline bool IsTargetUid(uid_t uid) {
    uint32_t app_id = static_cast<uint32_t>(uid) % 100000u;
    if (app_id < 10000u) return false;
    if (app_id >= 90000u && app_id <= 99999u) return false;
    if (app_id == 1037u) return false;
    return true;
}

}  // namespace vector::hyos
