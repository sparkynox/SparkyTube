// Portable C-ABI bridge for SparkyTube iPadOS (and future Windows desktop builds).
// Reuses the real LazyLuno C++ extractor and ed25519 verifier directly with zero JNI/Android deps.

#include "SparkyCore.h"

#include <nlohmann/json.hpp>
#include "lazyluno/lazyluno.h"
#include "ed25519/ed25519.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <new>
#include <shared_mutex>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <unordered_map>
#include <vector>

using nlohmann::json;
using namespace lazyluno;

namespace lazyluno {
namespace innertube {
bool ageGateSeen();
}
}

namespace {

char* dupCStr(const std::string& s) {
    char* p = static_cast<char*>(std::malloc(s.size() + 1));
    if (!p) return nullptr;
    std::memcpy(p, s.data(), s.size());
    p[s.size()] = '\0';
    return p;
}

SparkyHttpCallback gHttpCb = nullptr;
std::mutex gHttpCbMu;

http::Response callHostHttp(const http::Request& r) {
    SparkyHttpCallback cb = nullptr;
    {
        std::lock_guard<std::mutex> l(gHttpCbMu);
        cb = gHttpCb;
    }
    if (!cb) return {0, {}, "host http backend not installed"};

    std::string hdrs;
    for (const auto& h : r.headers) {
        hdrs += h.first + ": " + h.second + "\n";
    }
    char* rawPtr = cb(r.method.c_str(), r.url.c_str(), hdrs.c_str(), r.body.c_str(),
                      r.connectTimeoutMs, r.timeoutMs);
    if (!rawPtr) return {0, {}, "no response"};
    std::string raw(rawPtr);
    std::free(rawPtr);

    auto nl = raw.find('\n');
    http::Response out;
    out.status = std::atoi(raw.substr(0, nl).c_str());
    out.body = (nl == std::string::npos) ? std::string() : raw.substr(nl + 1);
    if (out.status == 0) out.error = out.body.substr(0, 120);
    return out;
}

json streamJson(const Stream& s) {
    json j = {
        {"itag", s.itag}, {"url", s.url}, {"mime", s.mimeType}, {"codec", s.codec},
        {"w", s.width}, {"h", s.height}, {"fps", s.fps}, {"q", s.qualityLabel},
        {"bitrate", s.bitrate}, {"len", s.contentLength},
        {"kind", s.isVideoOnly() ? "video" : s.isAudioOnly() ? "audio" : "muxed"},
    };
    if (!s.audioTrackId.empty()) {
        j["atid"] = s.audioTrackId;
        j["atname"] = s.audioTrackName;
        j["atdef"] = s.audioIsDefault;
    }
    return j;
}

// =====================================================================
// HostIndex (STHB mmap + binary search — matches Android blocklist_hosts.bin)
// =====================================================================
struct HostMap {
    void* base = nullptr;
    size_t len = 0;
    const uint64_t* items = nullptr;
    uint32_t count = 0;
};

std::shared_mutex gHostLock;
HostMap gHostMap;

inline uint64_t fnv64Lower(const char* s, size_t n) {
    uint64_t h = 0xcbf29ce484222325ULL;
    for (size_t i = 0; i < n; i++) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c >= 'A' && c <= 'Z') c += 32;
        h ^= c;
        h *= 0x100000001b3ULL;
    }
    return h;
}

bool hostHas(const HostMap& m, uint64_t h) {
    uint32_t lo = 0, hi = m.count;
    while (lo < hi) {
        uint32_t mid = lo + (hi - lo) / 2;
        uint64_t v = m.items[mid];
        if (v == h) return true;
        if (v < h) lo = mid + 1;
        else hi = mid;
    }
    return false;
}

bool mapHostsFile(const char* path, HostMap& m) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    struct stat st;
    if (fstat(fd, &st) != 0 || st.st_size < 16) {
        close(fd);
        return false;
    }
    size_t len = static_cast<size_t>(st.st_size);
    void* p = mmap(nullptr, len, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (p == MAP_FAILED) return false;

    const auto* b = static_cast<const uint8_t*>(p);
    uint32_t ver = 0, cnt = 0;
    std::memcpy(&ver, b + 4, 4);
    std::memcpy(&cnt, b + 8, 4);
    bool ok = std::memcmp(b, "STHB", 4) == 0 && ver == 1 && (len - 16) % 8 == 0 && (len - 16) / 8 == cnt;
    if (ok) {
        const auto* it = reinterpret_cast<const uint64_t*>(b + 16);
        for (uint32_t i = 1; i < cnt; i++) {
            if (it[i - 1] >= it[i]) { ok = false; break; }
        }
    }
    if (!ok) {
        munmap(p, len);
        return false;
    }
    m.base = p;
    m.len = len;
    m.items = reinterpret_cast<const uint64_t*>(b + 16);
    m.count = cnt;
    return true;
}

