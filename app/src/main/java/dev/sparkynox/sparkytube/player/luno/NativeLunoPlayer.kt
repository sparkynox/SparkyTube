package dev.sparkynox.sparkytube.player.luno

/**
 * JNI wrapper for liblunoplayer.so (C++17 lock-free A/V master clock, VSYNC pacer & stats).
 * Gracefully degrades to a minimal Kotlin clock if the native library fails to load.
 */
object NativeLunoPlayer {

    @Volatile
    var loaded: Boolean = false
        private set

    init {
        loaded = try {
            System.loadLibrary("lunoplayer")
            true
        } catch (_: Throwable) {
            false
        }
    }

    const val FRAME_WAIT = -2L
    const val FRAME_DROP = -1L
    const val FRAME_PRESENT_NOW = 0L

    val version: String
        get() = if (loaded) runCatching { nativeVersion() }.getOrDefault("0.2-beta") else "0.2-kt"

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeStart(handle: Long, startPosUs: Long, speed: Float)
    private external fun nativeSetBuffering(handle: Long, isBuffering: Boolean)
    private external fun nativePause(handle: Long)
    private external fun nativeResume(handle: Long)
    private external fun nativeSeek(handle: Long, targetUs: Long)
    private external fun nativeSetSpeed(handle: Long, speed: Float)
    private external fun nativeSyncAudio(handle: Long, audioPtsUs: Long, queuedFrames: Long, sampleRate: Int)
    private external fun nativePositionUs(handle: Long): Long
    private external fun nativeRenderTimeNs(handle: Long, framePtsUs: Long, isFirstFrame: Boolean, nowWallNs: Long): Long
    private external fun nativeFrameAction(handle: Long, framePtsUs: Long): Long
    private external fun nativeMarkRendered(handle: Long)
    private external fun nativeMarkFirstFrame(handle: Long, prepareStartMs: Long)
    private external fun nativeRecordUnderrun(handle: Long)
    private external fun nativeSetBufferAheadMs(handle: Long, aheadMs: Long)
    private external fun nativeGetStats(handle: Long): LongArray
    private external fun nativeVersion(): String

    fun create(): Long = if (loaded) runCatching { nativeCreate() }.getOrDefault(0L) else 0L
    fun destroy(handle: Long) { if (loaded && handle != 0L) nativeDestroy(handle) }
    fun start(handle: Long, startPosUs: Long, speed: Float) { if (loaded && handle != 0L) nativeStart(handle, startPosUs, speed) }
    fun setBuffering(handle: Long, buffering: Boolean) { if (loaded && handle != 0L) nativeSetBuffering(handle, buffering) }
    fun pause(handle: Long) { if (loaded && handle != 0L) nativePause(handle) }
    fun resume(handle: Long) { if (loaded && handle != 0L) nativeResume(handle) }
    fun seek(handle: Long, targetUs: Long) { if (loaded && handle != 0L) nativeSeek(handle, targetUs) }
    fun setSpeed(handle: Long, speed: Float) { if (loaded && handle != 0L) nativeSetSpeed(handle, speed) }

    fun syncAudio(handle: Long, audioPtsUs: Long, queuedFrames: Long, sampleRate: Int) {
        if (loaded && handle != 0L) nativeSyncAudio(handle, audioPtsUs, queuedFrames, sampleRate)
    }

    fun positionUs(handle: Long): Long = if (loaded && handle != 0L) nativePositionUs(handle) else 0L

    fun renderTimeNs(handle: Long, framePtsUs: Long, isFirstFrame: Boolean, nowWallNs: Long): Long =
        if (loaded && handle != 0L) nativeRenderTimeNs(handle, framePtsUs, isFirstFrame, nowWallNs) else nowWallNs

    fun frameAction(handle: Long, framePtsUs: Long): Long =
        if (loaded && handle != 0L) nativeFrameAction(handle, framePtsUs) else FRAME_PRESENT_NOW

    fun markRendered(handle: Long) { if (loaded && handle != 0L) nativeMarkRendered(handle) }

    fun markFirstFrame(handle: Long, prepareStartMs: Long) {
        if (loaded && handle != 0L) nativeMarkFirstFrame(handle, prepareStartMs)
    }

    fun recordUnderrun(handle: Long) { if (loaded && handle != 0L) nativeRecordUnderrun(handle) }

    fun setBufferAheadMs(handle: Long, aheadMs: Long) {
        if (loaded && handle != 0L) nativeSetBufferAheadMs(handle, aheadMs)
    }

    fun getStats(handle: Long): LongArray =
        if (loaded && handle != 0L) runCatching { nativeGetStats(handle) }.getOrNull() ?: LongArray(7)
        else longArrayOf(-1L, 0L, 0L, 0L, 0L, 0L, 180L)
}
