#pragma once

#include <link.h>
#include <linux/elf.h>

#include <string>
#include <string_view>
#include <type_traits>

/**
 * @file elf_image.h
 * @brief Defines the ElfImage class for parsing ELF files from memory.
 *
 * The base address, file mapping and `.gnu_debugdata` decompression stay here; section headers,
 * symbol tables and hash tables are parsed by the bounds-checked Rust implementation behind the
 * `vxe_*` C ABI. That keeps malformed images from turning an offset into a wild pointer read.
 */

namespace vector::native {

/**
 * @class ElfImage
 * @brief Represents a loaded ELF shared library in the current process.
 *
 * An ElfImage instance is created with the filename of a library (e.g., "libart.so").
 * It asks the dynamic linker where the library is loaded, falling back to /proc/self/maps, then
 * maps the ELF file and hands its bytes to the Rust parser.
 */
class ElfImage {
public:
    /**
     * @brief Constructs an ElfImage for a given shared library.
     * @param lib_name The filename of the library (e.g., "libart.so", "/linker").
     */
    explicit ElfImage(std::string_view lib_name);
    ~ElfImage();

    // Disable copy and assignment to prevent accidental slicing and resource mismanagement.
    ElfImage(const ElfImage &) = delete;
    ElfImage &operator=(const ElfImage &) = delete;

    /**
     * @brief Finds the memory address of a symbol by its name.
     *
     * Resolution order is GNU hash, standard ELF hash, then the full symbol table.
     *
     * @tparam T The desired pointer type (e.g., `void*`, `int (*)(...)`).
     * @param name The name of the symbol to find.
     * @return The absolute memory address of the symbol, or nullptr if not found.
     */
    template <typename T = void *>
        requires(std::is_pointer_v<T>)
    const T getSymbAddress(std::string_view name) const {
        auto offset = getSymbOffset(name);
        if (offset > 0 && base_ != nullptr) {
            // The final address is: base_address + symbol_offset - load_bias
            return reinterpret_cast<T>(reinterpret_cast<uintptr_t>(base_) + offset - bias_);
        }
        return nullptr;
    }

    /**
     * @brief Finds the first symbol whose name starts with the given prefix.
     *
     * This is useful for finding symbols when the exact name is unknown, such as mangled C++
     * symbols. This search is performed only on the full symbol table (.symtab) and may be slow.
     *
     * @tparam T The desired pointer type.
     * @param prefix The prefix to search for.
     * @return The address of the first matching symbol, or nullptr if none is found.
     */
    template <typename T = void *>
        requires(std::is_pointer_v<T>)
    const T getSymbPrefixFirstAddress(std::string_view prefix) const {
        auto offset = prefixLookupFirst(prefix);
        if (offset > 0 && base_ != nullptr) {
            return reinterpret_cast<T>(reinterpret_cast<uintptr_t>(base_) + offset - bias_);
        }
        return nullptr;
    }

    /**
     * @brief Checks if the ELF image was successfully loaded and parsed.
     * @return True if the image is valid, false otherwise.
     */
    [[nodiscard]] bool IsValid() const { return base_ != nullptr; }

    /**
     * @brief Returns the canonical path of the loaded library, as found in /proc/self/maps.
     */
    [[nodiscard]] const std::string &GetPath() const { return path_; }

private:
    /**
     * @brief Ask the dynamic linker where the module is loaded.
     *
     * dl_iterate_phdr walks the linker's own list, so this needs no /proc/self/maps parsing at
     * all -- which also avoids a read that is itself detectable.
     * @return true if the linker knows this module, in which case base_ and path_ are set.
     */
    bool findModuleBaseViaLinker();

    // Recovers the base address from /proc/self/maps, for modules the linker does not enumerate.
    bool findModuleBase();
    // Decompresses the .gnu_debugdata section if it exists.
    bool decompressGnuDebugData();

    // Looks up a symbol offset in the Rust-parsed image.
    ElfW(Addr) getSymbOffset(std::string_view name) const;
    // Finds the first symbol offset whose name starts with the given prefix.
    ElfW(Addr) prefixLookupFirst(std::string_view prefix) const;

    // --- Member Variables ---

    std::string path_;
    void *base_ = nullptr;
    void *file_map_ = nullptr;
    size_t file_size_ = 0;
    ElfW(Addr) bias_ = 0;
    void *parser_ = nullptr;

    // Points into file_map_; kept for the .gnu_debugdata scan.
    ElfW(Ehdr) *header_ = nullptr;

    // Compressed debug symbols are decompressed once and merged into the Rust parser.
    std::string elf_debugdata_;
};

}  // namespace vector::native