// =====================================================================
// NetFilter (ABP/EasyList style engine — matches filters_network.txt)
// =====================================================================
enum : uint16_t {
    T_SCRIPT = 1, T_IMAGE = 2, T_STYLE = 4, T_OBJECT = 8, T_XHR = 16, T_SUBDOC = 32,
    T_PING = 64, T_MEDIA = 128, T_FONT = 256, T_OTHER = 512, T_POPUP = 1024, T_DOC = 2048, T_WS = 4096
};
enum : uint8_t { F_HOST = 1, F_START = 2, F_END = 4, F_IMP = 8, F_3P = 16, F_1P = 32 };

inline bool isAlnumLow(char c) { return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9'); }
inline bool isSep(char c) { return !(isAlnumLow(c) || c == '_' || c == '-' || c == '.' || c == '%'); }

uint32_t fnv32(const char* s, size_t n) {
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < n; i++) { h ^= static_cast<uint8_t>(s[i]); h *= 16777619u; }
    return h;
}

struct Rule {
    uint32_t pOff, pLen, hOff, hLen, dOff;
    uint16_t dCnt, types;
    uint8_t flags;
};

struct MatchCtx {
    const char* url;
    int urlLen, hostStart, hostEnd;
    const char* page;
    int pageLen;
    uint16_t type;
    bool third;
};

bool globMatch(const char* p, int pl, const char* u, int ul, int ui, bool endAnchor) {
    int pi = 0, starP = -1, starU = -1;
    for (;;) {
        if (pi == pl) {
            if (!endAnchor || ui == ul) return true;
        } else {
            char c = p[pi];
            if (c == '*') { starP = pi; starU = ui; pi++; continue; }
            if (c == '^') {
                if (ui == ul) { pi++; continue; }
                if (isSep(u[ui])) { pi++; ui++; continue; }
            } else if (ui < ul && u[ui] == c) { pi++; ui++; continue; }
        }
        if (starP >= 0 && starU < ul) { pi = starP + 1; ui = ++starU; continue; }
        return false;
    }
}

std::string siteOf(const char* h, int n) {
    int dots[3] = {-1, -1, -1};
    int found = 0;
    for (int i = n - 1; i >= 0 && found < 3; i--) if (h[i] == '.') dots[found++] = i;
    if (found < 2) return std::string(h, n);
    int start = dots[1] + 1;
    return std::string(h + start, n - start);
}

struct FilterIndex {
    std::vector<Rule> rules;
    std::unordered_map<uint32_t, std::vector<uint32_t>> byHost, byToken;
    std::vector<uint32_t> generic;
};

class FilterEngine {
public:
    std::string pool;
    std::vector<uint32_t> dom;
    FilterIndex block, allow;
    int count = 0;

    bool loadFile(const char* path) {
        FILE* f = std::fopen(path, "rb");
        if (!f) return false;
        std::string line;
        char buf[1 << 15];
        size_t n;
        while ((n = std::fread(buf, 1, sizeof(buf), f)) > 0) {
            for (size_t i = 0; i < n; i++) {
                if (buf[i] == '\n') { addLine(line); line.clear(); }
                else if (buf[i] != '\r') line.push_back(buf[i]);
            }
        }
        if (!line.empty()) addLine(line);
        std::fclose(f);
        return true;
    }

    static bool isOptions(const std::string& s, size_t from) {
        for (size_t i = from; i < s.size(); i++) {
            char c = s[i];
            if (!(isAlnumLow(c) || c == '-' || c == '_' || c == ',' || c == '=' || c == '|' || c == '~' || c == '.')) return false;
        }
        return true;
    }

    static uint32_t bestToken(const std::string& p, uint8_t pf) {
        size_t bestLen = 0, bestPos = 0, i = 0, n = p.size();
        while (i < n) {
            if (!isAlnumLow(p[i])) { i++; continue; }
            size_t j = i;
            while (j < n && isAlnumLow(p[j])) j++;
            bool leftOk = i > 0 ? p[i - 1] != '*' : (pf & F_START) != 0;
            bool rightOk = j < n ? p[j] != '*' : (pf & F_END) != 0;
            if (leftOk && rightOk && j - i >= 3 && j - i > bestLen) { bestLen = j - i; bestPos = i; }
            i = j;
        }
        return bestLen ? fnv32(p.data() + bestPos, bestLen) : 0;
    }

