#pragma once
// LazyLuno - jsplayer.h
// sig and n param of YouTube's player js, solved by the yt-dlp ejs solver running in QuickJS.

#include <string>
#include <vector>

namespace lazyluno {
namespace jsplayer {

struct Result {
    bool ok = false;
    std::string value;
    std::string err;
};

// 0 when the player has none
std::string signatureTimestamp(const std::string& playerJs);

// where the processed player is kept between app starts (optional, found by itself on Android)
void setCacheDir(const std::string& dir);
std::string getCacheDir();

// Optional verified remote EJS solver scripts (empty paths revert to compiled-in kEjsLib/kEjsCore).
void setEjsOverride(const std::string& libPath, const std::string& corePath);

// solve many at once, one pass over the player instead of one per stream
void warm(const std::string& playerJs, const std::vector<std::string>& sigs, const std::vector<std::string>& ns);

Result decipherSig(const std::string& playerJs, const std::string& s);
Result solveN(const std::string& playerJs, const std::string& n);

} // namespace jsplayer

namespace cipher {
// adds sig/n fixes to a plain url or a signatureCipher string, throws on failure of the signature
std::string decipher(const std::string& signatureCipher, const std::string& playerJs);
// only the n param of a plain url. Returns the url unchanged when there is no n or it can't be solved
std::string solveThrottle(const std::string& url, const std::string& playerJs, std::string* note = nullptr);
// the sig/n values a stream url needs, for jsplayer::warm
void collect(const std::string& urlOrCipher, std::vector<std::string>& sigs, std::vector<std::string>& ns);
} // namespace cipher

} // namespace lazyluno
