// LazyLuno - embedded.cpp

#include "lazyluno/embedded.h"

#include "lazyluno/http.h"
#include "lazyluno/jsplayer.h"

#include <nlohmann/json.hpp>

namespace lazyluno {
namespace embedded {

namespace {

const char* kUa =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 "
    "Safari/605.1.15,gzip(gfe)";
const char* kEmbedUrl = "https://www.reddit.com/";  // any non-youtube url works
const char* kVersion = "2.20260805.01.00";

// "key":"value" -> value (first hit), \/ and \u0026 undone
std::string grab(const std::string& page, const std::string& key) {
    std::string k = "\"" + key + "\":\"";
    size_t p = page.find(k);
    if (p == std::string::npos) return {};
    p += k.size();
    std::string out;
    for (size_t i = p; i < page.size() && page[i] != '"'; ++i) {
        if (page[i] == '\\' && i + 1 < page.size()) {
            char n = page[i + 1];
            if (n == '/') { out += '/'; ++i; continue; }
            if (n == 'u' && page.compare(i + 2, 4, "0026") == 0) { out += '&'; i += 5; continue; }
        }
        out += page[i];
    }
    return out;
}

bool playable(const nlohmann::json& j) {
    if (!j.contains("streamingData")) return false;
    auto& sd = j["streamingData"];
    return sd.contains("adaptiveFormats") || sd.contains("formats") || sd.contains("hlsManifestUrl");
}

} // namespace

std::string fetchPlayer(const std::string& videoId, const std::string& hl, const std::string& gl, int connectMs,
                        int timeoutMs, const std::string& poToken,
                        const std::function<std::string(const std::string&)>& getJs, std::string* note) {
    auto say = [&](const std::string& s) { if (note) *note += s + " "; };

    // the embed page has the visitorData, the encryptedHostFlags and the player url
    http::Request page;
    page.url = "https://www.youtube.com/embed/" + videoId + "?html5=1";
    page.headers = {{"User-Agent", kUa}, {"Referer", kEmbedUrl}, {"Cookie", "SOCS=CAI"}};
    page.connectTimeoutMs = connectMs;
    page.timeoutMs = timeoutMs;
    auto pr = http::perform(page);
    if (!pr.ok()) pr = http::perform(page);  // one retry, mobile data drops now and then
    if (!pr.ok()) { say("embed-page:HTTP" + std::to_string(pr.status)); return {}; }

    std::string visitor = grab(pr.body, "visitorData");
    std::string hostFlags = grab(pr.body, "encryptedHostFlags");
    std::string jsPath = grab(pr.body, "jsUrl");
    if (jsPath.empty()) jsPath = grab(pr.body, "PLAYER_JS_URL");
    std::string jsUrl;
    if (!jsPath.empty()) jsUrl = jsPath.compare(0, 4, "http") == 0 ? jsPath : "https://www.youtube.com" + jsPath;

    std::string sts;
    if (getJs) {
        try {
            std::string js = getJs(jsUrl);
            if (!js.empty()) sts = jsplayer::signatureTimestamp(js);
        } catch (const std::exception& e) {
            say(std::string("player-js:") + e.what() + " [" + jsPath.substr(0, 70) + "]");
        }
    }

    nlohmann::json body;
    auto& c = body["context"]["client"];
    c["clientName"] = "WEB_EMBEDDED_PLAYER";
    c["clientVersion"] = kVersion;
    c["hl"] = hl;
    c["gl"] = gl;
    c["userAgent"] = kUa;
    if (!visitor.empty()) c["visitorData"] = visitor;
    body["context"]["thirdParty"]["embedUrl"] = kEmbedUrl;
    body["videoId"] = videoId;
    body["contentCheckOk"] = true;
    body["racyCheckOk"] = true;
    auto& cpc = body["playbackContext"]["contentPlaybackContext"];
    cpc["html5Preference"] = "HTML5_PREF_WANTS";
    if (!sts.empty() && sts != "0") cpc["signatureTimestamp"] = std::strtol(sts.c_str(), nullptr, 10);
    if (!hostFlags.empty()) cpc["encryptedHostFlags"] = hostFlags;
    (void)poToken;  // the GVS token is for googlevideo urls only, sending it here breaks the player request

    http::Request req;
    req.method = "POST";
    req.url = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    req.body = body.dump();
    req.headers = {{"Content-Type", "application/json"},
                   {"User-Agent", kUa},
                   {"X-YouTube-Client-Name", "56"},
                   {"X-YouTube-Client-Version", kVersion},
                   {"Origin", "https://www.youtube.com"},
                   {"Referer", kEmbedUrl},
                   {"Cookie", "SOCS=CAI"}};
    if (!visitor.empty()) req.headers.push_back({"X-Goog-Visitor-Id", visitor});
    req.connectTimeoutMs = connectMs;
    req.timeoutMs = timeoutMs;
    auto resp = http::perform(req);
    if (!resp.ok()) { say("embedded:HTTP" + std::to_string(resp.status)); return {}; }

    auto j = nlohmann::json::parse(resp.body, nullptr, false);
    if (j.is_discarded()) { say("embedded:bad-json"); return {}; }
    std::string status = j.value("/playabilityStatus/status"_json_pointer, std::string());
    if (!playable(j)) {
        std::string reason = j.value("/playabilityStatus/reason"_json_pointer, std::string());
        say("embedded:" + status + (reason.empty() ? "" : "(" + reason.substr(0, 80) + ")"));
        return {};
    }
    return resp.body;
}

} // namespace embedded
} // namespace lazyluno
