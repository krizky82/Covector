#include "protocol.h"

#include <cstring>
#include <utility>

namespace vector::hyos {
namespace {

std::vector<uint8_t> take(VxhBuffer b) {
    std::vector<uint8_t> v;
    if (b.ptr != nullptr && b.len != 0) {
        v.assign(b.ptr, b.ptr + b.len);
    }
    vxh_free_buffer(b);
    return v;
}

std::string take_string(VxhBuffer b) {
    auto bytes = take(b);
    if (bytes.empty()) return std::string();
    return std::string(reinterpret_cast<const char*>(bytes.data()), bytes.size());
}

}  // namespace

std::vector<uint8_t> EncodeRequest(const Request& r) {
    VxhBuffer out{};
    if (!vxh_encode_request(r.uid,
                            reinterpret_cast<const uint8_t*>(r.package.data()), r.package.size(),
                            reinterpret_cast<const uint8_t*>(r.process.data()), r.process.size(), &out)) {
        return {};
    }
    return take(out);
}

bool DecodeRequest(const uint8_t* data, size_t len, Request* out) {
    VxhRequest decoded{};
    if (out == nullptr || !vxh_decode_request(data, len, &decoded)) return false;
    auto package = take_string(decoded.package);
    auto process = take_string(decoded.process);
    *out = Request{decoded.uid, std::move(package), std::move(process)};
    return true;
}

std::vector<uint8_t> EncodeReply(const std::vector<ModuleEntry>& mods) {
    std::vector<VxhModuleEntry> view;
    view.reserve(mods.size());
    for (const auto& m : mods) {
        view.push_back(VxhModuleEntry{
            {const_cast<uint8_t*>(reinterpret_cast<const uint8_t*>(m.id.data())), m.id.size()},
            {const_cast<uint8_t*>(reinterpret_cast<const uint8_t*>(m.lib_name.data())), m.lib_name.size()},
            {const_cast<uint8_t*>(reinterpret_cast<const uint8_t*>(m.config.data())), m.config.size()},
            m.lib_offset,
            m.lib_size,
        });
    }
    VxhBuffer out{};
    if (!vxh_encode_reply(view.data(), view.size(), &out)) return {};
    return take(out);
}

bool DecodeReply(const uint8_t* data, size_t len, std::vector<ModuleEntry>* out) {
    VxhReply decoded{};
    if (out == nullptr || !vxh_decode_reply(data, len, &decoded)) return false;
    std::vector<ModuleEntry> result;
    result.reserve(decoded.count);
    if (decoded.modules != nullptr) {
        for (size_t i = 0; i < decoded.count; ++i) {
            auto& m = decoded.modules[i];
            result.push_back(ModuleEntry{
                take_string(m.id),
                take_string(m.lib_name),
                take_string(m.config),
                m.lib_offset,
                m.lib_size,
            });
            // take_string already freed each buffer; clear them so vxh_free_reply cannot double-free.
            m.id = {nullptr, 0};
            m.lib_name = {nullptr, 0};
            m.config = {nullptr, 0};
        }
    }
    vxh_free_reply(decoded);
    *out = std::move(result);
    return true;
}

std::vector<uint8_t> EncodeDone(const std::string& module_id) {
    VxhBuffer out{};
    if (!vxh_encode_done(reinterpret_cast<const uint8_t*>(module_id.data()), module_id.size(), &out)) {
        return {};
    }
    return take(out);
}

bool DecodeDone(const uint8_t* data, size_t len, std::string* module_id) {
    VxhBuffer decoded{};
    if (module_id == nullptr || !vxh_decode_done(data, len, &decoded)) return false;
    *module_id = take_string(decoded);
    return true;
}

std::vector<uint8_t> EncodeAck() {
    VxhBuffer out{};
    if (!vxh_encode_ack(&out)) return {};
    return take(out);
}

bool DecodeAck(const uint8_t* data, size_t len) {
    return vxh_decode_ack(data, len);
}

}  // namespace vector::hyos
