// LazyLuno - jsplayer.cpp
// The whole player js goes into QuickJS once, then the sig and n functions are called by name.
// Same idea as NewPipeExtractor (YoutubeSignatureUtils / YoutubeThrottlingParameterUtils).

#include "lazyluno/jsplayer.h"

#include <pthread.h>

#include <chrono>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <regex>
#include <string>

extern "C" {
#include "quickjs/quickjs.h"
}

namespace lazyluno {
namespace jsplayer {

namespace {

// ---- finding the function names ---------------------------------------------------------------

bool isWord(char c) { return std::isalnum(static_cast<unsigned char>(c)) || c == '_'; }

// the url-ish function that holds set("alr","yes"), the n param is solved by it
std::string findNFunction(const std::string& js) {
    static const std::string needle = "set(\"alr\",\"yes\");";
    size_t from = 0;
    while (true) {
        size_t pos = js.find(needle, from);
        if (pos == std::string::npos) return {};
        from = pos + needle.size();
        size_t after = pos + needle.size();
        // ;X&&
        if (after + 2 >= js.size() || !isWord(js[after]) || js[after + 1] != '&' || js[after + 2] != '&') continue;

        size_t lineStart = js.rfind('\n', pos);
        lineStart = (lineStart == std::string::npos) ? 0 : lineStart + 1;
        if (pos - lineStart > 20000) lineStart = pos - 20000;

        // earliest NAME=function( on that line, followed by ){ before the set(
        size_t p = lineStart;
        while (true) {
            size_t f = js.find("=function(", p);
            if (f == std::string::npos || f >= pos) break;
            size_t close = js.find("){", f);
            if (close != std::string::npos && close < pos) {
                size_t b = f;
                while (b > lineStart && isWord(js[b - 1])) --b;
                if (b < f) return js.substr(b, f - b);
            }
            p = f + 1;
        }
    }
}

struct SigFn {
    std::string name;
    std::string params;  // like "7," when the function takes a leading number
};

SigFn findSigFunction(const std::string& js) {
    static const std::regex p2(R"(\b[a-zA-Z0-9_$]+&&\([a-zA-Z0-9_$]+=([a-zA-Z0-9_$]{2,})\((\d+,)decodeURIComponent\([a-zA-Z0-9_$]+\)\))");
    static const std::regex p3(R"(\b[a-zA-Z0-9_$]+&&\([a-zA-Z0-9_$]+=([a-zA-Z0-9_$]{2,})\(decodeURIComponent\([a-zA-Z0-9_$]+\)\))");
    static const std::regex p4(R"(\bm=([a-zA-Z0-9$]{2,})\(decodeURIComponent\(h\.s\)\))");
    static const std::regex p5(R"(\bc&&\(c=([a-zA-Z0-9$]{2,})\(decodeURIComponent\(c\)\))");
    static const std::regex p6(R"((?:\b|[^a-zA-Z0-9$])([a-zA-Z0-9$]{2,})\s*=\s*function\(\s*a\s*\)\s*\{\s*a\s*=\s*a\.split\(\s*""\s*\))");
    static const std::regex p7(R"(([\w$]+)\s*=\s*function\((\w+)\)\{\s*\2=\s*\2\.split\(""\)\s*;)");

    auto window = [&](size_t pos, size_t before, size_t len) {
        size_t s = pos > before ? pos - before : 0;
        return js.substr(s, len);
    };

    // the regexes run on a small window around an anchor, not on the 2 MB file
    size_t from = 0;
    for (int n = 0; n < 40; ++n) {
        size_t pos = js.find("decodeURIComponent(", from);
        if (pos == std::string::npos) break;
        from = pos + 1;
        std::string w = window(pos, 120, 220);
        std::smatch m;
        if (std::regex_search(w, m, p2)) return {m[1].str(), m[2].str()};
        if (std::regex_search(w, m, p3)) return {m[1].str(), ""};
        if (std::regex_search(w, m, p4)) return {m[1].str(), ""};
        if (std::regex_search(w, m, p5)) return {m[1].str(), ""};
    }
    from = 0;
    for (int n = 0; n < 40; ++n) {
        size_t pos = js.find(".split(\"\")", from);
        if (pos == std::string::npos) break;
        from = pos + 1;
        std::string w = window(pos, 100, 160);
        std::smatch m;
        if (std::regex_search(w, m, p6)) return {m[1].str(), ""};
        if (std::regex_search(w, m, p7)) return {m[1].str(), ""};
    }
    return {};
}

// ---- QuickJS engine ----------------------------------------------------------------------------

const char* kShim = R"JS(
var g = {};
if (typeof globalThis.XMLHttpRequest === "undefined") { globalThis.XMLHttpRequest = { prototype: {} }; }
if (typeof globalThis.location === "undefined") {
  globalThis.location = { hash: "", host: "www.youtube.com", hostname: "www.youtube.com",
    href: "https://www.youtube.com/", origin: "https://www.youtube.com", password: "", pathname: "/",
    port: "", protocol: "https:", search: "", username: "" };
}
if (typeof globalThis.document === "undefined") { globalThis.document = Object.create(null); }
if (typeof globalThis.navigator === "undefined") { globalThis.navigator = Object.create(null); }
if (typeof globalThis.self === "undefined") { globalThis.self = globalThis; }
if (typeof globalThis.window === "undefined") { globalThis.window = globalThis; }
)JS";

double nowMs() {
    using namespace std::chrono;
    return duration_cast<duration<double, std::milli>>(steady_clock::now().time_since_epoch()).count();
}

struct Engine {
    JSRuntime* rt = nullptr;
    JSContext* ctx = nullptr;
    double deadline = 0;
    std::string evalErr;
    std::string sigName, nName;