    void addLine(std::string& l) {
        size_t a = l.find_first_not_of(" \t");
        if (a == std::string::npos) return;
        size_t b = l.find_last_not_of(" \t");
        std::string s = l.substr(a, b - a + 1);
        if (s.empty() || s[0] == '!' || s[0] == '[') return;
        bool exc = false;
        if (s.compare(0, 2, "@@") == 0) { exc = true; s.erase(0, 2); }
        uint16_t types = 0;
        uint8_t flags = 0;
        std::vector<uint32_t> doms;
        size_t d = s.rfind('$');
        if (d != std::string::npos && d + 1 < s.size() && isOptions(s, d + 1)) {
            std::string opts = s.substr(d + 1);
            s.erase(d);
            size_t pos = 0;
            while (pos <= opts.size()) {
                size_t c = opts.find(',', pos);
                if (c == std::string::npos) c = opts.size();
                std::string o = opts.substr(pos, c - pos);
                pos = c + 1;
                if (o.empty() || o == "match-case") continue;
                if (o == "third-party" || o == "3p") flags |= F_3P;
                else if (o == "~third-party" || o == "1p" || o == "first-party") flags |= F_1P;
                else if (o == "important") flags |= F_IMP;
                else if (o == "script") types |= T_SCRIPT;
                else if (o == "image") types |= T_IMAGE;
                else if (o == "stylesheet" || o == "css") types |= T_STYLE;
                else if (o == "object") types |= T_OBJECT;
                else if (o == "xmlhttprequest" || o == "xhr") types |= T_XHR;
                else if (o == "subdocument" || o == "frame") types |= T_SUBDOC;
                else if (o == "ping") types |= T_PING;
                else if (o == "media") types |= T_MEDIA;
                else if (o == "font") types |= T_FONT;
                else if (o == "other") types |= T_OTHER;
                else if (o == "popup") types |= T_POPUP;
                else if (o == "websocket") types |= T_WS;
                else if (o.compare(0, 7, "domain=") == 0) {
                    std::string list = o.substr(7);
                    size_t p2 = 0;
                    while (p2 <= list.size()) {
                        size_t q = list.find('|', p2);
                        if (q == std::string::npos) q = list.size();
                        std::string dm = list.substr(p2, q - p2);
                        p2 = q + 1;
                        if (dm.empty()) continue;
                        bool ex = dm[0] == '~';
                        if (ex) dm.erase(0, 1);
                        uint32_t h = fnv32(dm.data(), dm.size());
                        doms.push_back(ex ? (h | 0x80000000u) : (h & 0x7fffffffu));
                    }
                } else return;
            }
        }
        if (s.empty() || (s.size() > 2 && s[0] == '/' && s.back() == '/')) return;
        uint8_t pf = flags;
        if (s.compare(0, 2, "||") == 0) { pf |= F_HOST; s.erase(0, 2); }
        else if (s[0] == '|') { pf |= F_START; s.erase(0, 1); }
        if (!s.empty() && s.back() == '|') { pf |= F_END; s.pop_back(); }
        for (auto& ch : s) if (ch >= 'A' && ch <= 'Z') ch = static_cast<char>(ch + 32);

        Rule r{};
        r.flags = pf;
        r.types = types;
        r.dOff = static_cast<uint32_t>(dom.size());
        r.dCnt = static_cast<uint16_t>(std::min<size_t>(doms.size(), 60000));
        for (uint32_t h : doms) dom.push_back(h);

        std::string host, rest = s;
        if (pf & F_HOST) {
            size_t e = s.find_first_of("/^*:?|");
            host = s.substr(0, e == std::string::npos ? s.size() : e);
            rest = e == std::string::npos ? "" : s.substr(e);
            if (host.empty() || host.find('.') == std::string::npos) return;
        }
        r.pOff = static_cast<uint32_t>(pool.size());
        r.pLen = static_cast<uint32_t>(rest.size());
        pool += rest;
        if (pf & F_HOST) {
            r.hOff = static_cast<uint32_t>(pool.size());
            r.hLen = static_cast<uint32_t>(host.size());
            pool += host;
        }
        FilterIndex& ix = exc ? allow : block;
        uint32_t id = static_cast<uint32_t>(ix.rules.size());
        ix.rules.push_back(r);
        count++;
        if (pf & F_HOST) ix.byHost[fnv32(host.data(), host.size())].push_back(id);
        else {
            uint32_t tok = bestToken(rest, pf);
            if (tok) ix.byToken[tok].push_back(id);
            else ix.generic.push_back(id);
        }
    }

    bool matchRule(const Rule& r, const MatchCtx& c) const {
        if ((r.flags & F_3P) && !c.third) return false;
        if ((r.flags & F_1P) && c.third) return false;
        if (r.types) {
            if (!(r.types & c.type)) return false;
        } else if (c.type & (T_POPUP | T_DOC)) return false;
        if (r.dCnt) {
            bool hasInc = false, incHit = false;
            for (uint32_t k = 0; k < r.dCnt; k++) {
                uint32_t e = dom[r.dOff + k];
                bool ex = (e & 0x80000000u) != 0;
                if (!ex) hasInc = true;
                bool hit = false;
                for (int i = 0; i <= c.pageLen && !hit; i++) {
                    if (i == 0 || c.page[i - 1] == '.') {
                        uint32_t h = fnv32(c.page + i, c.pageLen - i);
                        if ((h & 0x7fffffffu) == (e & 0x7fffffffu)) hit = true;
                    }
                }
                if (hit) { if (ex) return false; incHit = true; }
            }
            if (hasInc && !incHit) return false;
        }
        const char* p = pool.data() + r.pOff;
        bool endA = (r.flags & F_END) != 0;
        if (r.flags & F_HOST) return globMatch(p, static_cast<int>(r.pLen), c.url, c.urlLen, c.hostEnd, endA);
        if (r.flags & F_START) return globMatch(p, static_cast<int>(r.pLen), c.url, c.urlLen, 0, endA);
        if (r.pLen == 0) return true;
        char first = p[0];
        bool lit = first != '*' && first != '^';
        for (int s = 0; s < c.urlLen; s++) {
            if (lit && c.url[s] != first) continue;
            if (globMatch(p, static_cast<int>(r.pLen), c.url, c.urlLen, s, endA)) return true;
        }
        return false;
    }

