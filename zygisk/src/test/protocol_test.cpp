#include <cassert>
#include <cstdio>

#include "main/cpp/hyos/match.h"
#include "main/cpp/hyos/protocol.cpp"  // single-TU host test

using namespace vector::hyos;

static void TPutU32(std::vector<uint8_t>& v, uint32_t x) {
    for (int i = 0; i < 4; ++i) v.push_back(static_cast<uint8_t>(x >> (8 * i)));
}
static void SetU32(std::vector<uint8_t>& v, size_t off, uint32_t x) {
    for (int i = 0; i < 4; ++i) v[off + i] = static_cast<uint8_t>(x >> (8 * i));
}
static uint32_t U32At(const std::vector<uint8_t>& v, size_t off) {
    return v[off] | v[off + 1] << 8 | v[off + 2] << 16 | static_cast<uint32_t>(v[off + 3]) << 24;
}
static void TPutStr(std::vector<uint8_t>& v, const std::string& s) {
    TPutU32(v, static_cast<uint32_t>(s.size()));
    v.insert(v.end(), s.begin(), s.end());
}
// Build a framed message from a raw payload.
static std::vector<uint8_t> TFrame(uint32_t type, const std::vector<uint8_t>& payload) {
    std::vector<uint8_t> m;
    TPutU32(m, 0x32485856u);
    TPutU32(m, type);
    TPutU32(m, static_cast<uint32_t>(payload.size()));
    m.insert(m.end(), payload.begin(), payload.end());
    return m;
}

