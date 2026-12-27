#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>

namespace lunoplayer {

// Action returned by LunoEngine::evaluateFrame() packed into a single jlong:
//   -1L : drop late frame
//    0L : render frame immediately
//   >0L : sleep this many microseconds before rendering
static constexpr int64_t kFrameDrop = -1;
static constexpr int64_t kFramePresentNow = 0;

// Drop threshold (45 ms behind audio clock) keeps low-end Armv7 devices smooth.
static constexpr int64_t kDropLateThresholdUs = 45'000;
// Present immediately if within 6 ms of target presentation time.
static constexpr int64_t kPresentWindowUs = 6'000;
// Cap any single wait hint so pause/seek/stop remains responsive.
static constexpr int64_t kMaxWaitHintUs = 120'000;

struct LunoStatsSnapshot {
    int64_t ttffMs;
    int64_t framesRendered;
    int64_t framesDropped;
    int64_t audioUnderruns;
    int64_t seeks;
    int64_t bufferAheadMs;
    int64_t recommendedPrerollMs;
};

// Lightweight lock-free A/V master clock, frame pacer & telemetry core.
// Zero heap allocations and zero exceptions/RTTI in the playback hot path.
class LunoEngine {
public:
    LunoEngine() noexcept = default;

    static int64_t nowSteadyUs() noexcept {
        using namespace std::chrono;
        return duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count();
    }

    static int64_t nowSteadyMs() noexcept {
        return nowSteadyUs() / 1000;
    }

    void start(int64_t startPosUs, float speed, int64_t nowUs = nowSteadyUs()) noexcept {
        const float clampedSpeed = clampSpeed(speed);
        speedBits_.store(clampedSpeed, std::memory_order_relaxed);
        mediaAnchorUs_.store(startPosUs < 0 ? 0 : startPosUs, std::memory_order_relaxed);
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        audioClockUs_.store(-1, std::memory_order_relaxed);
        audioWallUs_.store(0, std::memory_order_relaxed);
        playing_.store(true, std::memory_order_release);
        firstFrameMarked_.store(false, std::memory_order_relaxed);
        ttffMs_.store(-1, std::memory_order_relaxed);
        framesRendered_.store(0, std::memory_order_relaxed);
        framesDropped_.store(0, std::memory_order_relaxed);
        audioUnderruns_.store(0, std::memory_order_relaxed);
        seeks_.store(0, std::memory_order_relaxed);
        bufferAheadMs_.store(0, std::memory_order_relaxed);
    }

    void pause(int64_t nowUs = nowSteadyUs()) noexcept {
        if (!playing_.load(std::memory_order_acquire)) return;
        const int64_t pos = positionUs(nowUs);
        mediaAnchorUs_.store(pos, std::memory_order_relaxed);
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        audioClockUs_.store(-1, std::memory_order_relaxed);
        playing_.store(false, std::memory_order_release);
    }

    void resume(int64_t nowUs = nowSteadyUs()) noexcept {
        if (playing_.load(std::memory_order_acquire)) return;
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        audioClockUs_.store(-1, std::memory_order_relaxed);
        playing_.store(true, std::memory_order_release);
    }

    void seek(int64_t targetUs, int64_t nowUs = nowSteadyUs()) noexcept {
        const int64_t clamped = targetUs < 0 ? 0 : targetUs;
        mediaAnchorUs_.store(clamped, std::memory_order_relaxed);
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        audioClockUs_.store(-1, std::memory_order_relaxed);
        audioWallUs_.store(0, std::memory_order_relaxed);
        seeks_.fetch_add(1, std::memory_order_relaxed);
    }

    void setSpeed(float speed, int64_t nowUs = nowSteadyUs()) noexcept {
        const int64_t curPos = positionUs(nowUs);
        mediaAnchorUs_.store(curPos, std::memory_order_relaxed);
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        audioClockUs_.store(-1, std::memory_order_relaxed);
        speedBits_.store(clampSpeed(speed), std::memory_order_relaxed);
    }

    // Called from the audio output thread after PCM frames are queued into AudioTrack.
    // audioPtsUs is the presentation timestamp of the hardware playback head.
    void syncAudio(int64_t audioPtsUs, int64_t queuedFrames, int32_t sampleRate, int64_t nowUs = nowSteadyUs()) noexcept {
        if (audioPtsUs < 0) return;
        audioClockUs_.store(audioPtsUs, std::memory_order_relaxed);
        audioWallUs_.store(nowUs, std::memory_order_relaxed);
        mediaAnchorUs_.store(audioPtsUs, std::memory_order_relaxed);
        wallAnchorUs_.store(nowUs, std::memory_order_relaxed);
        if (sampleRate > 0 && queuedFrames >= 0) {
            const int64_t aheadMs = (queuedFrames * 1000LL) / static_cast<int64_t>(sampleRate);
            bufferAheadMs_.store(aheadMs, std::memory_order_relaxed);
        }
    }

