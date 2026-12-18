#include "protocol.h"

#include <cstring>
#include <utility>

namespace vector::hyos {
namespace {

void PutU32(std::vector<uint8_t>& v, uint32_t x) {
    for (int i = 0; i < 4; ++i) v.push_back(static_cast<uint8_t>(x >> (8 * i)));
}
void PutU64(std::vector<uint8_t>& v, uint64_t x) {
    for (int i = 0; i < 8; ++i) v.push_back(static_cast<uint8_t>(x >> (8 * i)));
}
bool PutStr(std::vector<uint8_t>& v, const std::string& s) {
    if (s.size() > kMaxStr) return false;
    PutU32(v, static_cast<uint32_t>(s.size()));
    v.insert(v.end(), s.begin(), s.end());
    return true;
}
// Returns an empty vector if the frame would exceed kMaxMsg.
std::vector<uint8_t> Frame(MsgType type, const std::vector<uint8_t>& payload) {
    std::vector<uint8_t> m;
    if (payload.size() > kMaxMsg - 12) return m;
    m.reserve(12 + payload.size());
    PutU32(m, kMagic);
    PutU32(m, static_cast<uint32_t>(type));
    PutU32(m, static_cast<uint32_t>(payload.size()));
    m.insert(m.end(), payload.begin(), payload.end());
    return m;
}

// Bounds-checked reader.
struct Cursor {
    const uint8_t* p;
    size_t n;
    bool U32(uint32_t* out) {
        if (n < 4) return false;
        *out = static_cast<uint32_t>(p[0]) | static_cast<uint32_t>(p[1]) << 8 |
               static_cast<uint32_t>(p[2]) << 16 | static_cast<uint32_t>(p[3]) << 24;
        p += 4;
        n -= 4;
        return true;
    }
    bool U64(uint64_t* out) {
        if (n < 8) return false;
        uint64_t x = 0;
        for (int i = 0; i < 8; ++i) x |= static_cast<uint64_t>(p[i]) << (8 * i);
        *out = x;
        p += 8;
        n -= 8;
        return true;
    }
    bool Str(std::string* out) {
        uint32_t l;
        if (!U32(&l) || l > kMaxStr || l > n) return false;
        out->assign(reinterpret_cast<const char*>(p), l);
        p += l;
        n -= l;
        return true;
    }
};

// Validates header; on success cursor spans exactly the payload.
bool OpenFrame(const uint8_t* data, size_t len, MsgType want, Cursor* payload) {
    if (!data || len > kMaxMsg || len < 12) return false;
    Cursor c{data, len};
    uint32_t magic, type, plen;
    if (!c.U32(&magic) || !c.U32(&type) || !c.U32(&plen)) return false;
    if (magic != kMagic || type != static_cast<uint32_t>(want) || plen != c.n) return false;
    *payload = c;
    return true;
}

}  // namespace

std::vector<uint8_t> EncodeRequest(const Request& r) {
    std::vector<uint8_t> p;
    PutU32(p, r.uid);
    if (!PutStr(p, r.package) || !PutStr(p, r.process)) return {};
    return Frame(MsgType::kRequest, p);
}

bool DecodeRequest(const uint8_t* data, size_t len, Request* out) {
    Cursor c;
    if (!out || !OpenFrame(data, len, MsgType::kRequest, &c)) return false;
    Request r;
    if (!c.U32(&r.uid) || !c.Str(&r.package) || !c.Str(&r.process) || c.n != 0) return false;
    *out = std::move(r);
    return true;
}

std::vector<uint8_t> EncodeReply(const std::vector<ModuleEntry>& mods) {
    std::vector<uint8_t> p;
    if (mods.size() > kMaxModules) return {};
    PutU32(p, static_cast<uint32_t>(mods.size()));
    for (const auto& m : mods) {
        if (!PutStr(p, m.id) || !PutStr(p, m.lib_name) || !PutStr(p, m.config)) return {};
        PutU64(p, m.lib_offset);
        PutU64(p, m.lib_size);
    }
    return Frame(MsgType::kReply, p);
}

bool DecodeReply(const uint8_t* data, size_t len, std::vector<ModuleEntry>* out) {
    Cursor c;
    if (!out || !OpenFrame(data, len, MsgType::kReply, &c)) return false;
    uint32_t count;
    if (!c.U32(&count) || count > kMaxModules) return false;
    std::vector<ModuleEntry> v;
    v.reserve(count);
    for (uint32_t i = 0; i < count; ++i) {
        ModuleEntry m;
        if (!c.Str(&m.id) || !c.Str(&m.lib_name) || !c.Str(&m.config)) return false;
        if (!c.U64(&m.lib_offset) || !c.U64(&m.lib_size)) return false;
        // Both or neither: an offset without a size (or the reverse) cannot describe an entry.
        if ((m.lib_offset == 0) != (m.lib_size == 0)) return false;
        v.push_back(std::move(m));
    }
    if (c.n != 0) return false;
    *out = std::move(v);
    return true;
}

std::vector<uint8_t> EncodeDone(const std::string& module_id) {
    std::vector<uint8_t> p;
    if (module_id.empty() || !PutStr(p, module_id)) return {};
    return Frame(MsgType::kDone, p);
}

bool DecodeDone(const uint8_t* data, size_t len, std::string* module_id) {
    Cursor c;
    if (!module_id || !OpenFrame(data, len, MsgType::kDone, &c)) return false;
    std::string id;
    if (!c.Str(&id) || id.empty() || c.n != 0) return false;
    *module_id = std::move(id);
    return true;
}

std::vector<uint8_t> EncodeAck() { return Frame(MsgType::kAck, {}); }

bool DecodeAck(const uint8_t* data, size_t len) {
    Cursor c;
    return len == 12 && OpenFrame(data, len, MsgType::kAck, &c) && c.n == 0;
}

}  // namespace vector::hyos
