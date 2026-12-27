#include "luno_clock.h"

#include <android/log.h>
#include <jni.h>
#include <new>

#define LUNO_LOG_TAG "LunoPlayerCpp"
#define LUNO_LOGI(...) __android_log_print(ANDROID_LOG_INFO, LUNO_LOG_TAG, __VA_ARGS__)

using lunoplayer::LunoEngine;

namespace {

inline LunoEngine* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<LunoEngine*>(handle);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeCreate(JNIEnv*, jobject) {
    auto* engine = new (std::nothrow) LunoEngine();
    if (engine) LUNO_LOGI("created LunoPlayer native engine (0.2-beta)");
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete fromHandle(handle);
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeStart(
    JNIEnv*, jobject, jlong handle, jlong startPosUs, jfloat speed) {
    if (auto* e = fromHandle(handle)) {
        e->start(static_cast<int64_t>(startPosUs), static_cast<float>(speed));
    }
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeSetBuffering(
    JNIEnv*, jobject, jlong handle, jboolean isBuffering) {
    if (auto* e = fromHandle(handle)) e->setBuffering(isBuffering != JNI_FALSE);
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativePause(JNIEnv*, jobject, jlong handle) {
    if (auto* e = fromHandle(handle)) e->pause();
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeResume(JNIEnv*, jobject, jlong handle) {
    if (auto* e = fromHandle(handle)) e->resume();
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeSeek(
    JNIEnv*, jobject, jlong handle, jlong targetUs) {
    if (auto* e = fromHandle(handle)) e->seek(static_cast<int64_t>(targetUs));
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeSetSpeed(
    JNIEnv*, jobject, jlong handle, jfloat speed) {
    if (auto* e = fromHandle(handle)) e->setSpeed(static_cast<float>(speed));
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeSyncAudio(
    JNIEnv*, jobject, jlong handle, jlong audioPtsUs, jlong queuedFrames, jint sampleRate) {
    if (auto* e = fromHandle(handle)) {
        e->syncAudio(static_cast<int64_t>(audioPtsUs), static_cast<int64_t>(queuedFrames), static_cast<int32_t>(sampleRate));
    }
}

JNIEXPORT jlong JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativePositionUs(JNIEnv*, jobject, jlong handle) {
    auto* e = fromHandle(handle);
    return e ? static_cast<jlong>(e->positionUs()) : 0L;
}

JNIEXPORT jlong JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeRenderTimeNs(
    JNIEnv*, jobject, jlong handle, jlong framePtsUs, jboolean isFirstFrame, jlong nowWallNs) {
    auto* e = fromHandle(handle);
    return e
        ? static_cast<jlong>(e->computeRenderTimeNs(
              static_cast<int64_t>(framePtsUs), isFirstFrame != JNI_FALSE, static_cast<int64_t>(nowWallNs)))
        : static_cast<jlong>(nowWallNs);
}

JNIEXPORT jlong JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeFrameAction(
    JNIEnv*, jobject, jlong handle, jlong framePtsUs) {
    auto* e = fromHandle(handle);
    return e ? static_cast<jlong>(e->evaluateFrame(static_cast<int64_t>(framePtsUs))) : 0L;
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeMarkRendered(JNIEnv*, jobject, jlong handle) {
    if (auto* e = fromHandle(handle)) e->markRendered();
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeMarkFirstFrame(
    JNIEnv*, jobject, jlong handle, jlong prepareStartMs) {
    if (auto* e = fromHandle(handle)) e->markFirstFrame(static_cast<int64_t>(prepareStartMs));
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeRecordUnderrun(JNIEnv*, jobject, jlong handle) {
    if (auto* e = fromHandle(handle)) e->recordUnderrun();
}

JNIEXPORT void JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeSetBufferAheadMs(
    JNIEnv*, jobject, jlong handle, jlong aheadMs) {
    if (auto* e = fromHandle(handle)) e->setBufferAheadMs(static_cast<int64_t>(aheadMs));
}

JNIEXPORT jlongArray JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeGetStats(JNIEnv* env, jobject, jlong handle) {
    jlongArray out = env->NewLongArray(7);
    if (!out) return nullptr;
    auto* e = fromHandle(handle);
    jlong vals[7] = {-1, 0, 0, 0, 0, 0, 180};
    if (e) {
        const auto s = e->snapshot();
        vals[0] = static_cast<jlong>(s.ttffMs);
        vals[1] = static_cast<jlong>(s.framesRendered);
        vals[2] = static_cast<jlong>(s.framesDropped);
        vals[3] = static_cast<jlong>(s.audioUnderruns);
        vals[4] = static_cast<jlong>(s.seeks);
        vals[5] = static_cast<jlong>(s.bufferAheadMs);
        vals[6] = static_cast<jlong>(s.recommendedPrerollMs);
    }
    env->SetLongArrayRegion(out, 0, 7, vals);
    return out;
}

JNIEXPORT jstring JNICALL
Java_dev_sparkynox_sparkytube_player_luno_NativeLunoPlayer_nativeVersion(JNIEnv* env, jobject) {
    return env->NewStringUTF("0.2-beta");
}

}  // extern "C"
