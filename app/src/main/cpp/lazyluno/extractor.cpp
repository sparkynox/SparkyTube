// LazyLuno - extractor.cpp
// Ties it together: player request -> parse -> decipher if a stream came back with signatureCipher.

#include "lazyluno/lazyluno.h"
#include "lazyluno/embedded.h"
#include "lazyluno/jsplayer.h"

#include <dirent.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <fstream>
#include <map>
#include <sstream>
#include <stdexcept>
#include <mutex>
#include <unordered_map>
#include <vector>

namespace lazyluno {

namespace {

const char* kDesktopUa =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/137.0.0.0 Safari/537.36";

std::string playerDiskKey(const std::string& url) {
    auto p = url.find("/s/player/");
    if (p == std::string::npos) return {};
    std::string tail = url.substr(p + 10);
    std::string safe;
    safe.reserve(tail.size());
    for (char ch : tail) {
        if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')) safe += ch;
        else safe += '_';
    }
    return safe.size() > 80 ? safe.substr(0, 80) : safe;
}

std::string loadPlayerDisk(const std::string& url) {
    std::string dir = jsplayer::getCacheDir();
    std::string key = playerDiskKey(url);
    if (dir.empty() || key.empty()) return {};
    std::ifstream f(dir + "/lz_pjs_" + key + ".js", std::ios::binary);
    if (!f) return {};
    std::stringstream ss;
    ss << f.rdbuf();
    std::string out = ss.str();
    return out.size() > 10000 ? out : std::string();
}

void savePlayerDisk(const std::string& url, const std::string& js) {
    if (js.size() <= 10000) return;
    std::string dir = jsplayer::getCacheDir();
    std::string key = playerDiskKey(url);
    if (dir.empty() || key.empty()) return;
    std::string keep = "lz_pjs_" + key + ".js";
    std::vector<std::pair<std::string, std::string>> existing;
    if (DIR* d = opendir(dir.c_str())) {
        while (dirent* e = readdir(d)) {
            std::string n = e->d_name;
            if (n.rfind("lz_pjs_", 0) == 0 && n != keep) existing.emplace_back(n, dir + "/" + n);
        }
        closedir(d);
    }
    // Keep at most 1 previous variant on disk (2 total: e.g. base + tcl) so cache stays small.
    if (existing.size() > 1) {
        for (size_t i = 0; i + 1 < existing.size(); ++i) unlink(existing[i].second.c_str());
    }
    std::string path = dir + "/" + keep;
    std::string tmp = path + ".tmp";
    {
        std::ofstream o(tmp, std::ios::binary | std::ios::trunc);
        if (!o) return;
        o << js;
    }
    rename(tmp.c_str(), path.c_str());
}

std::string httpGet(const std::string& url, int connectMs, int timeoutMs, const char* what) {
    http::Request r;
    r.url = url;
    r.connectTimeoutMs = connectMs;
    r.timeoutMs = timeoutMs;
    r.headers = {{"User-Agent", kDesktopUa}, {"Cookie", "SOCS=CAI"}};
    auto resp = http::perform(r);
    if (!resp.ok())
        throw Error(ErrorCode::NetworkError, std::string("failed to fetch ") + what + " (HTTP " +
                                                 std::to_string(resp.status) + ")");
    return resp.body;
}

// "PLAYER_JS_URL":"\/s\/player\/xxxx\/player_ias.vflset\/en_US\/base.js"
std::string findPlayerJsUrl(const std::string& page) {
    std::string path;
    static const std::string marker = "\"PLAYER_JS_URL\":\"";
    auto pos = page.find(marker);
    if (pos != std::string::npos) {
        pos += marker.size();
        path = page.substr(pos, page.find('"', pos) - pos);
    } else {
        pos = page.find("/s/player/");
        if (pos == std::string::npos) throw Error(ErrorCode::ParseError, "player JS url not found in page");
        auto start = page.rfind('"', pos) + 1;
        path = page.substr(start, page.find('"', pos) - start);
    }
    std::string url;
    for (size_t i = 0; i < path.size(); ++i) {
        if (path[i] == '\\' && i + 1 < path.size() && path[i + 1] == '/') { url += '/'; ++i; }
        else url += path[i];
    }
    if (url.compare(0, 4, "http") != 0) url = "https://www.youtube.com" + url;
    return url;
}

// one player js per process, an Extractor object lives for a single call
struct PlayerCache {
    std::mutex mu;
    std::string url;
    std::unordered_map<std::string, std::string> js;
};
PlayerCache& playerCache() {
    static PlayerCache c;
    return c;
}

} // namespace

struct Extractor::Impl {
    ExtractorConfig cfg;
    AuthCookies auth;
    bool authenticated = false;

