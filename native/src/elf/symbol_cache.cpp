#include "elf/symbol_cache.h"

#include <atomic>
#include <memory>
#include <mutex>
#include <string_view>

#include "common/config.h"
#include "elf/elf_image.h"

namespace vector::native {

namespace {
// Each cached ElfImage gets its own pointer and a mutex to guard its
// initialization.
std::atomic<const ElfImage *> g_art_image{nullptr};
std::mutex g_art_mutex;

std::atomic<const ElfImage *> g_binder_image{nullptr};
std::mutex g_binder_mutex;

std::atomic<const ElfImage *> g_linker_image{nullptr};
std::mutex g_linker_mutex;
}  // namespace

namespace {
// The image is published only once it is complete and known to be valid, with a release store that
// the lock-free first look pairs with.
const ElfImage *GetOrLoad(std::atomic<const ElfImage *> &slot, std::mutex &mutex,
                          std::string_view library) {
    if (const auto *image = slot.load(std::memory_order_acquire)) return image;

    std::lock_guard<std::mutex> lock(mutex);
    if (const auto *image = slot.load(std::memory_order_relaxed)) return image;
    auto image = std::make_unique<const ElfImage>(library);
    if (!image->IsValid()) return nullptr;
    slot.store(image.get(), std::memory_order_release);
    return image.release();
}

// Frees an image. Like before, this is for callers that know nobody is using it any more.
bool Drop(std::atomic<const ElfImage *> &slot, std::mutex &mutex, const ElfImage *only = nullptr) {
    std::lock_guard<std::mutex> lock(mutex);
    const auto *image = slot.load(std::memory_order_relaxed);
    if (image == nullptr || (only != nullptr && image != only)) return false;
    slot.store(nullptr, std::memory_order_release);
    delete image;
    return true;
}
}  // namespace

const ElfImage *ElfSymbolCache::GetArt() {
    return GetOrLoad(g_art_image, g_art_mutex, kArtLibraryName);
}

const ElfImage *ElfSymbolCache::GetLibBinder() {
    return GetOrLoad(g_binder_image, g_binder_mutex, kBinderLibraryName);
}

void ElfSymbolCache::ReleaseLibBinder() { Drop(g_binder_image, g_binder_mutex); }

const ElfImage *ElfSymbolCache::GetLinker() {
    return GetOrLoad(g_linker_image, g_linker_mutex, kLinkerPath);
}

bool ElfSymbolCache::ClearCache(const ElfImage *image_to_clear) {
    if (!image_to_clear) {
        return false;
    }
    return Drop(g_art_image, g_art_mutex, image_to_clear) ||
           Drop(g_binder_image, g_binder_mutex, image_to_clear) ||
           Drop(g_linker_image, g_linker_mutex, image_to_clear);
}

void ElfSymbolCache::ClearCache() {
    Drop(g_art_image, g_art_mutex);
    Drop(g_binder_image, g_binder_mutex);
    Drop(g_linker_image, g_linker_mutex);
}

}  // namespace vector::native
