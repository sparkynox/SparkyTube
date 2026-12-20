// LazyLuno - cipher.cpp
// signatureCipher + n param. The work is done by jsplayer (the real player js in QuickJS), this file only
// takes the url apart and puts it back together.

#include "lazyluno/error.h"
#include "lazyluno/jsplayer.h"

#include <string>
#include <vector>

namespace lazyluno {
namespace cipher {

namespace {

std::string urlDecode(const std::string& s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if (s[i] == '%' && i + 2 < s.size() && std::isxdigit(static_cast<unsigned char>(s[i + 1])) &&
            std::isxdigit(static_cast<unsigned char>(s[i + 2]))) {
            out += static_cast<char>(std::stoi(s.substr(i + 1, 2), nullptr, 16));
            i += 2;
        } else if (s[i] == '+') {
            out += ' ';
        } else {
            out += s[i];
        }
    }
    return out;
}

std::string urlEncode(const std::string& s) {
    static const char* hex = "0123456789ABCDEF";
    std::string out;
    for (unsigned char c : s) {
        if (std::isalnum(c) || c == '-' || c == '_' || c == '.' || c == '~') {
            out += static_cast<char>(c);
        } else {
            out += '%';
            out += hex[c >> 4];
            out += hex[c & 15];
        }
    }
    return out;
}

} // namespace

void collect(const std::string& in, std::vector<std::string>& sigs, std::vector<std::string>& ns) {
    std::string url = in;
    if (in.compare(0, 4, "http") != 0) {
        size_t i = 0;
        while (i < in.size()) {
            size_t amp = in.find('&', i);
            if (amp == std::string::npos) amp = in.size();
            std::string part = in.substr(i, amp - i);
            if (part.compare(0, 2, "s=") == 0) sigs.push_back(urlDecode(part.substr(2)));
            else if (part.compare(0, 4, "url=") == 0) url = urlDecode(part.substr(4));
            i = amp + 1;
        }
    }
    size_t q = url.find('?');
    if (q == std::string::npos) return;
    for (size_t i = q; i < url.size(); ++i) {
        if ((url[i] == '?' || url[i] == '&') && url.compare(i + 1, 2, "n=") == 0) {
            size_t end = url.find('&', i + 1);
            if (end == std::string::npos) end = url.size();
            ns.push_back(urlDecode(url.substr(i + 3, end - i - 3)));
            break;
        }
    }
}

std::string solveThrottle(const std::string& url, const std::string& js, std::string* note) {
    // n is a query param of the googlevideo url, find it without touching the rest
    size_t q = url.find('?');
    if (q == std::string::npos) return url;
    size_t pos = std::string::npos;
    for (size_t i = q; i < url.size(); ++i) {
        if ((url[i] == '?' || url[i] == '&') && url.compare(i + 1, 2, "n=") == 0) { pos = i + 1; break; }
    }
    if (pos == std::string::npos) return url;
    size_t end = url.find('&', pos);
    if (end == std::string::npos) end = url.size();
    std::string n = urlDecode(url.substr(pos + 2, end - pos - 2));
    if (n.empty()) return url;

    auto r = jsplayer::solveN(js, n);
    if (!r.ok) {
        if (note) *note += "n:" + r.err.substr(0, 120) + " ";
        return url;
    }
    return url.substr(0, pos + 2) + urlEncode(r.value) + url.substr(end);
}

std::string decipher(const std::string& signatureCipher, const std::string& playerJs) {
    // a plain url may come here too (only the n param is left to do)
    if (signatureCipher.compare(0, 4, "http") == 0) return solveThrottle(signatureCipher, playerJs);

    std::string scrambled, sigParam = "sig", streamUrl;
    size_t i = 0;
    while (i < signatureCipher.size()) {
        size_t amp = signatureCipher.find('&', i);
        if (amp == std::string::npos) amp = signatureCipher.size();
        std::string part = signatureCipher.substr(i, amp - i);
        size_t eq = part.find('=');
        if (eq != std::string::npos) {
            std::string key = part.substr(0, eq), val = urlDecode(part.substr(eq + 1));
            if (key == "s") scrambled = val;
            else if (key == "sp" && !val.empty()) sigParam = val;
            else if (key == "url") streamUrl = val;
        }
        i = amp + 1;
    }

    if (streamUrl.empty()) throw Error(ErrorCode::SignatureCipherFailed, "no url in signatureCipher");
    if (!scrambled.empty()) {
        auto r = jsplayer::decipherSig(playerJs, scrambled);
        if (!r.ok) throw Error(ErrorCode::SignatureCipherFailed, "sig solver: " + r.err.substr(0, 200));
        streamUrl += (streamUrl.find('?') != std::string::npos ? "&" : "?") + sigParam + "=" + urlEncode(r.value);
    }
    return solveThrottle(streamUrl, playerJs);
}

} // namespace cipher
} // namespace lazyluno