    bool find(const FilterIndex& ix, const MatchCtx& c, bool* imp) const {
        for (int i = c.hostStart; i < c.hostEnd; i++) {
            if (i != c.hostStart && c.url[i - 1] != '.') continue;
            auto it = ix.byHost.find(fnv32(c.url + i, c.hostEnd - i));
            if (it == ix.byHost.end()) continue;
            for (uint32_t id : it->second) {
                const Rule& r = ix.rules[id];
                if (static_cast<int>(r.hLen) != c.hostEnd - i || std::memcmp(pool.data() + r.hOff, c.url + i, r.hLen) != 0) continue;
                if (matchRule(r, c)) { if (imp) *imp = (r.flags & F_IMP) != 0; return true; }
            }
        }
        int tokens = 0;
        for (int i = 0; i < c.urlLen && tokens < 160;) {
            if (!isAlnumLow(c.url[i])) { i++; continue; }
            int j = i;
            while (j < c.urlLen && isAlnumLow(c.url[j])) j++;
            if (j - i >= 3) {
                tokens++;
                auto it = ix.byToken.find(fnv32(c.url + i, j - i));
                if (it != ix.byToken.end()) {
                    for (uint32_t id : it->second) {
                        if (matchRule(ix.rules[id], c)) { if (imp) *imp = (ix.rules[id].flags & F_IMP) != 0; return true; }
                    }
                }
            }
            i = j;
        }
        for (uint32_t id : ix.generic) {
            if (matchRule(ix.rules[id], c)) { if (imp) *imp = (ix.rules[id].flags & F_IMP) != 0; return true; }
        }
        return false;
    }

    int match(const std::string& url, const std::string& page, uint16_t type) const {
        size_t sch = url.find("://");
        if (sch == std::string::npos || sch > 6) return 0;
        MatchCtx c{};
        c.url = url.data();
        c.urlLen = static_cast<int>(url.size());
        c.hostStart = static_cast<int>(sch) + 3;
        int e = c.hostStart;
        while (e < c.urlLen && url[e] != '/' && url[e] != ':' && url[e] != '?' && url[e] != '#') e++;
        c.hostEnd = e;
        if (c.hostEnd <= c.hostStart) return 0;
        c.page = page.data();
        c.pageLen = static_cast<int>(page.size());
        c.type = type ? type : static_cast<uint16_t>(T_OTHER);
        c.third = page.empty() ? true : siteOf(url.data() + c.hostStart, c.hostEnd - c.hostStart) != siteOf(page.data(), static_cast<int>(page.size()));
        bool imp = false;
        if (!find(block, c, &imp)) return 0;
        if (imp) return 1;
        if (find(allow, c, nullptr)) return 2;
        return 1;
    }
};

std::shared_ptr<FilterEngine> gFilter;
std::mutex gFilterMu;

std::string lowerStr(const char* s) {
    if (!s) return {};
    std::string r(s);
    for (auto& ch : r) if (ch >= 'A' && ch <= 'Z') ch = static_cast<char>(ch + 32);
    return r;
}

// =====================================================================
// LunoFX realtime PCM-16 DSP engine (10-band EQ, bass, width, reverb, 8D, normalizer, limiter)
// =====================================================================
constexpr int kBands = 10;
constexpr double kFreqs[kBands] = {31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};
constexpr double kPi = 3.14159265358979323846;

struct FxParams {
    std::atomic<bool> on{false};
    std::atomic<float> eq[kBands];
    std::atomic<float> bass{0}, width{1}, rvMix{0}, rvRoom{0.5f}, rvDamp{0.5f};
    std::atomic<bool> p8On{false};
    std::atomic<float> p8Period{8}, p8Depth{1};
    std::atomic<bool> normOn{false};
    std::atomic<float> normTarget{-16};
    std::atomic<uint32_t> version{1};
    FxParams() { for (auto& e : eq) e.store(0.f); }
};

FxParams gFxP;