    static int interrupt(JSContext*, void* opaque) {
        return nowMs() > static_cast<Engine*>(opaque)->deadline ? 1 : 0;
    }

    std::string errText() {
        JSValue ex = JS_GetException(ctx);
        std::string r;
        const char* s = JS_ToCString(ctx, ex);
        if (s) { r = s; JS_FreeCString(ctx, s); }
        JSValue st = JS_GetPropertyStr(ctx, ex, "stack");
        if (!JS_IsUndefined(st)) {
            const char* ss = JS_ToCString(ctx, st);
            if (ss) { r += " @ "; r += std::string(ss).substr(0, 160); JS_FreeCString(ctx, ss); }
        }
        JS_FreeValue(ctx, st);
        JS_FreeValue(ctx, ex);
        return r;
    }

    bool eval(const std::string& code, const char* name, std::string& err) {
        JSValue v = JS_Eval(ctx, code.c_str(), code.size(), name, JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(v)) { err = errText(); return false; }
        JS_FreeValue(ctx, v);
        return true;
    }

    bool init(const std::string& js) {
        rt = JS_NewRuntime();
        if (!rt) return false;
        JS_SetMemoryLimit(rt, 256u * 1024 * 1024);
        JS_SetMaxStackSize(rt, 6u * 1024 * 1024);
        JS_SetInterruptHandler(rt, &Engine::interrupt, this);
        ctx = JS_NewContext(rt);
        if (!ctx) return false;

        SigFn sf = findSigFunction(js);
        sigName = sf.name;
        std::string sigParams = sf.params;
        nName = findNFunction(js);

        std::string wrappers;
        if (!sigName.empty())
            wrappers += "globalThis.__lz_sig=function(a){return " + sigName + "(" + sigParams + "a);};\n";
        if (!nName.empty())
            wrappers +=
                "globalThis.__lz_n=function(n){const url=" + nName + "(\"https://www.youtube.com/\",\"s\",undefined);"
                "url.set(\"n\",n);const proto=Object.getPrototypeOf(url);"
                "const keys=Object.keys(proto).concat(Object.getOwnPropertyNames(proto));"
                "for(let i=0;i<keys.length;i++){const key=keys[i];"
                "if(![\"constructor\",\"set\",\"get\",\"clone\"].includes(key)){url[key]();break;}}"
                "return url.get(\"n\");};\n";

        static const std::string head = "var _yt_player={};(function(g){var window=this;";
        static const std::string tail = "})(_yt_player);";

        std::string err;
        deadline = nowMs() + 15000;
        eval(kShim, "shim", err);

        std::string player = js;
        size_t h = player.find(head);
        size_t t = player.rfind(tail);
        if (h != std::string::npos && t != std::string::npos && t > h) {
            // wrapper stripped off, the player's top level declarations become globals
            player = player.substr(0, t) + player.substr(t + tail.size());
            player.erase(h, head.size());
            if (!eval(player, "player", err)) evalErr = err;
            err.clear();
            eval(wrappers, "wrappers", err);
        } else if (t != std::string::npos) {
            // other wrapper shape: put the wrappers inside the closure, right before it ends
            player.insert(t, wrappers);
            if (!eval(player, "player", err)) evalErr = err;
        } else {
            if (!eval(player, "player", err)) evalErr = err;
            err.clear();
            eval(wrappers, "wrappers", err);
        }
        return true;
    }

