package dev.sparkynox.sparkytube.player.luno

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.Player
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.resolveGoogleVideoRequest
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * LunoPlayer (Beta): ultra-light playback engine pairing SparkyTube's C++17 master clock /
 * frame pacer (liblunoplayer.so) directly with Android MediaExtractor + hardware MediaCodec +
 * AudioTrack. Avoids ExoPlayer/Media3 pipeline overhead for fast startup on progressive/adaptive
 * streams. Any unsupported codec or stream error invokes [Listener.onError] so MainActivity
 * falls back seamlessly to ExoPlayer.
 */
class LunoPlayerEngine(private val listener: Listener) {

    interface Listener {
        fun onStateChanged(state: Int, isPlaying: Boolean)
        fun onFirstFrame(ttffMs: Long)
        fun onVideoSizeChanged(width: Int, height: Int)
        fun onEnded()
        fun onError(reason: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var nativeHandle: Long = NativeLunoPlayer.create()
    private val generation = AtomicInteger(0)
    private val waitLock = Object()

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var muted = false
    @Volatile private var looping = false
    @Volatile private var videoEnabled = true
    @Volatile private var speed = 1f
    @Volatile private var surface: Surface? = null
    private val surfaceDirty = AtomicBoolean(false)

    @Volatile var playbackState: Int = Player.STATE_IDLE
        private set
    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var durationMs: Long = 0L
        private set
    @Volatile var ttffMs: Long = -1L
        private set

    private val fallbackPosMs = AtomicLong(0L)
    private val lastSeekTargetMs = AtomicLong(-1L)
    private val audioSeekUs = AtomicLong(-1L)
    private val videoSeekUs = AtomicLong(-1L)
    private val muxedSeekUs = AtomicLong(-1L)
    private val errorFired = AtomicBoolean(false)
    private val endedFired = AtomicBoolean(false)
    private val firstFrameFired = AtomicBoolean(false)

    @Volatile private var activeAudioTrack: AudioTrack? = null
    @Volatile private var prepareStartMs: Long = 0L
    @Volatile private var activeWorkers: List<Thread> = emptyList()

    val currentPositionMs: Long
        get() {
            val pending = lastSeekTargetMs.get()
            if (pending >= 0L) return pending
            val h = nativeHandle
            return if (h != 0L && NativeLunoPlayer.loaded && running) {
                (NativeLunoPlayer.positionUs(h) / 1000L).coerceAtLeast(0L)
            } else {
                fallbackPosMs.get().coerceAtLeast(0L)
            }
        }

    fun isMuted(): Boolean = muted
    fun isLooping(): Boolean = looping
    fun getSpeed(): Float = speed

    fun badgeText(): String {
        val core = if (NativeLunoPlayer.loaded) "Luno C++" else "Luno"
        val t = ttffMs
        return if (t >= 0L) "$core · ${t}ms" else "$core Beta"
    }

    fun statsSummary(): String {
        val h = nativeHandle
        val s = NativeLunoPlayer.getStats(h)
        val ttff = if (s[0] >= 0) "${s[0]}ms" else "—"
        return "TTFF $ttff · ${s[1]} frames · ${s[2]} drop · ${s[3]} underrun"
    }

    fun setSurface(newSurface: Surface?) {
        val valid = if (newSurface != null && newSurface.isValid) newSurface else null
        if (surface === valid) return
        surface = valid
        surfaceDirty.set(true)
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun setVideoEnabled(enabled: Boolean) {
        if (videoEnabled == enabled) return
        videoEnabled = enabled
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun setMuted(mute: Boolean) {
        muted = mute
        runCatching { activeAudioTrack?.setVolume(if (mute) 0f else 1f) }
    }

    fun setLooping(loop: Boolean) {
        looping = loop
    }

    fun setSpeed(newSpeed: Float) {
        val clamped = newSpeed.coerceIn(0.25f, 3.0f)
        speed = clamped
        if (nativeHandle != 0L) NativeLunoPlayer.setSpeed(nativeHandle, clamped)
        activeAudioTrack?.let { applyTrackSpeed(it, clamped) }
    }

    fun play(
        videoUrl: String,
        audioUrl: String?,
        startPositionMs: Long = 0L,
        initialSpeed: Float = 1f,
        videoOutputEnabled: Boolean = true,
    ) {
        stopInternal(notifyIdle = false)
        val myGen = generation.incrementAndGet()
        running = true
        paused = false
        speed = initialSpeed.coerceIn(0.25f, 3.0f)
        videoEnabled = videoOutputEnabled
        errorFired.set(false)
        endedFired.set(false)
        firstFrameFired.set(false)
        ttffMs = -1L
        durationMs = 0L
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        fallbackPosMs.set(safeStartMs)
        lastSeekTargetMs.set(-1L)
        audioSeekUs.set(-1L)
        videoSeekUs.set(-1L)
        muxedSeekUs.set(-1L)
        prepareStartMs = SystemClock.elapsedRealtime()

        if (nativeHandle == 0L) nativeHandle = NativeLunoPlayer.create()
        NativeLunoPlayer.start(nativeHandle, safeStartMs * 1000L, speed)
        updateState(Player.STATE_BUFFERING, playing = false)

        LogRecorder.i(TAG, "play start: mode=${if (audioUrl != null) "adaptive" else "muxed"} start=${safeStartMs}ms speed=$speed")

        val workers = mutableListOf<Thread>()
        if (audioUrl != null) {
            val audioT = Thread({ runAdaptiveAudio(myGen, audioUrl, safeStartMs * 1000L) }, "luno-audio-$myGen")
            val videoT = Thread({ runAdaptiveVideo(myGen, videoUrl, safeStartMs * 1000L) }, "luno-video-$myGen")
            workers += audioT
            workers += videoT
            audioT.start()
            videoT.start()
        } else {
            val muxT = Thread({ runMuxed(myGen, videoUrl, safeStartMs * 1000L) }, "luno-muxed-$myGen")
            workers += muxT
            muxT.start()
        }
        activeWorkers = workers
    }

    fun pause() {
        if (!running || paused) return
        paused = true
        fallbackPosMs.set(currentPositionMs)
        NativeLunoPlayer.pause(nativeHandle)
        runCatching { activeAudioTrack?.pause() }
        updateState(playbackState, playing = false)
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun resume() {
        if (!running || !paused) return
        paused = false
        NativeLunoPlayer.resume(nativeHandle)
        runCatching {
            activeAudioTrack?.let {
                it.play()
                applyTrackSpeed(it, speed)
            }
        }
        updateState(playbackState, playing = playbackState == Player.STATE_READY)
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun togglePlayPause() {
        if (paused) resume() else pause()
    }

    fun seekTo(targetMs: Long) {
        if (!running) return
        val maxDur = durationMs
        val clampedMs = if (maxDur > 0L) targetMs.coerceIn(0L, maxDur) else targetMs.coerceAtLeast(0L)
        val targetUs = clampedMs * 1000L
        fallbackPosMs.set(clampedMs)
        lastSeekTargetMs.set(clampedMs)
        audioSeekUs.set(targetUs)
        videoSeekUs.set(targetUs)
        muxedSeekUs.set(targetUs)
        endedFired.set(false)
        NativeLunoPlayer.seek(nativeHandle, targetUs)
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun stop() {
        stopInternal(notifyIdle = true)
    }

    fun release() {
        stopInternal(notifyIdle = false)
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) {
            Thread({ NativeLunoPlayer.destroy(h) }, "luno-cleanup").start()
        }
    }

    private fun stopInternal(notifyIdle: Boolean) {
        generation.incrementAndGet()
        running = false
        paused = false
        val prevTrack = activeAudioTrack
        activeAudioTrack = null
        if (prevTrack != null) {
            runCatching { prevTrack.setVolume(0f); prevTrack.pause() }
        }
        activeWorkers = emptyList()
        durationMs = 0L
        lastSeekTargetMs.set(-1L)
        synchronized(waitLock) { waitLock.notifyAll() }
        if (notifyIdle) updateState(Player.STATE_IDLE, playing = false)
    }

    private fun isActive(myGen: Int): Boolean = running && generation.get() == myGen

    private fun updateState(state: Int, playing: Boolean) {
        playbackState = state
        isPlaying = playing
        mainHandler.post {
            listener.onStateChanged(state, playing)
        }
    }

    private fun fireFirstFrame(myGen: Int) {
        if (!isActive(myGen)) return
        if (firstFrameFired.compareAndSet(false, true)) {
            NativeLunoPlayer.markFirstFrame(nativeHandle, prepareStartMs)
            val dt = (SystemClock.elapsedRealtime() - prepareStartMs).coerceAtLeast(0L)
            ttffMs = dt
            LogRecorder.i(TAG, "first frame / audio ready in ${dt}ms (${badgeText()})")
            mainHandler.post {
                if (isActive(myGen)) listener.onFirstFrame(dt)
            }
        }
    }

    private fun fireError(myGen: Int, reason: String) {
        if (generation.get() != myGen) return
        if (errorFired.compareAndSet(false, true)) {
            LogRecorder.w(TAG, "error: $reason (falling back to ExoPlayer)")
            running = false
            synchronized(waitLock) { waitLock.notifyAll() }
            mainHandler.post {
                if (generation.get() == myGen) listener.onError(reason)
            }
        }
    }

    private fun fireEnded(myGen: Int) {
        if (!isActive(myGen)) return
        if (endedFired.compareAndSet(false, true)) {
            updateState(Player.STATE_ENDED, playing = false)
            mainHandler.post {
                if (isActive(myGen)) listener.onEnded()
            }
        }
    }

    private fun openExtractor(rawUrl: String): MediaExtractor {
        val (cleanUrl, ua) = resolveGoogleVideoRequest(rawUrl)
        val headers = HashMap<String, String>(2)
        if (!ua.isNullOrBlank()) headers["User-Agent"] = ua
        val ext = MediaExtractor()
        ext.setDataSource(cleanUrl, headers)
        return ext
    }

    private fun findTrack(ext: MediaExtractor, mimePrefix: String): Pair<Int, MediaFormat>? {
        for (i in 0 until ext.trackCount) {
            val fmt = ext.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(mimePrefix)) return i to fmt
        }
        return null
    }

    private fun updateDurationFromFormat(fmt: MediaFormat) {
        if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
            val durMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
            if (durMs > durationMs) durationMs = durMs
        }
    }

    private fun createAudioTrack(sampleRate: Int, channelCount: Int): AudioTrack {
        val chMask = when (channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val bytesPerFrame = (channelCount.coerceAtLeast(1)) * 2
        val targetBuf = maxOf(minBuf * 2, (sampleRate / 4) * bytesPerFrame)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(chMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()
        return AudioTrack(
            attrs,
            format,
            targetBuf,
            AudioTrack.MODE_STREAM,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE,
        ).apply {
            setVolume(if (muted) 0f else 1f)
            play()
            applyTrackSpeed(this, speed)
        }
    }

    private fun applyTrackSpeed(track: AudioTrack, s: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val params = PlaybackParams().setSpeed(s.coerceIn(0.25f, 3.0f)).setPitch(1.0f)
                track.playbackParams = params
            }
        }
    }

    private fun waitWhilePaused(myGen: Int) {
        synchronized(waitLock) {
            while (isActive(myGen) && paused && audioSeekUs.get() < 0L && videoSeekUs.get() < 0L && muxedSeekUs.get() < 0L) {
                try { waitLock.wait(80L) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun waitInterruptibleUs(myGen: Int, waitUs: Long) {
        var remainingMs = waitUs / 1000L
        while (isActive(myGen) && remainingMs > 0L && !paused && videoSeekUs.get() < 0L && muxedSeekUs.get() < 0L) {
            val step = remainingMs.coerceAtMost(12L)
            synchronized(waitLock) {
                try { waitLock.wait(step) } catch (_: InterruptedException) { return }
            }
            remainingMs -= step
        }
    }

    private fun runAdaptiveAudio(myGen: Int, audioUrl: String, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var ext: MediaExtractor? = null
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            ext = openExtractor(audioUrl)
            val (idx, fmt) = findTrack(ext, "audio/") ?: throw IllegalStateException("No audio track")
            ext.selectTrack(idx)
            updateDurationFromFormat(fmt)
            if (startUs > 0L) ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Missing audio mime")
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()

            var sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
            var channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var bytesPerFrame = (channels.coerceAtLeast(1)) * 2
            var curTrack = createAudioTrack(sampleRate, channels)
            track = curTrack
            activeAudioTrack = curTrack

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var writtenFrames = 0L
            var headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            var firstPtsUs = -1L
            var readySignaled = false

            while (isActive(myGen)) {
                val seekTarget = audioSeekUs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    ext.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    codec.flush()
                    curTrack.pause()
                    curTrack.flush()
                    headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    writtenFrames = 0L
                    firstPtsUs = -1L
                    inputEos = false
                    if (!paused) {
                        curTrack.play()
                        applyTrackSpeed(curTrack, speed)
                    }
                    lastSeekTargetMs.set(-1L)
                }

                if (paused) {
                    waitWhilePaused(myGen)
                    continue
                }

                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(8_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        val size = if (buf != null) ext.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), 0)
                            ext.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 8_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        val newRate = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                        val newCh = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                        if (newRate != sampleRate || newCh != channels) {
                            sampleRate = newRate
                            channels = newCh
                            bytesPerFrame = (channels.coerceAtLeast(1)) * 2
                            runCatching { curTrack.stop(); curTrack.release() }
                            curTrack = createAudioTrack(sampleRate, channels)
                            track = curTrack
                            activeAudioTrack = curTrack
                            headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            writtenFrames = 0L
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0) {
                            if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val writtenBytes = curTrack.write(outBuf, info.size, AudioTrack.WRITE_BLOCKING)
                            if (writtenBytes > 0) {
                                writtenFrames += writtenBytes / bytesPerFrame
                                val curHead = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                val played = (curHead - headBaseline).coerceAtLeast(0L)
                                val queued = (writtenFrames - played).coerceAtLeast(0L)
                                val audioPtsUs = firstPtsUs + (played * 1_000_000L) / sampleRate
                                NativeLunoPlayer.syncAudio(nativeHandle, audioPtsUs, queued, sampleRate)
                                fallbackPosMs.set(audioPtsUs / 1000L)
                                if (!readySignaled) {
                                    readySignaled = true
                                    updateState(Player.STATE_READY, playing = !paused)
                                    fireFirstFrame(myGen)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            if (looping && isActive(myGen)) {
                                seekTo(0L)
                            } else {
                                fireEnded(myGen)
                                break
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (isActive(myGen)) fireError(myGen, "audio: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { track?.stop(); track?.release() }
            if (activeAudioTrack === track) activeAudioTrack = null
            runCatching { codec?.stop(); codec?.release() }
            runCatching { ext?.release() }
        }
    }

    private fun runAdaptiveVideo(myGen: Int, videoUrl: String, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var ext: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            // Wait up to 800ms for a valid surface if video mode is on (keeps startup fast).
            val waitUntil = SystemClock.elapsedRealtime() + 800L
            while (isActive(myGen) && videoEnabled && surface == null && SystemClock.elapsedRealtime() < waitUntil) {
                synchronized(waitLock) { try { waitLock.wait(25L) } catch (_: InterruptedException) { return } }
            }
            if (!isActive(myGen)) return

            ext = openExtractor(videoUrl)
            val (idx, fmt) = findTrack(ext, "video/") ?: throw IllegalStateException("No video track")
            ext.selectTrack(idx)
            updateDurationFromFormat(fmt)
            reportVideoSize(myGen, fmt)
            if (startUs > 0L) ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Missing video mime")
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var boundSurface: Surface? = null

            fun ensureCodec(): Boolean {
                val target = surface
                if (!videoEnabled || target == null || !target.isValid) return false
                if (codec != null) {
                    if (surfaceDirty.getAndSet(false) && boundSurface !== target) {
                        val switched = runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                codec?.setOutputSurface(target)
                                boundSurface = target
                                true
                            } else false
                        }.getOrDefault(false)
                        if (!switched) {
                            runCatching { codec?.stop(); codec?.release() }
                            codec = null
                        }
                    }
                    if (codec != null) return true
                }
                val seekUs = currentPositionMs * 1000L
                if (seekUs > 0L) ext.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val c = MediaCodec.createDecoderByType(mime)
                c.configure(fmt, target, null, 0)
                c.start()
                codec = c
                boundSurface = target
                surfaceDirty.set(false)
                inputEos = false
                return true
            }

            while (isActive(myGen)) {
                val seekTarget = videoSeekUs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    ext.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    runCatching { codec?.flush() }
                    inputEos = false
                }

                if (paused || !videoEnabled || surface == null || surface?.isValid != true) {
                    synchronized(waitLock) { try { waitLock.wait(50L) } catch (_: InterruptedException) { break } }
                    continue
                }

                if (!ensureCodec()) continue
                val c = codec ?: continue

                if (!inputEos) {
                    val inIdx = c.dequeueInputBuffer(8_000L)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)
                        val size = if (buf != null) ext.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, size, ext.sampleTime.coerceAtLeast(0L), 0)
                            ext.advance()
                        }
                    }
                }

                val outIdx = c.dequeueOutputBuffer(info, 8_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportVideoSize(myGen, c.outputFormat)
                    outIdx >= 0 -> {
                        val action = NativeLunoPlayer.frameAction(nativeHandle, info.presentationTimeUs.coerceAtLeast(0L))
                        when {
                            action == NativeLunoPlayer.FRAME_DROP -> c.releaseOutputBuffer(outIdx, false)
                            action == NativeLunoPlayer.FRAME_PRESENT_NOW -> {
                                c.releaseOutputBuffer(outIdx, true)
                                fireFirstFrame(myGen)
                            }
                            else -> {
                                waitInterruptibleUs(myGen, action)
                                if (isActive(myGen) && videoSeekUs.get() < 0L) {
                                    c.releaseOutputBuffer(outIdx, true)
                                    NativeLunoPlayer.markRendered(nativeHandle)
                                    fireFirstFrame(myGen)
                                } else {
                                    c.releaseOutputBuffer(outIdx, false)
                                }
                            }
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            if (!looping) break
                            synchronized(waitLock) { try { waitLock.wait(60L) } catch (_: InterruptedException) { break } }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (isActive(myGen)) fireError(myGen, "video: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { ext?.release() }
        }
    }

    // Muxed MP4 single-connection fast path: 1 MediaExtractor feeds audio + video decoders,
    // while separate lightweight drain threads prevent video pacing from blocking audio output.
    private fun runMuxed(myGen: Int, url: String, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var ext: MediaExtractor? = null
        var audioCodec: MediaCodec? = null
        var videoCodec: MediaCodec? = null
        var track: AudioTrack? = null
        var audioDrain: Thread? = null
        var videoDrain: Thread? = null
        val localRunning = AtomicBoolean(true)
        try {
            ext = openExtractor(url)
            val audioPair = findTrack(ext, "audio/")
            val videoPair = findTrack(ext, "video/")
            if (audioPair == null && videoPair == null) {
                throw IllegalStateException("No audio or video tracks")
            }

            audioPair?.second?.let { updateDurationFromFormat(it) }
            videoPair?.second?.let { updateDurationFromFormat(it); reportVideoSize(myGen, it) }

            val audioIdx = audioPair?.first ?: -1
            val videoIdx = videoPair?.first ?: -1
            if (audioIdx >= 0) ext.selectTrack(audioIdx)
            if (videoIdx >= 0 && videoEnabled) ext.selectTrack(videoIdx)
            if (startUs > 0L) ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val audioReset = AtomicBoolean(false)
            val firstReady = AtomicBoolean(false)

            if (audioPair != null) {
                val fmt = audioPair.second
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Missing audio mime")
                val ac = MediaCodec.createDecoderByType(mime)
                ac.configure(fmt, null, null, 0)
                ac.start()
                audioCodec = ac
                var sampleRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 48000
                var channels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                var bytesPerFrame = (channels.coerceAtLeast(1)) * 2
                val at = createAudioTrack(sampleRate, channels)
                track = at
                activeAudioTrack = at

                audioDrain = Thread({
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                    val info = MediaCodec.BufferInfo()
                    var writtenFrames = 0L
                    var headBaseline = at.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    var firstPtsUs = -1L
                    var curTrack = at
                    while (isActive(myGen) && localRunning.get()) {
                        if (audioReset.getAndSet(false)) {
                            runCatching { curTrack.pause(); curTrack.flush() }
                            headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            writtenFrames = 0L
                            firstPtsUs = -1L
                            if (!paused) runCatching { curTrack.play(); applyTrackSpeed(curTrack, speed) }
                        }
                        if (paused) { waitWhilePaused(myGen); continue }
                        val outIdx = try { ac.dequeueOutputBuffer(info, 8_000L) } catch (_: Throwable) { break }
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val of = ac.outputFormat
                                val newRate = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                                val newCh = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                                if (newRate != sampleRate || newCh != channels) {
                                    sampleRate = newRate; channels = newCh; bytesPerFrame = (channels.coerceAtLeast(1)) * 2
                                    runCatching { curTrack.stop(); curTrack.release() }
                                    curTrack = createAudioTrack(sampleRate, channels)
                                    track = curTrack
                                    activeAudioTrack = curTrack
                                    headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                    writtenFrames = 0L
                                }
                            }
                            outIdx >= 0 -> {
                                val outBuf = ac.getOutputBuffer(outIdx)
                                if (outBuf != null && info.size > 0) {
                                    if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    val w = curTrack.write(outBuf, info.size, AudioTrack.WRITE_BLOCKING)
                                    if (w > 0) {
                                        writtenFrames += w / bytesPerFrame
                                        val head = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                        val played = (head - headBaseline).coerceAtLeast(0L)
                                        val queued = (writtenFrames - played).coerceAtLeast(0L)
                                        val pts = firstPtsUs + (played * 1_000_000L) / sampleRate
                                        NativeLunoPlayer.syncAudio(nativeHandle, pts, queued, sampleRate)
                                        fallbackPosMs.set(pts / 1000L)
                                        if (firstReady.compareAndSet(false, true)) {
                                            updateState(Player.STATE_READY, playing = !paused)
                                            fireFirstFrame(myGen)
                                        }
                                    }
                                }
                                runCatching { ac.releaseOutputBuffer(outIdx, false) }
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    if (looping && isActive(myGen)) seekTo(0L) else fireEnded(myGen)
                                }
                            }
                        }
                    }
                }, "luno-mux-a-$myGen").also { it.start() }
            }

            if (videoPair != null && videoEnabled) {
                val waitUntil = SystemClock.elapsedRealtime() + 800L
                while (isActive(myGen) && videoEnabled && surface == null && SystemClock.elapsedRealtime() < waitUntil) {
                    synchronized(waitLock) { try { waitLock.wait(25L) } catch (_: InterruptedException) { break } }
                }
                val s = surface
                if (s != null && s.isValid) {
                    val fmt = videoPair.second
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Missing video mime")
                    val vc = MediaCodec.createDecoderByType(mime)
                    vc.configure(fmt, s, null, 0)
                    vc.start()
                    videoCodec = vc
                    var boundSurface: Surface? = s
                    surfaceDirty.set(false)
                    videoDrain = Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
                        val info = MediaCodec.BufferInfo()
                        while (isActive(myGen) && localRunning.get()) {
                            if (surfaceDirty.getAndSet(false)) {
                                val next = surface
                                if (next != null && next.isValid && next !== boundSurface && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    runCatching { vc.setOutputSurface(next); boundSurface = next }
                                }
                            }
                            if (paused || !videoEnabled) { waitWhilePaused(myGen); continue }
                            val outIdx = try { vc.dequeueOutputBuffer(info, 8_000L) } catch (_: Throwable) { break }
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportVideoSize(myGen, vc.outputFormat)
                                outIdx >= 0 -> {
                                    val action = NativeLunoPlayer.frameAction(nativeHandle, info.presentationTimeUs.coerceAtLeast(0L))
                                    when {
                                        action == NativeLunoPlayer.FRAME_DROP -> runCatching { vc.releaseOutputBuffer(outIdx, false) }
                                        action == NativeLunoPlayer.FRAME_PRESENT_NOW -> {
                                            runCatching { vc.releaseOutputBuffer(outIdx, true) }
                                            if (firstReady.compareAndSet(false, true)) updateState(Player.STATE_READY, playing = !paused)
                                            fireFirstFrame(myGen)
                                        }
                                        else -> {
                                            waitInterruptibleUs(myGen, action)
                                            if (isActive(myGen) && muxedSeekUs.get() < 0L) {
                                                runCatching { vc.releaseOutputBuffer(outIdx, true) }
                                                NativeLunoPlayer.markRendered(nativeHandle)
                                                if (firstReady.compareAndSet(false, true)) updateState(Player.STATE_READY, playing = !paused)
                                                fireFirstFrame(myGen)
                                            } else {
                                                runCatching { vc.releaseOutputBuffer(outIdx, false) }
                                            }
                                        }
                                    }
                                    if (audioPair == null && (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        if (looping && isActive(myGen)) seekTo(0L) else fireEnded(myGen)
                                    }
                                }
                            }
                        }
                    }, "luno-mux-v-$myGen").also { it.start() }
                }
            }

            // Demux loop feeds whichever track sample arrives next.
            var lastVideoSelected = videoEnabled && videoCodec != null
            var eosSent = false
            while (isActive(myGen)) {
                val seekTarget = muxedSeekUs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    ext.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    runCatching { audioCodec?.flush() }
                    runCatching { videoCodec?.flush() }
                    audioReset.set(true)
                    eosSent = false
                    lastSeekTargetMs.set(-1L)
                }

                val wantVideo = videoEnabled && videoCodec != null
                if (videoIdx >= 0 && wantVideo != lastVideoSelected) {
                    if (wantVideo) ext.selectTrack(videoIdx) else ext.unselectTrack(videoIdx)
                    lastVideoSelected = wantVideo
                }

                if (paused) { waitWhilePaused(myGen); continue }
                if (eosSent) {
                    synchronized(waitLock) { try { waitLock.wait(50L) } catch (_: InterruptedException) { break } }
                    continue
                }

                val sampleTrack = ext.sampleTrackIndex
                if (sampleTrack < 0) {
                    queueEos(audioCodec)
                    queueEos(videoCodec)
                    eosSent = true
                    continue
                }
                val targetCodec = when (sampleTrack) {
                    audioIdx -> audioCodec
                    videoIdx -> if (wantVideo) videoCodec else null
                    else -> null
                }
                if (targetCodec == null) {
                    ext.advance()
                    continue
                }
                val inIdx = targetCodec.dequeueInputBuffer(10_000L)
                if (inIdx >= 0) {
                    val buf: ByteBuffer? = targetCodec.getInputBuffer(inIdx)
                    val sz = if (buf != null) ext.readSampleData(buf, 0) else -1
                    if (sz < 0) {
                        targetCodec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                    } else {
                        targetCodec.queueInputBuffer(inIdx, 0, sz, ext.sampleTime.coerceAtLeast(0L), 0)
                        ext.advance()
                    }
                }
            }
            localRunning.set(false)
            synchronized(waitLock) { waitLock.notifyAll() }
            runCatching { audioDrain?.join(300L) }
            runCatching { videoDrain?.join(300L) }
        } catch (t: Throwable) {
            if (isActive(myGen)) fireError(myGen, "muxed: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            localRunning.set(false)
            synchronized(waitLock) { waitLock.notifyAll() }
            runCatching { audioDrain?.join(200L) }
            runCatching { videoDrain?.join(200L) }
            runCatching { track?.stop(); track?.release() }
            if (activeAudioTrack === track) activeAudioTrack = null
            runCatching { audioCodec?.stop(); audioCodec?.release() }
            runCatching { videoCodec?.stop(); videoCodec?.release() }
            runCatching { ext?.release() }
        }
    }

    private fun queueEos(codec: MediaCodec?) {
        codec ?: return
        val inIdx = runCatching { codec.dequeueInputBuffer(5_000L) }.getOrDefault(-1)
        if (inIdx >= 0) {
            runCatching { codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
        }
    }

    private fun reportVideoSize(myGen: Int, fmt: MediaFormat) {
        val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
        val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
        if (w > 0 && h > 0) {
            mainHandler.post { if (isActive(myGen)) listener.onVideoSizeChanged(w, h) }
        }
    }

    companion object {
        private const val TAG = "LunoPlayer"
    }
}
