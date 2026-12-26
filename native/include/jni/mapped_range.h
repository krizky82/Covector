#pragma once
#include <sys/mman.h>
#include <sys/uio.h>
#include <unistd.h>

#include <cerrno>
#include <cstddef>
#include <cstdint>

namespace vector::native::jni {

// Turns a read that would raise SIGSEGV into an answer, for callers that compute an address instead
// of being handed one. The kernel copies one byte out of each page on our behalf, so a guard page
// or an execute-only one is refused as well; msync, the fallback where the call is not available,
// only tells an unmapped page.
inline bool IsMapped(uintptr_t addr, size_t len) {
    static const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    if (page == 0) return false;
    const uintptr_t start = addr & ~(page - 1);
    const size_t span = ((addr + len) - start + page - 1) & ~(page - 1);
    if (len == 0 || addr + len < addr) return false;
    bool answered = true;
    for (uintptr_t at = addr; at < addr + len; at = (at & ~(page - 1)) + page) {
        char byte;
        iovec local{&byte, 1};
        iovec remote{reinterpret_cast<void *>(at), 1};
        if (process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == 1) continue;
        if (errno == EFAULT) return false;
        answered = false;
        break;
    }
    if (answered) return true;
    return msync(reinterpret_cast<void *>(start), span, MS_ASYNC) == 0;
}

}  // namespace vector::native::jni