    Result call(const char* fn, const std::string& arg) {
        Result r;
        deadline = nowMs() + 8000;
        JSValue global = JS_GetGlobalObject(ctx);
        JSValue f = JS_GetPropertyStr(ctx, global, fn);
        if (!JS_IsFunction(ctx, f)) {
            r.err = std::string(fn) + " missing" + (evalErr.empty() ? "" : " (player eval: " + evalErr + ")");
            JS_FreeValue(ctx, f);
            JS_FreeValue(ctx, global);
            return r;
        }
        JSValue a = JS_NewStringLen(ctx, arg.c_str(), arg.size());
        JSValue res = JS_Call(ctx, f, global, 1, &a);
        JS_FreeValue(ctx, a);
        if (JS_IsException(res)) {
            r.err = errText();
        } else {
            const char* s = JS_ToCString(ctx, res);
            if (s) { r.value = s; JS_FreeCString(ctx, s); r.ok = !r.value.empty(); }
            if (!r.ok) r.err = "empty result";
        }
        JS_FreeValue(ctx, res);
        JS_FreeValue(ctx, f);
        JS_FreeValue(ctx, global);
        return r;
    }

    ~Engine() {
        if (ctx) JS_FreeContext(ctx);
        if (rt) JS_FreeRuntime(rt);
    }
};

// ---- cache + big stack thread ------------------------------------------------------------------

std::mutex gMu;
std::map<std::string, std::shared_ptr<Engine>> gEngines;  // by player key, at most 2 kept
std::map<std::string, std::string> gN;                     // solved n values

std::string keyOf(const std::string& js) {
    return std::to_string(js.size()) + ":" + std::to_string(std::hash<std::string>{}(js));
}

// the parser of a 2 MB script is deep recursion, a normal thread stack is too small for it
void runBig(const std::function<void()>& fn) {
    struct Box { const std::function<void()>* f; };
    Box box{&fn};
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 12u * 1024 * 1024);
    pthread_t th;
    auto entry = [](void* p) -> void* {
        (*static_cast<Box*>(p)->f)();
        return nullptr;
    };
    if (pthread_create(&th, &attr, entry, &box) == 0) {
        pthread_join(th, nullptr);
    } else {
        fn();
    }
    pthread_attr_destroy(&attr);
}

Result runOn(const std::string& js, const char* fn, const std::string& arg) {
    std::lock_guard<std::mutex> l(gMu);
    Result out;
    runBig([&] {
        std::string key = keyOf(js);
        auto it = gEngines.find(key);
        if (it == gEngines.end()) {
            if (gEngines.size() >= 2) gEngines.clear();
            auto e = std::make_shared<Engine>();
            if (!e->init(js)) { out.err = "quickjs init failed"; return; }
            it = gEngines.emplace(key, e).first;
        }
        JS_UpdateStackTop(it->second->rt);
        out = it->second->call(fn, arg);
    });
    return out;
}

} // namespace

std::string signatureTimestamp(const std::string& js) {
    static const std::string k = "signatureTimestamp";
    size_t from = 0;
    while (true) {
        size_t p = js.find(k, from);
        if (p == std::string::npos) return "0";
        from = p + k.size();
        size_t q = from;
        if (q >= js.size() || (js[q] != '=' && js[q] != ':')) continue;
        ++q;
        size_t e = q;
        while (e < js.size() && std::isdigit(static_cast<unsigned char>(js[e]))) ++e;
        if (e > q) return js.substr(q, e - q);
    }
}

Result decipherSig(const std::string& js, const std::string& s) { return runOn(js, "__lz_sig", s); }

Result solveN(const std::string& js, const std::string& n) {
    std::string ck = keyOf(js) + "|" + n;
    {
        std::lock_guard<std::mutex> l(gMu);
        auto it = gN.find(ck);
        if (it != gN.end()) { Result r; r.ok = true; r.value = it->second; return r; }
    }
    Result r = runOn(js, "__lz_n", n);
    // a solver that failed inside the player hands back its own error marker
    if (r.ok && (r.value.rfind("enhanced_except_", 0) == 0 || r.value == n)) {
        r.ok = false;
        r.err = "n solver returned " + r.value.substr(0, 40);
    }
    if (r.ok) {
        std::lock_guard<std::mutex> l(gMu);
        if (gN.size() > 500) gN.clear();
        gN[ck] = r.value;
    }
    return r;
}

} // namespace jsplayer
} // namespace lazyluno
