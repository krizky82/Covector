#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "elf/vxe.h"

namespace {

void Put16(std::vector<uint8_t> &image, size_t off, uint16_t value) {
    image[off] = static_cast<uint8_t>(value);
    image[off + 1] = static_cast<uint8_t>(value >> 8);
}

void Put32(std::vector<uint8_t> &image, size_t off, uint32_t value) {
    for (int i = 0; i < 4; ++i) image[off + i] = static_cast<uint8_t>(value >> (8 * i));
}

void Put64(std::vector<uint8_t> &image, size_t off, uint64_t value) {
    for (int i = 0; i < 8; ++i) image[off + i] = static_cast<uint8_t>(value >> (8 * i));
}

void PutBytes(std::vector<uint8_t> &image, size_t off, const std::string &bytes) {
    std::memcpy(image.data() + off, bytes.data(), bytes.size());
}

uint32_t GnuHash(const char *name) {
    uint32_t hash = 5381;
    for (const char *p = name; *p != '\0'; ++p) hash = hash * 33 + static_cast<uint8_t>(*p);
    return hash;
}

// A minimal ELF64 image with .dynsym/.dynstr, a SysV hash table, a .symtab and a .text section
// whose address/offset difference pins the load bias.
std::vector<uint8_t> MakeImage() {
    std::vector<uint8_t> image(0x1000, 0);
    static constexpr char kShNamesBytes[] =
        "\0.shstrtab\0.dynsym\0.dynstr\0.hash\0.symtab\0.strtab\0.text\0.gnu.hash\0";
    static constexpr char kDynstrBytes[] = "\0foo\0bar\0gnu\0";
    static constexpr char kSymstrBytes[] = "\0foo\0prefix_hit\0";
    const std::string shnames(kShNamesBytes, sizeof(kShNamesBytes) - 1);
    const std::string dynstr(kDynstrBytes, sizeof(kDynstrBytes) - 1);
    const std::string symstr(kSymstrBytes, sizeof(kSymstrBytes) - 1);

    constexpr size_t kEhdr = 0;
    constexpr size_t kText = 0x100;
    constexpr size_t kShNames = 0x200;
    constexpr size_t kDynsym = 0x280;
    constexpr size_t kDynstr = 0x2f0;
    constexpr size_t kHash = 0x330;
    constexpr size_t kSymtab = 0x370;
    constexpr size_t kStrtab = 0x3e0;
    constexpr size_t kGnuHash = 0x400;
    constexpr size_t kShoff = 0x500;
    constexpr size_t kNumSections = 9;
    constexpr uint64_t kTextAddr = 0x20000;

    image[0] = 0x7f;
    image[1] = 'E';
    image[2] = 'L';
    image[3] = 'F';
    image[4] = 2;  // ELFCLASS64
    image[5] = 1;  // ELFDATA2LSB
    Put16(image, kEhdr + 16, 3);       // ET_DYN
    Put16(image, kEhdr + 18, 183);     // EM_AARCH64
    Put32(image, kEhdr + 20, 1);       // EV_CURRENT
    Put64(image, kEhdr + 40, kShoff);
    Put16(image, kEhdr + 52, 64);      // e_ehsize
    Put16(image, kEhdr + 58, 64);      // e_shentsize
    Put16(image, kEhdr + 60, kNumSections);
    Put16(image, kEhdr + 62, 1);       // e_shstrndx

    PutBytes(image, kShNames, shnames);
    PutBytes(image, kDynstr, dynstr);
    PutBytes(image, kStrtab, symstr);

    // dynsym: one reserved entry, then foo and bar.
    Put32(image, kDynsym + 24, 1);       // st_name = "foo"
    image[kDynsym + 28] = 0x12;          // STB_GLOBAL | STT_FUNC
    Put64(image, kDynsym + 32, 0x1234);  // st_value
    Put64(image, kDynsym + 40, 1);       // st_size
    Put32(image, kDynsym + 48, 5);       // st_name = "bar"
    image[kDynsym + 52] = 0x12;
    Put64(image, kDynsym + 56, 0x5678);
    Put64(image, kDynsym + 64, 1);
    Put32(image, kDynsym + 72, 9);       // st_name = "gnu"
    image[kDynsym + 76] = 0x12;
    Put64(image, kDynsym + 80, 0xdead);
    Put64(image, kDynsym + 88, 1);

    // SysV hash: one bucket, chain covering all three named symbols.
    Put32(image, kHash, 1);       // nbucket
    Put32(image, kHash + 4, 4);   // nchain
    Put32(image, kHash + 8, 1);   // bucket[0]
    Put32(image, kHash + 12, 0);  // chain[0]
    Put32(image, kHash + 16, 2);  // chain[1]
    Put32(image, kHash + 20, 0);  // chain[2] stops before "gnu"; only .gnu.hash can find it
    Put32(image, kHash + 24, 0);  // chain[3]

    // GNU hash: one bloom word, one bucket, and a terminal chain entry for "gnu".
    const uint32_t gnu_hash = GnuHash("gnu");
    const uint64_t bloom = (uint64_t{1} << (gnu_hash % 64)) |
                           (uint64_t{1} << ((gnu_hash >> 6) % 64));
    Put32(image, kGnuHash, 1);          // nbucket
    Put32(image, kGnuHash + 4, 1);      // symndx
    Put32(image, kGnuHash + 8, 1);      // bloom_size
    Put32(image, kGnuHash + 12, 6);     // shift2
    Put64(image, kGnuHash + 16, bloom);
    Put32(image, kGnuHash + 24, 1);     // bucket[0]
    Put32(image, kGnuHash + 28, 0);     // foo chain (no match, not terminal)
    Put32(image, kGnuHash + 32, 0);     // bar chain
    Put32(image, kGnuHash + 36, (gnu_hash & ~1u) | 1);  // GNU chain stores hash with low bit set

    // symtab: only function/object symbols with a non-zero size are indexed.
    Put32(image, kSymtab + 24, 1);
    image[kSymtab + 28] = 0x12;
    Put64(image, kSymtab + 32, 0xaaaa);
    Put64(image, kSymtab + 40, 1);
    Put32(image, kSymtab + 48, 5);
    image[kSymtab + 52] = 0x11;  // STT_OBJECT
    Put64(image, kSymtab + 56, 0xbbbb);
    Put64(image, kSymtab + 64, 1);

    const auto name = [&](const char *s) { return static_cast<uint32_t>(shnames.find(s)); };
    const auto section = [&](size_t index, uint32_t name_off, uint32_t type, uint64_t flags,
                             uint64_t addr, uint64_t offset, uint64_t size, uint64_t entsize) {
        const size_t base = kShoff + index * 64;
        Put32(image, base, name_off);
        Put32(image, base + 4, type);
        Put64(image, base + 8, flags);
        Put64(image, base + 16, addr);
        Put64(image, base + 24, offset);
        Put64(image, base + 32, size);
        Put64(image, base + 56, entsize);
    };

    section(0, 0, 0, 0, 0, 0, 0, 0);
    section(1, name(".shstrtab"), 3 /*SHT_STRTAB*/, 0, 0, kShNames, shnames.size(), 0);
    section(2, name(".dynsym"), 11 /*SHT_DYNSYM*/, 0, 0, kDynsym, 96, 24);
    section(3, name(".dynstr"), 3 /*SHT_STRTAB*/, 0, 0, kDynstr, dynstr.size(), 0);
    section(4, name(".hash"), 5 /*SHT_HASH*/, 0, 0, kHash, 28, 4);
    section(5, name(".symtab"), 2 /*SHT_SYMTAB*/, 0, 0, kSymtab, 72, 24);
    section(6, name(".strtab"), 3 /*SHT_STRTAB*/, 0, 0, kStrtab, symstr.size(), 0);
    section(7, name(".text"), 1 /*SHT_PROGBITS*/, 0x6 /*ALLOC|EXEC*/, kTextAddr, kText, 0x10, 0);
    section(8, name(".gnu.hash"), 0x6ffffff6 /*SHT_GNU_HASH*/, 0, 0, kGnuHash, 40, 0);
    return image;
}

int Check(bool ok, const char *what) {
    if (!ok) std::fprintf(stderr, "FAIL: %s\n", what);
    return ok ? 0 : 1;
}

}  // namespace

