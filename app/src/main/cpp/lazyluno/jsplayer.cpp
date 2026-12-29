// LazyLuno - jsplayer.cpp
// The player js is turned into a small solver once (ejs, meriyah + astring inside QuickJS), after that
// every n / sig challenge only runs that small script.

#include "lazyluno/jsplayer.h"

#include <dirent.h>
#include <pthread.h>
#include <unistd.h>

#include <chrono>
#include <cstdio>
#include <fstream>
#include <functional>
#include <map>
#include <mutex>
#include <sstream>
#include <string>

#include <nlohmann/json.hpp>

extern "C" {
#include "quickjs/quickjs.h"
}

extern const char kEjsLib[];
extern const char kEjsCore[];

namespace lazyluno {
namespace jsplayer {

namespace {

double nowMs() {
    using namespace std::chrono;
    return duration_cast<duration<double, std::milli>>(steady_clock::now().time_since_epoch()).count();
}

struct Run {
    JSRuntime* rt = nullptr;
    JSContext* ctx = nullptr;
    double deadline = 0;

    static int interrupt(JSContext*, void* opaque) { return nowMs() > static_cast<Run*>(opaque)->deadline ? 1 : 0; }

    Run(size_t memMb, int timeoutMs) {
        rt = JS_NewRuntime();
        if (!rt) return;
        JS_SetMemoryLimit(rt, memMb * 1024 * 1024);
        JS_SetMaxStackSize(rt, 8u * 1024 * 1024);
        deadline = nowMs() + timeoutMs;
        ctx = JS_NewContext(rt);
        if (ctx) JS_SetInterruptHandler(rt, &Run::interrupt, this);
    }
    ~Run() {
        if (ctx) JS_FreeContext(ctx);
        if (rt) JS_FreeRuntime(rt);
    }

    std::string errText() {
        JSValue ex = JS_GetException(ctx);
        std::string r;
        const char* s = JS_ToCString(ctx, ex);
        if (s) { r = s; JS_FreeCString(ctx, s); }
        if (r.find("out of memory") != std::string::npos || r.empty()) r = r.empty() ? "unknown js error" : r;
        JS_FreeValue(ctx, ex);
        return r.substr(0, 300);
    }