struct Biquad { double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0; };
struct BiState { double z1 = 0, z2 = 0; };
inline double runBi(const Biquad& c, BiState& s, double x) {
    double y = c.b0 * x + s.z1;
    s.z1 = c.b1 * x - c.a1 * y + s.z2;
    s.z2 = c.b2 * x - c.a2 * y;
    return y;
}
Biquad normBi(double b0, double b1, double b2, double a0, double a1, double a2) {
    return {b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0};
}
Biquad peaking(double fs, double f0, double dB, double Q) {
    double A = std::pow(10.0, dB / 40.0);
    double w0 = 2 * kPi * f0 / fs, al = std::sin(w0) / (2 * Q), c = std::cos(w0);
    return normBi(1 + al * A, -2 * c, 1 - al * A, 1 + al / A, -2 * c, 1 - al / A);
}
Biquad lowShelf(double fs, double f0, double dB) {
    double A = std::pow(10.0, dB / 40.0);
    double w0 = 2 * kPi * f0 / fs, c = std::cos(w0);
    double al = std::sin(w0) / 2 * std::sqrt(2.0);
    double sa = 2 * std::sqrt(A) * al;
    return normBi(A * ((A + 1) - (A - 1) * c + sa), 2 * A * ((A - 1) - (A + 1) * c),
                  A * ((A + 1) - (A - 1) * c - sa), (A + 1) + (A - 1) * c + sa,
                  -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sa);
}
Biquad highPass(double fs, double f0, double Q) {
    double w0 = 2 * kPi * f0 / fs, al = std::sin(w0) / (2 * Q), c = std::cos(w0);
    return normBi((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
}

struct Comb {
    std::vector<float> buf;
    int idx = 0;
    float store = 0;
    void init(int n) { buf.assign(std::max(n, 1), 0.f); idx = 0; store = 0; }
    inline float tick(float in, float fb, float damp) {
        float out = buf[idx];
        store = out * (1.f - damp) + store * damp;
        buf[idx] = in + store * fb;
        if (++idx >= static_cast<int>(buf.size())) idx = 0;
        return out;
    }
};
struct Allpass {
    std::vector<float> buf;
    int idx = 0;
    void init(int n) { buf.assign(std::max(n, 1), 0.f); idx = 0; }
    inline float tick(float in) {
        float b = buf[idx];
        buf[idx] = in + b * 0.5f;
        if (++idx >= static_cast<int>(buf.size())) idx = 0;
        return b - in;
    }
};

constexpr int kCombT[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
constexpr int kAllT[4] = {556, 441, 341, 225};
constexpr int kSpread = 23;

class FxEngine {
public:
    FxEngine() { configure(48000, 2); }

    void configure(int rate, int channels) {
        sr = rate > 8000 ? rate : 48000;
        nch = channels == 1 ? 1 : 2;
        double k = sr / 44100.0;
        for (int i = 0; i < 8; i++) {
            combL[i].init(static_cast<int>(kCombT[i] * k));
            combR[i].init(static_cast<int>((kCombT[i] + kSpread) * k));
        }
        for (int i = 0; i < 4; i++) {
            allL[i].init(static_cast<int>(kAllT[i] * k));
            allR[i].init(static_cast<int>((kAllT[i] + kSpread) * k));
        }
        delay.assign(512, 0.f);
        reset();
        seen = 0;
    }

    void reset() {
        for (auto& ch : eqS) for (auto& s : ch) s = BiState();
        for (auto& s : bassS) s = BiState();
        nhpS = BiState();
        ms = 0; ng = 1; ngTarget = 1; normCount = 0;
        phase = 0; wp = 0; lpL = lpR = 0; lim = 1;
        std::fill(delay.begin(), delay.end(), 0.f);
        for (int i = 0; i < 8; i++) { combL[i].init(static_cast<int>(combL[i].buf.size())); combR[i].init(static_cast<int>(combR[i].buf.size())); }
        for (int i = 0; i < 4; i++) { allL[i].init(static_cast<int>(allL[i].buf.size())); allR[i].init(static_cast<int>(allR[i].buf.size())); }
    }

    void process(const int16_t* in, int16_t* out, int frames) {
        uint32_t v = gFxP.version.load(std::memory_order_acquire);
        bool on = gFxP.on.load(std::memory_order_relaxed);
        if (v != seen) { seen = v; rebuild(); }
        if (!on || !anyEffect) {
            std::memmove(out, in, static_cast<size_t>(frames) * nch * sizeof(int16_t));
            return;
        }
        const float inv = 1.f / 32768.f;
        const bool st = nch == 2;
        for (int i = 0; i < frames; i++) {
            float l = in[i * nch] * inv;
            float r = st ? in[i * nch + 1] * inv : l;
            if (normOn) {
                double d = runBi(nhpC, nhpS, 0.5 * (l + r));
                ms += msK * (d * d - ms);
                if (++normCount >= 512) {
                    normCount = 0;
                    double db = 10.0 * std::log10(ms + 1e-12);
                    if (db > -55.0) ngTarget = std::pow(10.0, std::clamp(normTargetDb - db, -12.0, 12.0) / 20.0);
                }
                ng += (ngTarget - ng) * (ngTarget < ng ? atk : rel);
                l = static_cast<float>(l * ng);
                r = static_cast<float>(r * ng);
            }
            double xl = l, xr = r;
            for (int b = 0; b < kBands; b++) {
                if (!eqOn[b]) continue;
                xl = runBi(eqC[b], eqS[0][b], xl);
                if (st) xr = runBi(eqC[b], eqS[1][b], xr);
            }
            if (bassOn) {
                xl = runBi(bassC, bassS[0], xl);
                if (st) xr = runBi(bassC, bassS[1], xr);
            }
            l = static_cast<float>(xl);
            r = st ? static_cast<float>(xr) : l;
            if (st && p8On) {
                phase += p8Inc;
                if (phase > 2 * kPi) phase -= 2 * kPi;
                float p = static_cast<float>(std::sin(phase));
                delay[wp] = 0.5f * (l + r);
                float ang = (p + 1.f) * static_cast<float>(kPi) * 0.25f;
                float gl = std::cos(ang) * 1.41421356f, gr = std::sin(ang) * 1.41421356f;
                float mL = tap((p > 0 ? p : 0.f) * maxDelay);
                float mR = tap((p < 0 ? -p : 0.f) * maxDelay);
                wp = (wp + 1) & 511;
                float aL = std::exp(-2.f * static_cast<float>(kPi) * (18000.f - 15500.f * (p > 0 ? p : 0.f)) / sr);
                float aR = std::exp(-2.f * static_cast<float>(kPi) * (18000.f - 15500.f * (p < 0 ? -p : 0.f)) / sr);
                lpL = (1.f - aL) * (mL * gl) + aL * lpL;
                lpR = (1.f - aR) * (mR * gr) + aR * lpR;
                l = l * (1.f - p8Depth) + lpL * p8Depth;
                r = r * (1.f - p8Depth) + lpR * p8Depth;
            }
            if (st && widthOn) {
                float m = 0.5f * (l + r), sd = 0.5f * (l - r) * widthV;
                l = m + sd; r = m - sd;
            }
            if (rvOn) {
                float inp = (st ? 0.5f * (l + r) : l) * 0.015f;
                float wl = 0, wr = 0;
                for (int c = 0; c < 8; c++) {
                    wl += combL[c].tick(inp, rvFb, rvDamp);
                    if (st) wr += combR[c].tick(inp, rvFb, rvDamp);
                }
                for (int a = 0; a < 4; a++) {
                    wl = allL[a].tick(wl);
                    if (st) wr = allR[a].tick(wr);
                }
                l = l * rvDry + wl * rvWet;
                r = st ? r * rvDry + wr * rvWet : l;
            }
            float peak = std::max(std::fabs(l), std::fabs(r));
            float tg = peak > 0.97f ? 0.97f / peak : 1.f;
            if (tg < lim) lim = tg; else lim += (1.f - lim) * limRel;
            l = std::clamp(l * lim, -1.f, 1.f);
            r = std::clamp(r * lim, -1.f, 1.f);
            out[i * nch] = static_cast<int16_t>(std::lrintf(l * 32767.f));
            if (st) out[i * nch + 1] = static_cast<int16_t>(std::lrintf(r * 32767.f));
        }
    }

private:
    int sr = 48000, nch = 2;
    uint32_t seen = 0;
    bool anyEffect = false, bassOn = false, normOn = false, p8On = false, widthOn = false, rvOn = false;
    Biquad eqC[kBands], bassC, nhpC;
    bool eqOn[kBands] = {};
    BiState eqS[2][kBands], bassS[2], nhpS;
    double normTargetDb = -16, ms = 0, ng = 1, ngTarget = 1, msK = 0, atk = 0, rel = 0, phase = 0, p8Inc = 0;
    float p8Depth = 1, maxDelay = 30, widthV = 1, rvFb = 0.84f, rvDamp = 0.2f, rvWet = 0, rvDry = 1, lim = 1, limRel = 0.0002f;
    std::vector<float> delay;
    int wp = 0, normCount = 0;
    float lpL = 0, lpR = 0;
    Comb combL[8], combR[8];
    Allpass allL[4], allR[4];

    float tap(float d) const {
        int i = static_cast<int>(d);
        float f = d - i;
        float a = delay[(wp - i) & 511], b = delay[(wp - i - 1) & 511];
        return a + (b - a) * f;
    }

    void rebuild() {
        bool any = false;
        for (int b = 0; b < kBands; b++) {
            float g = gFxP.eq[b].load(std::memory_order_relaxed);
            eqOn[b] = std::fabs(g) > 0.05f && kFreqs[b] < 0.45 * sr;
            if (eqOn[b]) { eqC[b] = peaking(sr, kFreqs[b], g, 1.41); any = true; }
        }
        float bass = gFxP.bass.load(std::memory_order_relaxed);
        bassOn = bass > 0.05f;
        if (bassOn) { bassC = lowShelf(sr, 100.0, bass); any = true; }
        normOn = gFxP.normOn.load(std::memory_order_relaxed);
        if (normOn) {
            normTargetDb = gFxP.normTarget.load(std::memory_order_relaxed);
            nhpC = highPass(sr, 100.0, 0.707);
            msK = 1.0 / (sr * 3.0);
            atk = 1.0 - std::exp(-1.0 / (sr * 0.6));
            rel = 1.0 - std::exp(-1.0 / (sr * 2.5));
            any = true;
        }
        p8On = gFxP.p8On.load(std::memory_order_relaxed) && nch == 2;
        if (p8On) {
            p8Inc = 2 * kPi / (sr * std::max(2.0f, gFxP.p8Period.load(std::memory_order_relaxed)));
            p8Depth = std::clamp(gFxP.p8Depth.load(std::memory_order_relaxed), 0.f, 1.f);
            maxDelay = std::min(200.f, 0.00065f * sr);
            any = true;
        }
        widthV = std::clamp(gFxP.width.load(std::memory_order_relaxed), 0.f, 3.f);
        widthOn = nch == 2 && std::fabs(widthV - 1.f) > 0.01f;
        any = any || widthOn;
        float mix = std::clamp(gFxP.rvMix.load(std::memory_order_relaxed), 0.f, 1.f);
        rvOn = mix > 0.005f;
        if (rvOn) {
            float room = std::clamp(gFxP.rvRoom.load(std::memory_order_relaxed), 0.f, 1.f);
            rvFb = 0.7f + room * 0.28f;
            rvDamp = std::clamp(gFxP.rvDamp.load(std::memory_order_relaxed), 0.f, 1.f) * 0.4f;
            rvWet = mix * 3.f;
            rvDry = 1.f - mix * 0.5f;
            any = true;
        }
        limRel = static_cast<float>(1.0 - std::exp(-1.0 / (sr * 0.1)));
        anyEffect = any;
    }
};

} // namespace

extern "C" {

void sparky_free_string(char* ptr) {
    if (ptr) std::free(ptr);
}

void sparky_core_set_http_backend(SparkyHttpCallback cb) {
    {
        std::lock_guard<std::mutex> l(gHttpCbMu);
        gHttpCb = cb;
    }
    http::setBackend(callHostHttp);
}

char* sparky_lazyluno_resolve(
    const char* videoId,
    const char* cookie,
    const char* hl,
    const char* gl,
    const char* clientsCsv,
    const char* visitorData,
    const char* poToken
) {
    json out;
    try {
        ExtractorConfig cfg;
        cfg.hl = (hl && hl[0]) ? hl : "en";
        cfg.gl = (gl && gl[0]) ? gl : "US";
        std::string list = clientsCsv ? clientsCsv : "";
        if (!list.empty()) {
            cfg.spoof.clientOrder.clear();
            cfg.spoof.appendAuthFallback = false;
            size_t i = 0;
            while (i <= list.size()) {
                size_t j = list.find(',', i);
                if (j == std::string::npos) j = list.size();
                std::string n = list.substr(i, j - i);
                if (n == "ANDROID_APP" || n == "ANDROID") cfg.spoof.clientOrder.push_back(ClientType::ANDROID_APP);
                else if (n == "IOS") cfg.spoof.clientOrder.push_back(ClientType::IOS);
                else if (n == "TV_EMBEDDED") cfg.spoof.clientOrder.push_back(ClientType::TV_EMBEDDED);
                else if (n == "TVHTML5") cfg.spoof.clientOrder.push_back(ClientType::TVHTML5);
                else if (n == "TVHTML5_SIMPLY") cfg.spoof.clientOrder.push_back(ClientType::TVHTML5_SIMPLY);
                else if (n == "MWEB") cfg.spoof.clientOrder.push_back(ClientType::MWEB);
                else if (n == "VISIONOS") cfg.spoof.clientOrder.push_back(ClientType::VISIONOS);
                else if (n == "ANDROID_VR" || n == "VR") cfg.spoof.clientOrder.push_back(ClientType::ANDROID_VR);
                else if (n == "WEB_CREATOR") cfg.spoof.clientOrder.push_back(ClientType::WEB_CREATOR);
                else if (n == "WEB") cfg.spoof.clientOrder.push_back(ClientType::WEB);
                else if (n == "TV_SAMSUNG") cfg.spoof.clientOrder.push_back(ClientType::TV_SAMSUNG);
                else if (n == "AGE") cfg.spoof.authFirst = true;
                i = j + 1;
            }
            if (cfg.spoof.clientOrder.empty()) {
                cfg.spoof.clientOrder = SpoofConfig::defaultConfig().clientOrder;
                cfg.spoof.appendAuthFallback = true;
            }
        }
        cfg.visitorData = visitorData ? visitorData : "";
        cfg.spoof.poToken = poToken ? poToken : "";

        Extractor ex(cfg);
        if (cookie && cookie[0]) ex.setAuth(AuthCookies::fromCookieString(cookie));

        VideoInfo info = ex.fetchVideo(videoId ? videoId : "");
        std::string client, note;
        for (const auto& t : info.tags) {
            if (t.rfind("client:", 0) == 0) client = t.substr(7);
            else if (t.rfind("note:", 0) == 0) note = t.substr(5);
        }
        out["ok"] = true;
        out["client"] = client;
        out["note"] = note;
        out["title"] = info.title;
        out["author"] = info.channelName;
        out["durationMs"] = info.durationMs;
        out["live"] = info.isLive;
        out["age"] = lazyluno::innertube::ageGateSeen();
        out["description"] = info.description;
        if (info.hlsManifestUrl) out["hls"] = *info.hlsManifestUrl;
        out["streams"] = json::array();
        for (const auto& s : info.adaptiveStreams) out["streams"].push_back(streamJson(s));
        for (const auto& s : info.muxedStreams) out["streams"].push_back(streamJson(s));
    } catch (const Error& e) {
        out = {{"ok", false}, {"error", e.what()}, {"code", static_cast<int>(e.code)}, {"age", lazyluno::innertube::ageGateSeen()}};
    } catch (const std::exception& e) {
        out = {{"ok", false}, {"error", std::string("lazyluno: ") + e.what()}, {"code", -1}};
    } catch (...) {
        out = {{"ok", false}, {"error", "lazyluno: unknown error"}, {"code", -1}};
    }
    return dupCStr(out.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace));
}

int sparky_hosts_open(const char* path) {
    if (!path || !path[0]) return -1;
    HostMap fresh;
    if (!mapHostsFile(path, fresh)) return -1;
    std::unique_lock<std::shared_mutex> w(gHostLock);
    HostMap old = gHostMap;
    gHostMap = fresh;
    if (old.base) munmap(old.base, old.len);
    return static_cast<int>(fresh.count);
}

bool sparky_hosts_is_blocked(const char* host) {
    if (!host || !host[0]) return false;
    size_t n = std::strlen(host);
    if (n == 0 || n > 253) return false;
    std::shared_lock<std::shared_mutex> r(gHostLock);
    if (!gHostMap.items) return false;
    size_t start = 0;
    while (true) {
        if (hostHas(gHostMap, fnv64Lower(host + start, n - start))) return true;
        const char* dot = static_cast<const char*>(std::memchr(host + start, '.', n - start));
        if (!dot) return false;
        start = static_cast<size_t>(dot - host) + 1;
        if (start >= n) return false;
    }
}

int sparky_filter_load(const char* path) {
    if (!path || !path[0]) return -1;
    auto e = std::make_shared<FilterEngine>();
    if (!e->loadFile(path)) return -1;
    int cnt = e->count;
    std::lock_guard<std::mutex> l(gFilterMu);
    gFilter = std::move(e);
    return cnt;
}

int sparky_filter_match(const char* url, const char* pageHost, int resourceType) {
    std::shared_ptr<FilterEngine> e;
    {
        std::lock_guard<std::mutex> l(gFilterMu);
        e = gFilter;
    }
    if (!e || !url || !url[0]) return 0;
    return e->match(lowerStr(url), lowerStr(pageHost), static_cast<uint16_t>(resourceType));
}

SparkyFxHandle sparky_fx_create(void) {
    return new (std::nothrow) FxEngine();
}

void sparky_fx_destroy(SparkyFxHandle h) {
    delete static_cast<FxEngine*>(h);
}

void sparky_fx_configure(SparkyFxHandle h, int sampleRate, int channels) {
    if (h) static_cast<FxEngine*>(h)->configure(sampleRate, channels);
}

void sparky_fx_reset(SparkyFxHandle h) {
    if (h) static_cast<FxEngine*>(h)->reset();
}

void sparky_fx_set_all(
    bool on, const float* eq10, float bass, float width,
    float rvMix, float rvRoom, float rvDamp,
    bool p8On, float p8Period, float p8Depth,
    bool normOn, float normTarget
) {
    gFxP.on.store(on);
    if (eq10) for (int i = 0; i < kBands; i++) gFxP.eq[i].store(eq10[i]);
    gFxP.bass.store(bass);
    gFxP.width.store(width);
    gFxP.rvMix.store(rvMix);
    gFxP.rvRoom.store(rvRoom);
    gFxP.rvDamp.store(rvDamp);
    gFxP.p8On.store(p8On);
    gFxP.p8Period.store(p8Period);
    gFxP.p8Depth.store(p8Depth);
    gFxP.normOn.store(normOn);
    gFxP.normTarget.store(normTarget);
    gFxP.version.fetch_add(1);
}

int sparky_fx_process_pcm16(SparkyFxHandle h, const int16_t* input, int16_t* output, int frames, int channels) {
    if (!h || !input || !output || frames <= 0) return 0;
    (void) channels;
    static_cast<FxEngine*>(h)->process(input, output, frames);
    return frames;
}

bool sparky_ed25519_verify(const uint8_t* msg, size_t msgLen, const uint8_t* sig64, const uint8_t* pubKey32) {
    if (!msg || !sig64 || !pubKey32) return false;
    return ed25519_verify(sig64, msg, msgLen, pubKey32) != 0;
}

} // extern "C"