static void Request_RoundTrip() {
    Request r{10143, "com.a", "com.a:remote"};
    auto b = EncodeRequest(r);
    Request o;
    assert(DecodeRequest(b.data(), b.size(), &o));
    assert(o.uid == 10143 && o.package == "com.a" && o.process == "com.a:remote");
}
static void Request_ExactBytes() {
    Request r{10143, "com.a", "com.a:r"};
    auto b = EncodeRequest(r);
    const uint8_t exp[] = {'V', 'X', 'H', '2', 1, 0, 0, 0, 24, 0, 0, 0,
                           0x9F, 0x27, 0, 0, 5, 0, 0, 0, 'c', 'o', 'm', '.', 'a',
                           7, 0, 0, 0, 'c', 'o', 'm', '.', 'a', ':', 'r'};
    assert(b.size() == sizeof(exp));
    for (size_t i = 0; i < b.size(); ++i) assert(b[i] == exp[i]);
}
static void Reply_RoundTrip() {
    std::vector<ModuleEntry> in = {{"m1", "libm1.so", "{\"a\":1}"}, {"m2", "libm2.so", ""}};
    auto b = EncodeReply(in);
    std::vector<ModuleEntry> out;
    assert(DecodeReply(b.data(), b.size(), &out));
    assert(out.size() == 2);
    assert(out[0].id == "m1" && out[0].lib_name == "libm1.so" && out[0].config == "{\"a\":1}");
    assert(out[1].id == "m2" && out[1].lib_name == "libm2.so" && out[1].config.empty());
}
static void Reply_OffsetAndSize_RoundTripAndExactBytes() {
    ModuleEntry e;
    e.id = "m";
    e.lib_name = "l.so";
    e.config = "";
    e.lib_offset = 0x1122334455ULL;
    e.lib_size = 0x0A0B0C0DULL;
    auto b = EncodeReply({e});
    std::vector<ModuleEntry> out;
    assert(DecodeReply(b.data(), b.size(), &out));
    assert(out.size() == 1 && out[0].lib_offset == 0x1122334455ULL && out[0].lib_size == 0x0A0B0C0DULL);
    // Little-endian u64s sit at the end of the payload: offset then size.
    size_t n = b.size();
    const uint8_t off_exp[8] = {0x55, 0x44, 0x33, 0x22, 0x11, 0, 0, 0};
    const uint8_t size_exp[8] = {0x0D, 0x0C, 0x0B, 0x0A, 0, 0, 0, 0};
    for (int i = 0; i < 8; ++i) assert(b[n - 16 + i] == off_exp[i] && b[n - 8 + i] == size_exp[i]);
}
static void DecodeReply_OffsetWithoutSize_False() {
    for (int which = 0; which < 2; ++which) {
        std::vector<uint8_t> p;
        TPutU32(p, 1);
        TPutStr(p, "m");
        TPutStr(p, "l.so");
        TPutStr(p, "");
        for (int i = 0; i < 8; ++i) p.push_back(which == 0 && i == 0 ? 1 : 0);  // offset
        for (int i = 0; i < 8; ++i) p.push_back(which == 1 && i == 0 ? 1 : 0);  // size
        auto b = TFrame(2, p);
        std::vector<ModuleEntry> out;
        assert(!DecodeReply(b.data(), b.size(), &out));
    }
}
static void DecodeReply_OldFormatWithoutU64s_False() {
    std::vector<uint8_t> p;
    TPutU32(p, 1);
    TPutStr(p, "m");
    TPutStr(p, "l.so");
    TPutStr(p, "");
    auto b = TFrame(2, p);
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(b.data(), b.size(), &out));
}
static void Reply_Empty_RoundTrip() {
    auto b = EncodeReply({});
    std::vector<ModuleEntry> out{{"x", "y", "z"}};
    assert(DecodeReply(b.data(), b.size(), &out));
    assert(out.empty());
}
static void DecodeReply_CountOverMax_False() {
    std::vector<uint8_t> p;
    TPutU32(p, kMaxModules + 1);
    auto b = TFrame(2, p);
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(b.data(), b.size(), &out));
}
static void DecodeReply_StringLenOverMax_False() {
    std::vector<uint8_t> p;
    TPutU32(p, 1);
    TPutU32(p, kMaxStr + 1);
    p.insert(p.end(), kMaxStr + 1, 'a');
    TPutStr(p, "l");
    TPutStr(p, "c");
    auto b = TFrame(2, p);
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(b.data(), b.size(), &out));
}
static void DecodeReply_Truncated_False() {
    auto b = EncodeReply({{"m1", "libm1.so", "cfg"}});
    std::vector<ModuleEntry> out;
    for (size_t n = 0; n < b.size(); ++n) assert(!DecodeReply(b.data(), n, &out));
    assert(DecodeReply(b.data(), b.size(), &out));
}
static void DecodeReply_BadMagic_False() {
    auto b = EncodeReply({{"m1", "l", "c"}});
    b[0] = 'X';
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(b.data(), b.size(), &out));
}
static void DecodeReply_TrailingGarbage_False() {
    auto b = EncodeReply({{"m1", "l", "c"}});
    b.push_back(0);
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(b.data(), b.size(), &out));
}
static void DecodeRequest_WrongMsgType_False() {
    auto b = EncodeReply({});
    Request o;
    assert(!DecodeRequest(b.data(), b.size(), &o));
    auto r = EncodeRequest({1, "a", "b"});
    std::vector<ModuleEntry> out;
    assert(!DecodeReply(r.data(), r.size(), &out));
}
static void DecodeRequest_PayloadLenMismatch_False() {
    auto b = EncodeRequest({1, "a", "b"});
    SetU32(b, 8, 0xFFFFFFFFu);
    Request o;
    assert(!DecodeRequest(b.data(), b.size(), &o));
}
static void Decode_NullOrTotalOverMax_False() {
    Request o;
    assert(!DecodeRequest(nullptr, 0, &o));
    std::vector<uint8_t> big(kMaxMsg + 1, 0);
    assert(!DecodeRequest(big.data(), big.size(), &o));
}
static void DecodeStrings_InvalidUtf8AndNul_False() {
    Request o;
    // Request = u32 uid + len-prefixed package + len-prefixed process.
    std::vector<uint8_t> bad_utf8;
    TPutU32(bad_utf8, 10143);
    TPutU32(bad_utf8, 2);
    bad_utf8.push_back(0xC3);  // truncated two-byte sequence
    bad_utf8.push_back(0x28);
    TPutU32(bad_utf8, 1);
    bad_utf8.push_back('p');
    auto f = TFrame(static_cast<uint32_t>(MsgType::kRequest), bad_utf8);
    assert(!DecodeRequest(f.data(), f.size(), &o));

    std::vector<uint8_t> with_nul;
    TPutU32(with_nul, 10143);
    TPutU32(with_nul, 3);
    with_nul.push_back('a');
    with_nul.push_back(0);  // embedded NUL is rejected by all three implementations
    with_nul.push_back('b');
    TPutU32(with_nul, 1);
    with_nul.push_back('p');
    f = TFrame(static_cast<uint32_t>(MsgType::kRequest), with_nul);
    assert(DecodeRequest(f.data(), f.size(), &o)); // NUL is legal on the wire; path checks filter it
    assert(o.package.size() == 3 && o.package[1] == '\0');

    std::vector<uint8_t> valid;
    TPutU32(valid, 10143);
    TPutU32(valid, 2);
    valid.push_back(0xC3);  // é
    valid.push_back(0xA9);
    TPutU32(valid, 1);
    valid.push_back('p');
    f = TFrame(static_cast<uint32_t>(MsgType::kRequest), valid);
    assert(DecodeRequest(f.data(), f.size(), &o));
    assert(o.package == "\xC3\xA9");
}
static void Done_RoundTrip() {
    auto b = EncodeDone("mod.id");
    std::string id;
    assert(DecodeDone(b.data(), b.size(), &id));
    assert(id == "mod.id");
}
static void Done_EmptyId_False() {
    auto b = EncodeDone("");
    std::string id = "keep";
    assert(!DecodeDone(b.data(), b.size(), &id));
}
static void PackageOf_Strips() {
    assert(PackageOf("com.a:remote") == "com.a");
    assert(PackageOf("com.a") == "com.a");
}
static void IsTargetUid_Cases() {
    assert(!IsTargetUid(99001));
    assert(!IsTargetUid(90000));
    assert(!IsTargetUid(1099999));
    assert(!IsTargetUid(1037));
    assert(!IsTargetUid(1000));
    assert(!IsTargetUid(9999));
    assert(IsTargetUid(10000));
    assert(IsTargetUid(10143));
    assert(IsTargetUid(1010143));
    assert(IsTargetUid(89999));
}
static void EncodeRequest_PackageOverMax_Empty() {
    assert(EncodeRequest({1, std::string(kMaxStr + 1, 'a'), "p"}).empty());
    assert(!EncodeRequest({1, std::string(kMaxStr, 'a'), "p"}).empty());
}
static void EncodeReply_17Modules_Empty() {
    std::vector<ModuleEntry> v(kMaxModules + 1, ModuleEntry{"i", "l", "c"});
    assert(EncodeReply(v).empty());
}
static void EncodeReply_StringOver_Empty() {
    assert(EncodeReply({{"i", "l", std::string(kMaxStr + 1, 'c')}}).empty());
    assert(EncodeReply({{std::string(kMaxStr + 1, 'i'), "l", "c"}}).empty());
}
static void EncodeReply_MaxLegal_RoundTrips() {
    std::vector<ModuleEntry> in;
    for (uint32_t i = 0; i < kMaxModules; ++i)
        in.push_back({std::string(kMaxStr, char('a' + i)), std::string(kMaxStr, 'l'),
                      std::string(kMaxStr, 'c')});
    auto b = EncodeReply(in);
    assert(!b.empty());
    assert(b.size() <= kMaxMsg);
    std::vector<ModuleEntry> out;
    assert(DecodeReply(b.data(), b.size(), &out));
    assert(out.size() == in.size());
    for (size_t i = 0; i < in.size(); ++i)
        assert(out[i].id == in[i].id && out[i].lib_name == in[i].lib_name &&
               out[i].config == in[i].config);
}
static void EncodeDone_EmptyId_Empty() { assert(EncodeDone("").empty()); }
static void Ack_RoundTrip() {
    auto b = EncodeAck();
    assert(b.size() == 12);
    assert(U32At(b, 0) == kMagic);
    assert(U32At(b, 4) == 4u);
    assert(U32At(b, 8) == 0u);
    assert(static_cast<uint32_t>(MsgType::kAck) == 4u);
    assert(DecodeAck(b.data(), b.size()));
}
static void DecodeAck_Rejects() {
    auto good = EncodeAck();
    auto b = good;
    SetU32(b, 4, static_cast<uint32_t>(MsgType::kDone));  // wrong type
    assert(!DecodeAck(b.data(), b.size()));
    b = good;
    b[0] = 'X';  // bad magic
    assert(!DecodeAck(b.data(), b.size()));
    b = good;
    SetU32(b, 8, 1);  // declared payload without bytes
    assert(!DecodeAck(b.data(), b.size()));
    b.push_back(0);  // payload_len 1 with one byte: still not an ack
    assert(!DecodeAck(b.data(), b.size()));
    b = good;
    b.push_back(0);  // trailing byte, payload_len 0
    assert(!DecodeAck(b.data(), b.size()));
    assert(!DecodeAck(good.data(), 11));  // truncated
    assert(!DecodeAck(nullptr, 12));
    auto d = EncodeDone("m1");  // a Done frame is not an ack
    assert(!DecodeAck(d.data(), d.size()));
    std::string id;
    assert(!DecodeDone(good.data(), good.size(), &id));  // and an ack is not a Done
}
static void EncodeRequest_InvalidUtf8_Empty() {
    Request r;
    r.uid = 1;
    r.package = std::string("\xC3\x28", 2);  // invalid UTF-8
    r.process = "p";
    assert(EncodeRequest(r).empty());  // the Rust codec rejects it instead of rewriting bytes
}