    explicit Impl(ExtractorConfig c) : cfg(std::move(c)) {}

    // Fetch tiny /iframe_api (~1 KB) first (same trick as Echo-Music & NewPipeExtractor) instead of the ~1 MB homepage.
    std::string fetchCurrentPlayerJsUrl() {
        try {
            std::string api = httpGet("https://www.youtube.com/iframe_api", cfg.connectTimeoutMs, cfg.requestTimeoutMs,
                                      "iframe_api");
            static const std::string marker = "/s/player/";
            auto p = api.find(marker);
            if (p != std::string::npos) {
                p += marker.size();
                auto slash = api.find('/', p);
                if (slash != std::string::npos && slash > p) {
                    std::string id = api.substr(p, slash - p);
                    bool valid = id.size() >= 6 && id.size() <= 16;
                    for (char ch : id) {
                        if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') ||
                              (ch >= '0' && ch <= '9') || ch == '_' || ch == '-')) {
                            valid = false;
                            break;
                        }
                    }
                    if (valid) {
                        return "https://www.youtube.com/s/player/" + id + "/player_ias.vflset/en_US/base.js";
                    }
                }
            }
        } catch (const std::exception&) {
        }
        return findPlayerJsUrl(httpGet("https://www.youtube.com", cfg.connectTimeoutMs, cfg.requestTimeoutMs,
                                       "youtube homepage"));
    }

    // urlOverride: a player url found elsewhere (the embed page), becomes the current one
    std::string playerJs(const std::string& urlOverride = {}, bool makeCurrent = true) {
        auto& pc = playerCache();
        std::string url;
        {
            std::lock_guard<std::mutex> l(pc.mu);
            url = urlOverride.empty() ? pc.url : urlOverride;
            if (!url.empty()) {
                auto it = pc.js.find(url);
                if (it != pc.js.end()) {
                    if (makeCurrent) pc.url = url;
                    return it->second;
                }
            }
        }
        if (url.empty())
            url = fetchCurrentPlayerJsUrl();
        // Check disk cache before downloading ~2 MB over mobile data.
        std::string js = loadPlayerDisk(url);
        if (js.empty()) {
            // 2 MB over mobile data, give it more time than a normal api call and one more try
            int slow = cfg.requestTimeoutMs < 25000 ? 25000 : cfg.requestTimeoutMs;
            try {
                js = httpGet(url, cfg.connectTimeoutMs, slow, "player js");
            } catch (const std::exception&) {
                js = httpGet(url, cfg.connectTimeoutMs, slow, "player js");
            }
            savePlayerDisk(url, js);
        }
        std::lock_guard<std::mutex> l(pc.mu);
        if (makeCurrent) pc.url = url;
        if (pc.js.size() > 2) pc.js.clear();
        pc.js[url] = js;
        return js;
    }

    // the tcl player variant of the current player id: its signatureTimestamp (8 digits, ends in 001) is what the
    // downgraded TV client has to send, and the same js solves that client's urls
    std::string tvDowngradedUrl() {
        auto& pc = playerCache();
        std::string base;
        {
            std::lock_guard<std::mutex> l(pc.mu);
            base = pc.url;
        }
        if (base.empty())
            base = fetchCurrentPlayerJsUrl();
        auto p = base.find("/s/player/");
        if (p == std::string::npos) throw std::runtime_error("no player id in " + base.substr(0, 60));
        p += 10;
        std::string id = base.substr(p, base.find('/', p) - p);
        // yt-dlp special-cases this id to the tv flavour of the tcl player
        std::string path = id == "75013312" ? "tv-player-ias-tcl.vflset/tv-player-ias-tcl.js"
                                            : "player_ias_tcl.vflset/en_US/base.js";
        return "https://www.youtube.com/s/player/" + id + "/" + path;
    }

    VideoInfo doFetch(const std::string& videoId) {
        std::string client, json, note, tvUrl;
        bool usedAuth = false;
        SpoofConfig spoof = cfg.spoof;
        if (authenticated && spoof.authFirst && cfg.fetchPlayerJs) {
            try {
                tvUrl = tvDowngradedUrl();
                spoof.sts = jsplayer::signatureTimestamp(playerJs(tvUrl, false));
            } catch (const std::exception& e) {
                note += std::string("tv-sts:") + e.what() + " ";
                spoof.sts.clear();
            }
        }
        try {
            json = innertube::playerRequest(videoId, spoof, authenticated ? &auth : nullptr, cfg.visitorData,
                                            cfg.connectTimeoutMs, cfg.requestTimeoutMs, cfg.hl, cfg.gl, &client,
                                            &usedAuth);
        } catch (const Error& e) {
            if (e.code != ErrorCode::AgeRestricted) throw;
            // every normal client was refused: the embedded player is the way around an age gate
            // the racing clients all end up here at the same moment, only the first one does the work
            static std::mutex embMu;
            struct Seen { std::chrono::steady_clock::time_point at; std::string json, note; };
            static std::map<std::string, Seen> seen;
            std::lock_guard<std::mutex> l(embMu);
            auto now = std::chrono::steady_clock::now();
            auto it = seen.find(videoId);
            if (it == seen.end() || now - it->second.at > std::chrono::seconds(60)) {
                Seen sv;
                sv.at = now;
                auto getJs = [&](const std::string& u) {
                    try {
                        return playerJs(u);
                    } catch (const std::exception&) {
                        if (u.empty()) throw;
                        return playerJs();  // the embed page's url failed, the homepage one still works
                    }
                };
                sv.json = embedded::fetchPlayer(videoId, cfg.hl, cfg.gl, cfg.connectTimeoutMs, cfg.requestTimeoutMs,
                                                cfg.spoof.poToken, getJs, &sv.note);
                if (seen.size() > 8) seen.clear();
                it = seen.insert_or_assign(videoId, std::move(sv)).first;
            }
            json = it->second.json;
            note = it->second.note;
            if (json.empty()) throw Error(ErrorCode::AgeRestricted, std::string(e.what()) + " | " + note);
            client = "WEB_EMBEDDED_PLAYER";
        }
        auto info = parser::parsePlayerResponse(json);

        // a ciphered stream is "s=..&url=.." or "url=..&s=..", a usable one starts with http
        auto ciphered = [](const Stream& s) { return !s.url.empty() && s.url.compare(0, 4, "http") != 0; };
        // these clients get throttled to a crawl without the n param solved, the app style ones don't care
        const bool nClient = client != "ANDROID" && client != "IOS" && client != "IOS_PRODUCER" &&
                             client != "ANDROID_VR" && client != "VISIONOS";
        auto hasN = [](const Stream& s) {
            return s.url.find("&n=") != std::string::npos || s.url.find("?n=") != std::string::npos;
        };

        // Slow network single-stream mode: if a <=360p muxed stream already has a plain usable URL,
        // skip QuickJS decipher/n-solving entirely; otherwise only solve <=360p + audio streams.
        if (cfg.singleStreamOnly && !info.isLive) {
            auto plainReady = [&](const Stream& s) {
                return s.url.compare(0, 4, "http") == 0 && !(nClient && hasN(s));
            };
            std::vector<Stream> plainMuxed360;
            for (const auto& s : info.muxedStreams) {
                if (s.height > 0 && s.height <= 360 && plainReady(s)) plainMuxed360.push_back(s);
            }
            if (!plainMuxed360.empty()) {
                info.muxedStreams = std::move(plainMuxed360);
                info.adaptiveStreams.clear();
                note += "slow-single-muxed ";
            }
        }

        const size_t total = info.adaptiveStreams.size() + info.muxedStreams.size();
        auto needFixFor = [&](const Stream& s) {
            if (cfg.singleStreamOnly && !info.isLive && s.isVideoOnly() && s.height > 360) return false;
            return ciphered(s) || (nClient && hasN(s));
        };
        bool needsJs = false;
        for (auto& s : info.adaptiveStreams) needsJs |= needFixFor(s);
        for (auto& s : info.muxedStreams) needsJs |= needFixFor(s);

        if (needsJs && cfg.fetchPlayerJs) {
            // a cipher that can't be solved only costs those streams, the plain ones are still fine
            try {
                auto js = spoof.usedTvDowngraded ? playerJs(tvUrl, false) : playerJs();
                {
                    // one pass over the player for everything this answer needs
                    std::vector<std::string> sigs, ns;
                    for (auto* v : {&info.adaptiveStreams, &info.muxedStreams})
                        for (auto& st : *v)
                            if (needFixFor(st)) cipher::collect(st.url, sigs, ns);
                    jsplayer::warm(js, sigs, ns);
                }
                int sigOk = 0, sigBad = 0, nOk = 0, nBad = 0;
                auto addOnce = [&](const std::string& t) {
                    if (!t.empty() && note.find(t) == std::string::npos) note += t + " ";
                };
                auto fix = [&](Stream& s) {
                    if (s.url.empty() || !needFixFor(s)) return;
                    const bool wasCiphered = ciphered(s);
                    try {
                        std::string before = s.url, nNote;
                        if (wasCiphered) {
                            s.url = cipher::decipher(s.url, js);
                            ++sigOk;
                        } else {
                            s.url = cipher::solveThrottle(s.url, js, &nNote);
                            if (nNote.empty() && s.url != before) ++nOk; else { ++nBad; addOnce(nNote); }
                        }
                    } catch (const std::exception& e) {
                        ++sigBad;
                        addOnce(std::string("sig:") + e.what());
                    }
                };
                for (auto& s : info.adaptiveStreams) fix(s);
                for (auto& s : info.muxedStreams) fix(s);
                note += "[of " + std::to_string(total) + " streams: sig " + std::to_string(sigOk) + "/" +
                        std::to_string(sigOk + sigBad) + ", n " + std::to_string(nOk) + "/" +
                        std::to_string(nOk + nBad) + "] ";
            } catch (const std::exception& e) {
                note += std::string("js:") + e.what() + " ";
            }
        }
        // the player sends the UA of this client with the url, marked so ChunkedDataSource can pick it
        if (spoof.usedTvDowngraded || spoof.usedTvSamsung) {
            const char* marker = spoof.usedTvDowngraded ? "&lzua=tvd" : "&lzua=tvs";
            for (auto* v : {&info.adaptiveStreams, &info.muxedStreams})
                for (auto& st : *v)
                    if (st.url.compare(0, 4, "http") == 0) st.url += marker;
        }
        // anything still ciphered is unusable, drop it instead of handing the player a broken url
        auto dead = [&](const Stream& s) { return s.url.empty() || ciphered(s); };
        info.adaptiveStreams.erase(std::remove_if(info.adaptiveStreams.begin(), info.adaptiveStreams.end(), dead),
                                   info.adaptiveStreams.end());
        info.muxedStreams.erase(std::remove_if(info.muxedStreams.begin(), info.muxedStreams.end(), dead),
                                info.muxedStreams.end());
        if (client == "WEB_EMBEDDED_PLAYER" && info.adaptiveStreams.empty() && info.muxedStreams.empty()) {
            // an answer without a single usable stream is a failure, not a success
            std::string why = "embedded: 0 usable streams (" + std::to_string(total) + " in the answer";
            if (json.find("serverAbrStreamingUrl") != std::string::npos) why += ", sabr only";
            throw Error(ErrorCode::AgeRestricted, why + ") " + note);
        }
        info.tags.push_back("client:" + client);  // read back by the JNI layer
        info.tags.push_back(usedAuth ? "auth:1" : "auth:0");
        if (!note.empty()) info.tags.push_back("note:" + note);
        return info;
    }
};

