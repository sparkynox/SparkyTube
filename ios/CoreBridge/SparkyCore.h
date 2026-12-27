#ifndef SPARKY_CORE_H
#define SPARKY_CORE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Host HTTP callback installed by Swift (URLSession) so LazyLuno gets TLS/HTTP3/proxies natively.
 * Must return a malloc'd C string formatted as "<http_status>\n<body>" (caller frees via free()).
 */
typedef char* (*SparkyHttpCallback)(
    const char* method,
    const char* url,
    const char* headers,
    const char* body,
    int connectTimeoutMs,
    int timeoutMs
);

/** Frees any string returned by sparky_* functions. */
void sparky_free_string(char* ptr);

/** Installs the host HTTP backend used by LazyLuno. */
void sparky_core_set_http_backend(SparkyHttpCallback cb);

/**
 * Runs SparkyTube's native LazyLuno C++ YouTube extractor.
 * Returns a heap-allocated JSON string (free via sparky_free_string).
 */
char* sparky_lazyluno_resolve(
    const char* videoId,
    const char* cookie,
    const char* hl,
    const char* gl,
    const char* clientsCsv,
    const char* visitorData,
    const char* poToken
);

/** Binary host blocklist (STHB format, identical to app/src/main/assets/blocklist_hosts.bin). */
int sparky_hosts_open(const char* path);
bool sparky_hosts_is_blocked(const char* host);

/** EasyList/ABP network filter engine (identical to app/src/main/assets/filters_network.txt). */
int sparky_filter_load(const char* path);
/** Returns 0 = none, 1 = block, 2 = exception-allowed. */
int sparky_filter_match(const char* url, const char* pageHost, int resourceType);

/** LunoFX realtime PCM-16 audio engine. */
typedef void* SparkyFxHandle;
SparkyFxHandle sparky_fx_create(void);
void sparky_fx_destroy(SparkyFxHandle h);
void sparky_fx_configure(SparkyFxHandle h, int sampleRate, int channels);
void sparky_fx_reset(SparkyFxHandle h);
void sparky_fx_set_all(
    bool on,
    const float* eq10,
    float bass,
    float width,
    float rvMix,
    float rvRoom,
    float rvDamp,
    bool p8On,
    float p8Period,
    float p8Depth,
    bool normOn,
    float normTarget
);
int sparky_fx_process_pcm16(
    SparkyFxHandle h,
    const int16_t* input,
    int16_t* output,
    int frames,
    int channels
);

/** Ed25519 signature verification using the shared C implementation. */
bool sparky_ed25519_verify(
    const uint8_t* msg,
    size_t msgLen,
    const uint8_t* sig64,
    const uint8_t* pubKey32
);

#ifdef __cplusplus
}
#endif

#endif // SPARKY_CORE_H
