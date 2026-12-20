#pragma once
// HyperOS runtime wire protocol (pure logic, host-testable).
// Little-endian: u32 magic 'VXH2', u32 msg_type, u32 payload_len, payload.
// Strings are u32 len + bytes. Fds travel out-of-band (SCM_RIGHTS), one per ModuleEntry.
// ModuleEntry = id, lib_name, config, u64 lib_offset, u64 lib_size. lib_offset == 0: the fd IS the
// library (a memfd copy). lib_offset > 0: the fd is the module's APK and the library is the stored
// (uncompressed, page-aligned) zip entry at [lib_offset, lib_offset + lib_size).
#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

// Encode contract: every Encode* function returns an EMPTY vector (never a partial or
// oversize message) when a limit would be violated: any string > kMaxStr, more than
// kMaxModules modules, total frame > kMaxMsg, or an empty Done module id.
// Callers must treat an empty result as failure.

// Rust owns the wire codec; these are its C ABI types (see rust/src/c_api.rs).
extern "C" {
struct VxhBuffer {
    uint8_t *ptr;
    size_t len;
};
struct VxhRequest {
    uint32_t uid;
    VxhBuffer package;
    VxhBuffer process;
};
struct VxhModuleEntry {
    VxhBuffer id;
    VxhBuffer lib_name;
    VxhBuffer config;
    uint64_t lib_offset;
    uint64_t lib_size;
};
struct VxhReply {
    VxhModuleEntry *modules;
    size_t count;
};
bool vxh_encode_request(uint32_t uid, const uint8_t *pkg, size_t pkg_len, const uint8_t *proc,
                        size_t proc_len, VxhBuffer *out);
bool vxh_decode_request(const uint8_t *data, size_t len, VxhRequest *out);
bool vxh_encode_reply(const VxhModuleEntry *mods, size_t count, VxhBuffer *out);
bool vxh_decode_reply(const uint8_t *data, size_t len, VxhReply *out);
bool vxh_encode_done(const uint8_t *id, size_t len, VxhBuffer *out);
bool vxh_decode_done(const uint8_t *data, size_t len, VxhBuffer *out);
bool vxh_encode_ack(VxhBuffer *out);
bool vxh_decode_ack(const uint8_t *data, size_t len);
void vxh_free_buffer(VxhBuffer buf);
void vxh_free_reply(VxhReply reply);
}

namespace vector::hyos {

// customize.sh replaces this per-install secret everywhere it appears (daemon APK, this library,
// dex2oat). The same value names the state directory, linker namespace and memfd prefix.
// The token is read through a volatile pointer so the optimizer can never copy its bytes into code as
// immediates (that happened to a Rust constant: the installer's byte patch cannot reach those, so one
// byte of the path stayed the placeholder's).
inline const char* InstallToken() {
    static const char kStorage[] = "5291374ceda0aef7c5d86cd2a4f6a3ac";
    const char* volatile p = kStorage;
    return p;
}

inline constexpr uint32_t kMagic = 0x32485856u;  // "VXH2" little-endian
inline constexpr uint32_t kMaxModules = 16;
inline constexpr uint32_t kMaxStr = 4096;
inline constexpr uint32_t kMaxMsg = 262144;

// kAck (app -> companion, no payload): "Reply received and decoded, module loading begins". Sent
// once, before the first module is loaded, and only for a non-empty Reply.
enum class MsgType : uint32_t { kRequest = 1, kReply = 2, kDone = 3, kAck = 4 };

struct Request {
    uint32_t uid = 0;
    std::string package;
    std::string process;
};

struct ModuleEntry {
    std::string id;
    std::string lib_name;
    std::string config;
    uint64_t lib_offset = 0;
    uint64_t lib_size = 0;
};

std::vector<uint8_t> EncodeRequest(const Request& r);
bool DecodeRequest(const uint8_t* data, size_t len, Request* out);
std::vector<uint8_t> EncodeReply(const std::vector<ModuleEntry>& mods);
bool DecodeReply(const uint8_t* data, size_t len, std::vector<ModuleEntry>* out);
std::vector<uint8_t> EncodeDone(const std::string& module_id);
bool DecodeDone(const uint8_t* data, size_t len, std::string* module_id);
std::vector<uint8_t> EncodeAck();
// Strict: magic, type kAck, payload_len 0 and len == 12 exactly.
bool DecodeAck(const uint8_t* data, size_t len);

}  // namespace vector::hyos