Extractor::Extractor(ExtractorConfig cfg) : d(std::make_unique<Impl>(std::move(cfg))) {}
Extractor::~Extractor() = default;

void Extractor::setAuth(AuthCookies c) { d->auth = std::move(c); d->authenticated = d->auth.hasAuth(); }
void Extractor::clearAuth() { d->auth = {}; d->authenticated = false; }
bool Extractor::isAuthenticated() const { return d->authenticated; }
VideoInfo Extractor::fetchVideo(const std::string& id) { return d->doFetch(id); }

const Stream* VideoInfo::bestVideo(int maxHeight) const {
    const Stream* best = nullptr;
    for (auto& s : adaptiveStreams) {
        if (!s.isVideoOnly()) continue;
        if (maxHeight > 0 && s.height > maxHeight) continue;
        if (!best || s.height > best->height || (s.height == best->height && s.bitrate > best->bitrate)) best = &s;
    }
    return best;
}

const Stream* VideoInfo::bestAudio() const {
    const Stream* best = nullptr;
    for (auto& s : adaptiveStreams)
        if (s.isAudioOnly() && (!best || s.bitrate > best->bitrate)) best = &s;
    return best;
}

const Stream* VideoInfo::bestMuxed(int maxHeight) const {
    const Stream* best = nullptr;
    for (auto& s : muxedStreams) {
        if (maxHeight > 0 && s.height > maxHeight) continue;
        if (!best || s.height > best->height) best = &s;
    }
    return best;
}

} // namespace lazyluno