int main() {
    int failures = 0;
    auto image = MakeImage();
    void *parsed = vxe_parse_image(image.data(), image.size());
    failures += Check(parsed != nullptr, "parse minimal ELF");
    if (parsed) {
        failures += Check(vxe_bias(parsed) == 0x1ff00, "load bias");
        failures += Check(vxe_symbol_offset(parsed, "foo", 3) == 0x1234, "SysV hash lookup");
        failures += Check(vxe_symbol_offset(parsed, "bar", 3) == 0x5678, "second symbol lookup");
        failures += Check(vxe_symbol_offset(parsed, "gnu", 3) == 0xdead, "GNU hash lookup");
        failures += Check(vxe_symbol_offset(parsed, "missing", 7) == 0, "missing symbol");
        failures += Check(vxe_prefix_offset(parsed, "pref", 4) == 0xbbbb, "symtab prefix lookup");
        vxe_free_image(parsed);
    }

    std::vector<uint8_t> truncated(16, 0);
    failures += Check(vxe_parse_image(truncated.data(), truncated.size()) == nullptr,
                      "truncated ELF rejected");

    auto poisoned = MakeImage();
    Put64(poisoned, 40, 0xffff'ffff'ffff'ffffULL);
    failures += Check(vxe_parse_image(poisoned.data(), poisoned.size()) == nullptr,
                      "out-of-bounds section table rejected");

    if (failures == 0) std::printf("elf_rust_test ok\n");
    return failures;
}