    int64_t positionUs(int64_t nowUs = nowSteadyUs()) const noexcept {
        const float speed = speedBits_.load(std::memory_order_relaxed);
        const bool isPlaying = playing_.load(std::memory_order_acquire);
        const int64_t anchorMedia = mediaAnchorUs_.load(std::memory_order_relaxed);
        if (!isPlaying) return anchorMedia;

        const int64_t audioPts = audioClockUs_.load(std::memory_order_relaxed);
        const int64_t audioWall = audioWallUs_.load(std::memory_order_relaxed);
        if (audioPts >= 0 && audioWall > 0 && (nowUs - audioWall) >= 0 && (nowUs - audioWall) < 250'000) {
            const int64_t elapsed = nowUs - audioWall;
            return audioPts + static_cast<int64_t>(static_cast<double>(elapsed) * static_cast<double>(speed));
        }

        const int64_t anchorWall = wallAnchorUs_.load(std::memory_order_relaxed);
        const int64_t elapsed = nowUs > anchorWall ? (nowUs - anchorWall) : 0;
        return anchorMedia + static_cast<int64_t>(static_cast<double>(elapsed) * static_cast<double>(speed));
    }

    // Evaluates whether a decoded video frame should be rendered now, delayed, or dropped.
    int64_t evaluateFrame(int64_t framePtsUs, int64_t nowUs = nowSteadyUs()) noexcept {
        if (!playing_.load(std::memory_order_acquire)) {
            return 16'000;
        }
        const int64_t masterUs = positionUs(nowUs);
        const int64_t diffUs = framePtsUs - masterUs;

        if (diffUs < -kDropLateThresholdUs) {
            framesDropped_.fetch_add(1, std::memory_order_relaxed);
            return kFrameDrop;
        }
        if (diffUs <= kPresentWindowUs) {
            framesRendered_.fetch_add(1, std::memory_order_relaxed);
            return kFramePresentNow;
        }
        const float speed = speedBits_.load(std::memory_order_relaxed);
        int64_t waitWallUs = static_cast<int64_t>(static_cast<double>(diffUs) / static_cast<double>(speed));
        if (waitWallUs > kMaxWaitHintUs) waitWallUs = kMaxWaitHintUs;
        if (waitWallUs < 1'000) waitWallUs = 1'000;
        return waitWallUs;
    }

    void markRendered() noexcept {
        framesRendered_.fetch_add(1, std::memory_order_relaxed);
    }

    void markFirstFrame(int64_t prepareStartMs, int64_t nowMs = nowSteadyMs()) noexcept {
        bool expected = false;
        if (firstFrameMarked_.compare_exchange_strong(expected, true, std::memory_order_relaxed)) {
            const int64_t dt = nowMs - prepareStartMs;
            ttffMs_.store(dt >= 0 ? dt : 0, std::memory_order_relaxed);
        }
    }

    void recordUnderrun() noexcept {
        audioUnderruns_.fetch_add(1, std::memory_order_relaxed);
    }

    void setBufferAheadMs(int64_t aheadMs) noexcept {
        bufferAheadMs_.store(aheadMs < 0 ? 0 : aheadMs, std::memory_order_relaxed);
    }

    // Adaptive preroll cushion: starts ultra-fast (180 ms) on clean playback, widens slightly on underruns.
    int64_t recommendedPrerollMs() const noexcept {
        const int64_t u = audioUnderruns_.load(std::memory_order_relaxed);
        if (u <= 0) return 180;
        if (u <= 2) return 320;
        if (u <= 5) return 550;
        return 900;
    }

    LunoStatsSnapshot snapshot() const noexcept {
        return LunoStatsSnapshot{
            ttffMs_.load(std::memory_order_relaxed),
            framesRendered_.load(std::memory_order_relaxed),
            framesDropped_.load(std::memory_order_relaxed),
            audioUnderruns_.load(std::memory_order_relaxed),
            seeks_.load(std::memory_order_relaxed),
            bufferAheadMs_.load(std::memory_order_relaxed),
            recommendedPrerollMs(),
        };
    }

private:
    static float clampSpeed(float s) noexcept {
        if (s < 0.25f) return 0.25f;
        if (s > 3.0f) return 3.0f;
        return s;
    }

    std::atomic<bool> playing_{false};
    std::atomic<bool> firstFrameMarked_{false};
    std::atomic<float> speedBits_{1.0f};
    std::atomic<int64_t> mediaAnchorUs_{0};
    std::atomic<int64_t> wallAnchorUs_{0};
    std::atomic<int64_t> audioClockUs_{-1};
    std::atomic<int64_t> audioWallUs_{0};
    std::atomic<int64_t> ttffMs_{-1};
    std::atomic<int64_t> framesRendered_{0};
    std::atomic<int64_t> framesDropped_{0};
    std::atomic<int64_t> audioUnderruns_{0};
    std::atomic<int64_t> seeks_{0};
    std::atomic<int64_t> bufferAheadMs_{0};
};

}  // namespace lunoplayer