static void SocketPath() {
    assert(std::string(InstallToken()).size() == 32);
}

int main() {
    Request_RoundTrip();
    Request_ExactBytes();
    Reply_RoundTrip();
    Reply_Empty_RoundTrip();
    Reply_OffsetAndSize_RoundTripAndExactBytes();
    DecodeReply_OffsetWithoutSize_False();
    DecodeReply_OldFormatWithoutU64s_False();
    DecodeReply_CountOverMax_False();
    DecodeReply_StringLenOverMax_False();
    DecodeReply_Truncated_False();
    DecodeReply_BadMagic_False();
    DecodeReply_TrailingGarbage_False();
    DecodeRequest_WrongMsgType_False();
    DecodeRequest_PayloadLenMismatch_False();
    Decode_NullOrTotalOverMax_False();
    DecodeStrings_InvalidUtf8AndNul_False();
    Done_RoundTrip();
    Done_EmptyId_False();
    PackageOf_Strips();
    IsTargetUid_Cases();
    SocketPath();
    EncodeRequest_PackageOverMax_Empty();
    EncodeReply_17Modules_Empty();
    EncodeReply_StringOver_Empty();
    EncodeReply_MaxLegal_RoundTrips();
    EncodeDone_EmptyId_Empty();
    EncodeRequest_InvalidUtf8_Empty();
    Ack_RoundTrip();
    DecodeAck_Rejects();
    std::puts("protocol_test ok");
    return 0;
}