    // evaluates code, returns the last value as a string
    bool eval(const std::string& code, std::string& out, std::string& err) {
        if (!ctx) { err = "quickjs init failed"; return false; }
        JSValue v = JS_Eval(ctx, code.c_str(), code.size(), "ejs", JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(v)) { err = errText(); return false; }
        const char* s = JS_ToCString(ctx, v);
        if (s) { out = s; JS_FreeCString(ctx, s); }
        JS_FreeValue(ctx, v);
        return true;
    }
};

// the parse of a 2 MB script is deep recursion, a normal thread stack is too small for it
void runBig(const std::function<void()>& fn) {
    struct Box { const std::function<void()>* f; };
    Box box{&fn};
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 16u * 1024 * 1024);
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

// the ejs entry, same script yt-dlp feeds to its quickjs runner
std::string script(const std::string& data, const std::string& ejsLib, const std::string& ejsCore) {
    std::string s;
    s.reserve(data.size() + ejsLib.size() + ejsCore.size() + 256);
    s += ejsLib;
    s += "\nfunction require(name){const result=(lib?.lib??lib)[name];if(!result){throw `Missing library: ${name}`;}return result;}\n"
         "if(typeof structuredClone!==\"function\"){function structuredClone(x){return JSON.parse(JSON.stringify(x));}}\n";
    s += ejsCore;
    s += "\n;JSON.stringify(jsc.default(";
    s += data;
    s += "));";
    return s;
}

std::string dumpJson(const nlohmann::json& j) {
    return j.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace);
}

// ---- state --------------------------------------------------------------------------------------

std::mutex gMu;
std::string gCacheDir;
bool gCacheDirTried = false;
std::string gEjsLibOverride;
std::string gEjsCoreOverride;
std::map<std::string, std::string> gPre;                    // player key -> preprocessed solver script
std::map<std::string, std::string> gSolved;                 // key|type|challenge -> value
std::map<std::string, std::string> gErr;                    // key|type|challenge -> why not
std::map<std::string, std::pair<double, std::string>> gFailed;  // key -> (when, error) of a failed preprocess

std::string keyOf(const std::string& js) {
    return std::to_string(js.size()) + "_" + std::to_string(std::hash<std::string>{}(js));
}

std::string findCacheDir() {
    if (!gCacheDir.empty() || gCacheDirTried) return gCacheDir;
    gCacheDirTried = true;
    // the app's own cache dir, from the package name in /proc/self/cmdline
    std::ifstream f("/proc/self/cmdline", std::ios::binary);
    std::string name;
    std::getline(f, name, '\0');
    auto colon = name.find(':');
    if (colon != std::string::npos) name = name.substr(0, colon);
    if (name.find('.') == std::string::npos) return gCacheDir;
    std::string dir = "/data/data/" + name + "/cache";
    if (access(dir.c_str(), W_OK) == 0) gCacheDir = dir;
    return gCacheDir;
}

std::string diskFile(const std::string& key) {
    std::string d = findCacheDir();
    return d.empty() ? std::string() : d + "/lz_pre_" + key + ".js";
}

std::string loadDisk(const std::string& key) {
    std::string path = diskFile(key);
    if (path.empty()) return {};
    std::ifstream f(path, std::ios::binary);
    if (!f) return {};
    std::stringstream ss;
    ss << f.rdbuf();
    return ss.str();
}

void saveDisk(const std::string& key, const std::string& code) {
    std::string path = diskFile(key);
    if (path.empty()) return;
    // only the newest player is worth keeping
    if (DIR* d = opendir(gCacheDir.c_str())) {
        while (dirent* e = readdir(d)) {
            std::string n = e->d_name;
            if (n.rfind("lz_pre_", 0) == 0 && n != "lz_pre_" + key + ".js") unlink((gCacheDir + "/" + n).c_str());
        }
        closedir(d);
    }
    std::string tmp = path + ".tmp";
    {
        std::ofstream o(tmp, std::ios::binary | std::ios::trunc);
        o << code;
    }
    rename(tmp.c_str(), path.c_str());
}

// one pass: preprocess the player when needed, solve the open challenges, cache everything
void ensure(const std::string& js, const std::vector<std::string>& sigs, const std::vector<std::string>& ns) {
    std::lock_guard<std::mutex> l(gMu);
    std::string key = keyOf(js);

    std::vector<std::string> needSig, needN;
    for (auto& s : sigs) if (!gSolved.count(key + "|sig|" + s) && !gErr.count(key + "|sig|" + s)) needSig.push_back(s);
    for (auto& n : ns) if (!gSolved.count(key + "|n|" + n) && !gErr.count(key + "|n|" + n)) needN.push_back(n);
    if (needSig.empty() && needN.empty()) return;

    auto failed = gFailed.find(key);
    if (failed != gFailed.end() && nowMs() - failed->second.first < 120000) return;  // tried a moment ago

    std::string pre;
    auto it = gPre.find(key);
    if (it != gPre.end()) pre = it->second;
    if (pre.empty()) pre = loadDisk(key);

    nlohmann::json data;
    data["requests"] = nlohmann::json::array(
        {{{"type", "n"}, {"challenges", needN}}, {{"type", "sig"}, {"challenges", needSig}}});
    const bool fromPlayer = pre.empty();
    if (fromPlayer) {
        data["type"] = "player";
        data["player"] = js;
        data["output_preprocessed"] = true;
    } else {
        data["type"] = "preprocessed";
        data["preprocessed_player"] = pre;
    }

    const std::string libRef = gEjsLibOverride.empty() ? std::string(kEjsLib) : gEjsLibOverride;
    const std::string coreRef = gEjsCoreOverride.empty() ? std::string(kEjsCore) : gEjsCoreOverride;
    std::string out, err;
    bool ok = false;
    runBig([&] {
        Run run(fromPlayer ? 640 : 160, fromPlayer ? 120000 : 30000);
        ok = run.eval(script(dumpJson(data), libRef, coreRef), out, err);
    });

    auto fail = [&](const std::string& why) {
        if (fromPlayer) gFailed[key] = {nowMs(), why};
        for (auto& s : needSig) gErr[key + "|sig|" + s] = why;
        for (auto& n : needN) gErr[key + "|n|" + n] = why;
    };

    if (!ok) { fail(err); return; }
    auto j = nlohmann::json::parse(out, nullptr, false);
    if (j.is_discarded() || !j.contains("responses")) { fail("bad solver output"); return; }

    if (fromPlayer && j.contains("preprocessed_player") && j["preprocessed_player"].is_string()) {
        pre = j["preprocessed_player"].get<std::string>();
        if (gPre.size() >= 2) gPre.clear();
        gPre[key] = pre;
        saveDisk(key, pre);
    }

    auto take = [&](size_t idx, const char* type, const std::vector<std::string>& wanted) {
        if (idx >= j["responses"].size()) return;
        auto& r = j["responses"][idx];
        if (wanted.empty()) return;
        if (r.value("type", "") != "result") {
            std::string why = r.value("error", std::string("solver error")).substr(0, 300);
            for (auto& w : wanted) gErr[key + "|" + type + "|" + w] = why;
            return;
        }
        for (auto& w : wanted) {
            if (r["data"].contains(w) && r["data"][w].is_string())
                gSolved[key + "|" + type + "|" + w] = r["data"][w].get<std::string>();
            else
                gErr[key + "|" + type + "|" + w] = "no value for challenge";
        }
    };
    if (gSolved.size() > 800) gSolved.clear();
    take(0, "n", needN);
    take(1, "sig", needSig);
}

Result lookup(const std::string& js, const char* type, const std::string& challenge) {
    std::lock_guard<std::mutex> l(gMu);
    Result r;
    std::string k = keyOf(js) + "|" + type + "|" + challenge;
    auto s = gSolved.find(k);
    if (s != gSolved.end() && !s->second.empty()) {
        r.ok = true;
        r.value = s->second;
        return r;
    }
    auto e = gErr.find(k);
    r.err = e != gErr.end() ? e->second : "not solved";
    return r;
}

} // namespace

void setCacheDir(const std::string& dir) {
    std::lock_guard<std::mutex> l(gMu);
    gCacheDir = dir;
}

std::string getCacheDir() {
    std::lock_guard<std::mutex> l(gMu);
    return findCacheDir();
}

void setEjsOverride(const std::string& libPath, const std::string& corePath) {
    auto readFile = [](const std::string& p) -> std::string {
        if (p.empty()) return {};
        std::ifstream f(p, std::ios::binary);
        if (!f) return {};
        std::stringstream ss;
        ss << f.rdbuf();
        return ss.str();
    };
    std::string lib = readFile(libPath);
    std::string core = readFile(corePath);
    std::lock_guard<std::mutex> l(gMu);
    if (lib.size() > 100 && core.size() > 100) {
        gEjsLibOverride = std::move(lib);
        gEjsCoreOverride = std::move(core);
        // Reset cached solutions so updated solver takes effect cleanly.
        gSolved.clear();
        gErr.clear();
        gFailed.clear();
    } else if (libPath.empty() && corePath.empty()) {
        gEjsLibOverride.clear();
        gEjsCoreOverride.clear();
    }
}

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

void warm(const std::string& js, const std::vector<std::string>& sigs, const std::vector<std::string>& ns) {
    ensure(js, sigs, ns);
}

Result decipherSig(const std::string& js, const std::string& s) {
    ensure(js, {s}, {});
    return lookup(js, "sig", s);
}

Result solveN(const std::string& js, const std::string& n) {
    ensure(js, {}, {n});
    Result r = lookup(js, "n", n);
    // a solver that failed inside the player hands back its own error marker
    if (r.ok && (r.value.rfind("enhanced_except_", 0) == 0 || r.value == n)) {
        r.err = "n solver returned " + r.value.substr(0, 40);
        r.ok = false;
    }
    return r;
}

} // namespace jsplayer
} // namespace lazyluno
