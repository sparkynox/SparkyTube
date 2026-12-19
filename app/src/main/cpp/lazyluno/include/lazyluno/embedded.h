#pragma once
// LazyLuno - embedded.h
// WEB_EMBEDDED_PLAYER, the age gate bypass for videos that allow embedding (same route as yt-dlp's web_embedded)

#include <functional>
#include <string>

namespace lazyluno {
namespace embedded {

// returns the /player answer json, "" when nothing playable came back. getJs(url) gives the player js text
// (url empty = the default one), the same js is used for the signatureTimestamp and later for sig/n
std::string fetchPlayer(const std::string& videoId, const std::string& hl, const std::string& gl, int connectMs,
                        int timeoutMs, const std::string& poToken,
                        const std::function<std::string(const std::string&)>& getJs, std::string* note);

} // namespace embedded
} // namespace lazyluno
