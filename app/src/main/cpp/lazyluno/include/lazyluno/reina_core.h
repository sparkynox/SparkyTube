#pragma once
// Reina Core v1.0.0 — lightweight QuickJS-based browser JS runtime for SparkyTube.
// Worker runtime name: Reina Engine v1.0.0.

#include <cstddef>
#include <cstdint>
#include <string>

namespace reina {

static constexpr const char* kCoreVersion   = "Reina Core v1.0.0";
static constexpr const char* kEngineVersion = "Reina Engine v1.0.0";

struct EvalResult {
    bool ok = false;
    std::string value;
    std::string error;
    std::string shimMisses;
    int64_t heapBytes = 0;
    int pendingTimers = 0;
};

using LogCallback = void (*)(const char* level, const char* msg);

void setLogCallback(LogCallback cb);

class Core {
public:
    Core(const std::string& origin, const std::string& userAgent, size_t memLimitMb);
    ~Core();

    Core(const Core&) = delete;
    Core& operator=(const Core&) = delete;

    bool valid() const;
    EvalResult eval(const std::string& code, int timeoutMs, bool globalScope = false);
    std::string statsJson() const;

private:
    struct Impl;
    Impl* d = nullptr;
};

} // namespace reina
