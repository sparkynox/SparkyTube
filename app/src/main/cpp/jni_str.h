#pragma once
#include <jni.h>
#include <cstdint>
#include <string>

// NewStringUTF wants "modified" utf-8 and dies on emojis, so go through utf-16. bad bytes become U+FFFD
inline jstring newJString(JNIEnv* env, const std::string& s) {
    std::u16string out;
    out.reserve(s.size());
    size_t i = 0, n = s.size();
    while (i < n) {
        unsigned char c = s[i++];
        uint32_t cp = c;
        int more = 0;
        if (c >= 0xF0 && c <= 0xF4) { cp = c & 0x07; more = 3; }
        else if (c >= 0xE0 && c <= 0xEF) { cp = c & 0x0F; more = 2; }
        else if (c >= 0xC2 && c <= 0xDF) { cp = c & 0x1F; more = 1; }
        else if (c >= 0x80) cp = 0xFFFD;
        for (; more > 0; more--) {
            if (i >= n || (s[i] & 0xC0) != 0x80) { cp = 0xFFFD; break; }
            cp = (cp << 6) | (s[i++] & 0x3F);
        }
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back((char16_t) (0xD800 + (cp >> 10)));
            out.push_back((char16_t) (0xDC00 + (cp & 0x3FF)));
        } else {
            out.push_back((char16_t) cp);
        }
    }
    return env->NewString((const jchar*) out.data(), (jsize) out.size());
}
