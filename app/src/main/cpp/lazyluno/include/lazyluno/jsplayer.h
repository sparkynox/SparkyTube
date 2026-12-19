#pragma once
// LazyLuno - jsplayer.h
// Runs the functions of YouTube's player js (signature, n param) in QuickJS.

#include <string>

namespace lazyluno {
namespace jsplayer {

struct Result {
    bool ok = false;
    std::string value;
    std::string err;
};

// 0 when the player has none
std::string signatureTimestamp(const std::string& playerJs);

Result decipherSig(const std::string& playerJs, const std::string& s);
Result solveN(const std::string& playerJs, const std::string& n);

} // namespace jsplayer

namespace cipher {
// adds sig/n fixes to a plain url or a signatureCipher string, throws on failure of the signature
std::string decipher(const std::string& signatureCipher, const std::string& playerJs);
// only the n param of a plain url. Returns the url unchanged when there is no n or it can't be solved
std::string solveThrottle(const std::string& url, const std::string& playerJs, std::string* note = nullptr);
} // namespace cipher

} // namespace lazyluno
