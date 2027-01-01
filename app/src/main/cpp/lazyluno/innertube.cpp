// LazyLuno - innertube.cpp
// POST /youtubei/v1/player with a client cascade (TV_EMBEDDED -> TVHTML5 -> ANDROID -> IOS),
// auth header injection and a check of what came back.

#include "lazyluno/lazyluno.h"

#include <chrono>
#include <mutex>
#include <random>
#include <string>
#include <vector>

namespace lazyluno {
namespace innertube {

static constexpr auto INNERTUBE_BASE = "https://www.youtube.com/youtubei/v1";
static constexpr auto INNERTUBE_GAPIS_BASE = "https://youtubei.googleapis.com/youtubei/v1";

static std::string randomId(size_t n) {
    static const char kAlpha[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    static thread_local std::mt19937 rng{std::random_device{}()};
    std::uniform_int_distribution<size_t> d(0, sizeof(kAlpha) - 2);
    std::string r;
    for (size_t i = 0; i < n; ++i) r += kAlpha[d(rng)];
    return r;
}

static std::vector<std::pair<std::string, std::string>>
buildHeaders(const ClientProfile& client, const AuthCookies* auth, const std::string& visitorData) {
    std::vector<std::pair<std::string, std::string>> h;
    h.push_back({"Content-Type", "application/json"});
    h.push_back({"X-YouTube-Client-Name", client.clientId});
    h.push_back({"X-YouTube-Client-Version", client.clientVersion});
    h.push_back({"User-Agent", client.userAgent});
    if (client.useGapis) {
        h.push_back({"X-Goog-Api-Format-Version", "2"});
    } else {
        h.push_back({"Origin", "https://www.youtube.com"});
        h.push_back({"X-Origin", "https://www.youtube.com"});
        h.push_back({"Referer", "https://www.youtube.com/"});
    }
    if (!visitorData.empty()) h.push_back({"X-Goog-Visitor-Id", visitorData});

    if (auth && auth->hasAuth()) {
        h.push_back({"Authorization", buildAuthorizationHeader(*auth)});
        h.push_back({"X-Goog-AuthUser", "0"});
        std::string c;
        auto add = [&](const std::string& n, const std::string& v) {
            if (v.empty()) return;
            if (!c.empty()) c += "; ";
            c += n + "=" + v;
        };
        add("SAPISID", auth->SAPISID);
        add("__Secure-1PAPISID", auth->SAPISID_1P);
        add("__Secure-3PAPISID", auth->SAPISID_3P);
        add("SID", auth->SID);
        add("HSID", auth->HSID);
        add("SSID", auth->SSID);
        add("APISID", auth->APISID);
        add("LOGIN_INFO", auth->LOGIN_INFO);
        add("VISITOR_INFO1_LIVE", auth->VISITOR_INFO1_LIVE);
        add("PREF", auth->PREF);
        add("SOCS", auth->SOCS.empty() ? "CAI" : auth->SOCS);
        for (auto& kv : auth->extra) add(kv.first, kv.second);
        h.push_back({"Cookie", c});
    } else {
        h.push_back({"Cookie", "SOCS=CAI"});
    }
    return h;
}

// set when any answer of the current request carried an age gate, read back with ageGateSeen()
static thread_local bool tAgeGate = false;
bool ageGateSeen() { return tAgeGate; }

static bool looksAgeGated(const std::string& j) {
    return j.find("AGE_VERIFICATION_REQUIRED") != std::string::npos ||
           j.find("AGE_CHECK_REQUIRED") != std::string::npos ||
           j.find("confirm your age") != std::string::npos ||
           j.find("age-restricted") != std::string::npos ||
           j.find("inappropriate for some users") != std::string::npos;
}

static bool isVideoUnavailable(const std::string& j) {
    return j.find("\"VIDEO_NOT_FOUND\"") != std::string::npos || j.find("\"REMOVED\"") != std::string::npos;
}

// the player answered for another video (happens on bad IPs / proxies, see NewPipe#8713)
static bool wrongVideo(const std::string& j, const std::string& videoId) {
    auto p = j.find("\"videoDetails\"");
    if (p == std::string::npos) return false;  // nothing to compare, leave it to the stream check
    auto q = j.find("\"videoId\":\"", p);
    if (q == std::string::npos) return false;
    q += 11;
    return j.compare(q, videoId.size(), videoId) != 0;
}

// playabilityStatus based age gate check, the text search above stays as a second net
static bool playabilityAgeGated(const std::string& j) {
    auto p = j.find("\"playabilityStatus\"");
    if (p == std::string::npos) return false;
    auto seg = j.substr(p, 600);
    return seg.find("AGE_CHECK_REQUIRED") != std::string::npos ||
           seg.find("AGE_VERIFICATION_REQUIRED") != std::string::npos ||
           seg.find("desktopLegacyAgeGateReason") != std::string::npos;
}

// visitorData for the clients that refuse to answer without one. Cached for 30 min so sessions stay fresh.
static std::string fetchVisitorData(const ClientProfile& profile, int connectMs, int timeoutMs, const std::string& hl,
                                    const std::string& gl) {
    static std::mutex mu;
    static std::string cached;
    static std::chrono::steady_clock::time_point cachedAt;
    std::lock_guard<std::mutex> l(mu);
    auto now = std::chrono::steady_clock::now();
    if (!cached.empty() && now - cachedAt < std::chrono::minutes(30)) return cached;

    std::string body = buildInnertubeContext(profile, "", "", hl, gl);
    http::Request req;
    req.method = "POST";
    req.url = std::string(profile.useGapis ? INNERTUBE_GAPIS_BASE : INNERTUBE_BASE) + "/visitor_id?prettyPrint=false";
    req.body = body;
    req.headers = buildHeaders(profile, nullptr, "");
    req.connectTimeoutMs = connectMs;
    req.timeoutMs = timeoutMs;
    auto resp = http::perform(req);
    if (!resp.ok()) return cached;
    auto p = resp.body.find("\"visitorData\":\"");
    if (p == std::string::npos) return cached;
    p += 15;
    std::string fresh = resp.body.substr(p, resp.body.find('"', p) - p);
    if (!fresh.empty()) {
        cached = std::move(fresh);
        cachedAt = now;
    }
    return cached;
}

// the streamingData object of an answer, "" if there is none. Brace matching that skips strings
static std::string streamingDataOf(const std::string& j) {
    auto p = j.find("\"streamingData\"");
    if (p == std::string::npos) return {};
    auto b = j.find('{', p);
    if (b == std::string::npos) return {};
    int depth = 0;
    bool inStr = false;
    for (size_t i = b; i < j.size(); ++i) {
        char c = j[i];
        if (inStr) {
            if (c == '\\') ++i;
            else if (c == '"') inStr = false;
            continue;
        }
        if (c == '"') inStr = true;
        else if (c == '{') ++depth;
        else if (c == '}' && --depth == 0) return j.substr(b, i - b + 1);
    }
    return j.substr(b);
}

// streamingData alone is not enough: ANDROID & co often answer with SABR-only data that has no url at all.
// Such an answer must not stop the cascade, the next client gets its turn
static bool hasStreams(const std::string& j) {
    auto sd = streamingDataOf(j);
    if (sd.empty()) return false;
    return sd.find("\"url\":\"http") != std::string::npos || sd.find("\"signatureCipher\"") != std::string::npos ||
           sd.find("\"cipher\"") != std::string::npos || sd.find("\"hlsManifestUrl\"") != std::string::npos;
}

std::string playerRequest(const std::string& videoId, const SpoofConfig& spoof, AuthCookies* auth,
                          const std::string& visitorData, int connectTimeoutMs, int requestTimeoutMs,
                          const std::string& hl, const std::string& gl, std::string* usedClient,
                          bool* usedAuth) {
    std::string lastNote;
    tAgeGate = false;
    if (usedAuth) *usedAuth = false;

    auto tryClient = [&](ClientType t, bool withAuth) -> std::string {
        auto profile = getClientProfile(t);
        // the player PO token only goes to the clients that check it
        const bool wantsPot = !spoof.poToken.empty() && t != ClientType::ANDROID_APP && t != ClientType::IOS &&
                              t != ClientType::IOS_PRODUCER && t != ClientType::ANDROID_VR;
        std::string vd = visitorData;
        if (vd.empty() && profile.needsVisitorData) vd = fetchVisitorData(profile, connectTimeoutMs, requestTimeoutMs, hl, gl);
        std::string body = buildInnertubeContext(profile, vd, wantsPot ? spoof.poToken : std::string{}, hl, gl);
        body.pop_back();  // drop the closing } and add the rest of the request
        body += ",\"videoId\":\"" + videoId + "\"";
        if (profile.useGapis) body += ",\"cpn\":\"" + randomId(16) + "\"";
        body += ",\"contentCheckOk\":true,\"racyCheckOk\":true";
        std::string stsPart;
        if (t == ClientType::TV_DOWNGRADED && !spoof.sts.empty() && spoof.sts != "0")
            stsPart = ",\"signatureTimestamp\":" + spoof.sts;
        body += ",\"playbackContext\":{\"contentPlaybackContext\":{\"html5Preference\":\"HTML5_PREF_WANTS\"" + stsPart + "}}}";

        std::string url = std::string(profile.useGapis ? INNERTUBE_GAPIS_BASE : INNERTUBE_BASE) + "/player";
        url += profile.apiKey.empty() ? "?prettyPrint=false" : "?key=" + profile.apiKey + "&prettyPrint=false";
        if (profile.useGapis) url += "&t=" + randomId(12) + "&id=" + videoId;

        http::Request req;
        req.method = "POST";
        req.url = url;
        req.body = body;
        req.headers = buildHeaders(profile, withAuth ? auth : nullptr, vd);
        req.connectTimeoutMs = connectTimeoutMs;
        req.timeoutMs = requestTimeoutMs;

        auto resp = http::perform(req);
        if (!resp.ok()) {
            lastNote += profile.clientName + ":HTTP" + std::to_string(resp.status) +
                        (resp.error.empty() ? "" : "(" + resp.error + ")") + " ";
            return {};
        }
        if (wrongVideo(resp.body, videoId)) {
            lastNote += profile.clientName + ":wrong-video ";
            return {};
        }
        if (playabilityAgeGated(resp.body) || looksAgeGated(resp.body)) tAgeGate = true;
        if (isVideoUnavailable(resp.body))
            throw Error(ErrorCode::VideoUnavailable, "video " + videoId + " is unavailable");
        if (!hasStreams(resp.body)) {
            lastNote += profile.clientName + ":no-streams ";
            return {};
        }
        if (usedClient) *usedClient = profile.clientName;
        if (usedAuth) *usedAuth = withAuth && auth && auth->hasAuth();
        spoof.usedTvDowngraded = (t == ClientType::TV_DOWNGRADED);
        spoof.usedTvSamsung = (t == ClientType::TV_SAMSUNG);
        return resp.body;
    };

    // the signed in TV client is the one that plays age-restricted videos for an adult account
    std::vector<ClientType> kAuthClients = {ClientType::TVHTML5, ClientType::TV_EMBEDDED, ClientType::WEB_CREATOR,
                                            ClientType::MWEB, ClientType::WEB};
    // the downgraded TV client only works with its sts, so it is only asked when there is one
    if (!spoof.sts.empty()) kAuthClients.insert(kAuthClients.begin(), ClientType::TV_DOWNGRADED);
    if (spoof.authFirst && auth && auth->hasAuth()) {
        for (auto t : kAuthClients) {
            auto r = tryClient(t, true);
            if (!r.empty()) return r;
        }
    }

    if (spoof.forceClient) {
        auto r = tryClient(*spoof.forceClient, auth && auth->hasAuth());
        if (!r.empty()) return r;
        throw Error(ErrorCode::NoStreamsFound, "forced client returned no streams. " + lastNote);
    }
    for (auto t : spoof.clientOrder) {
        auto r = tryClient(t, false);
        if (!r.empty()) return r;
    }
    if (spoof.appendAuthFallback && auth && auth->hasAuth()) {
        for (auto t : kAuthClients) {
            auto r = tryClient(t, true);
            if (!r.empty()) return r;
        }
    }
    throw Error(ErrorCode::AgeRestricted,
                "all clients failed for " + videoId + " (age restricted, login or PO token needed). " + lastNote);
}

} // namespace innertube
} // namespace lazyluno
