package dev.sparkynox.sparkytube.player.luno

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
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
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * LunoPlayer (0.2-beta):
 * - Streams through SparkyTube's existing NetCache (Cronet HTTP/3 + OkHttp fallback +
 *   ChunkedDataSource range bypass + SimpleCache disk cache) via [ChunkedMediaDataSource].
 * - Freezes its C++17 master clock during load, seek, and underruns so progress never runs
 *   ahead while loading and frame-drop storms never happen on startup.
 * - Uses hardware VSYNC timestamping (MediaCodec.releaseOutputBuffer(idx, renderTimeNs))
 *   instead of blocking Thread.sleep/Object.wait on the decoder thread.
 * - Automatically notifies [Listener.onError] on unsupported codecs/errors for ExoPlayer fallback.
 */
class LunoPlayerEngine(
    context: Context,
    private val listener: Listener,
) {

    interface Listener {
        fun onStateChanged(state: Int, isPlaying: Boolean)
        fun onFirstFrame(ttffMs: Long)
        fun onVideoResynced() {}
        fun onVideoSizeChanged(width: Int, height: Int)
        fun onEnded()
        fun onError(reason: String)
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var nativeHandle: Long = NativeLunoPlayer.create()
    private val generation = AtomicInteger(0)
    private val waitLock = Object()

    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var pausedByFocus = false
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

    private val frozenPosMs = AtomicLong(0L)
    private val lastSeekTargetMs = AtomicLong(-1L)
    private val audioSeekUs = AtomicLong(-1L)
    private val videoSeekUs = AtomicLong(-1L)
    private val muxedSeekUs = AtomicLong(-1L)
    private val errorFired = AtomicBoolean(false)
    private val endedFired = AtomicBoolean(false)
    private val firstFrameFired = AtomicBoolean(false)
    private val audioReadyFlag = AtomicBoolean(false)
    private val videoReadyFlag = AtomicBoolean(false)
    private val bufferingFlag = AtomicBoolean(true)
    private val videoResyncPending = AtomicBoolean(false)

    @Volatile private var activeAudioTrack: AudioTrack? = null
    @Volatile private var prepareStartMs: Long = 0L
    @Volatile private var activeDataSources: List<ChunkedMediaDataSource> = emptyList()
    @Volatile private var hasVideoTrack = true
    @Volatile private var deferredVideoUrl: String? = null
    @Volatile private var isAdaptiveMode = false
    @Volatile private var activeGen = 0
    private var focusRequest: AudioFocusRequest? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (running && !paused) {
                    pausedByFocus = true
                    pauseInternal(abandonFocus = false)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pausedByFocus && running) {
                    pausedByFocus = false
                    resume()
                }
            }
        }
    }

    val currentPositionMs: Long
        get() {
            val pending = lastSeekTargetMs.get()
            if (pending >= 0L) return pending
            if (!running || playbackState == Player.STATE_BUFFERING || bufferingFlag.get() || paused) {
                return frozenPosMs.get().coerceAtLeast(0L)
            }
            val h = nativeHandle
            return if (h != 0L && NativeLunoPlayer.loaded) {
                (NativeLunoPlayer.positionUs(h) / 1000L).coerceAtLeast(0L)
            } else {
                frozenPosMs.get().coerceAtLeast(0L)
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
        if (!enabled) {
            videoResyncPending.set(false)
            videoReadyFlag.set(true)
            maybeEnterReady(activeGen)
        } else if (running) {
            // Jump video straight to the live keyframe next to audio so Music -> Normal shows zero black delay.
            videoResyncPending.set(true)
            val liveUs = currentPositionMs * 1000L
            val lazyUrl = deferredVideoUrl
            if (isAdaptiveMode && lazyUrl != null) {
                deferredVideoUrl = null
                val myGen = activeGen
                val vDs = ChunkedMediaDataSource(
                    appContext, lazyUrl, readAheadBlocks = 10, maxCachedBlocks = 40, tagLabel = "video", prioritizeAudio = false,
                )
                activeDataSources = activeDataSources + vDs
                Thread({ runAdaptiveVideo(myGen, vDs, liveUs) }, "luno-video-$myGen-lazy").start()
            } else if (isAdaptiveMode) {
                videoSeekUs.set(liveUs)
            }
        }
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
        activeGen = myGen
        isAdaptiveMode = audioUrl != null
        deferredVideoUrl = null
        running = true
        paused = false
        pausedByFocus = false
        speed = initialSpeed.coerceIn(0.25f, 3.0f)
        videoEnabled = videoOutputEnabled
        hasVideoTrack = true
        errorFired.set(false)
        endedFired.set(false)
        firstFrameFired.set(false)
        audioReadyFlag.set(false)
        videoReadyFlag.set(!videoOutputEnabled)
        bufferingFlag.set(true)
        videoResyncPending.set(false)
        ttffMs = -1L
        durationMs = 0L
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        frozenPosMs.set(safeStartMs)
        lastSeekTargetMs.set(-1L)
        audioSeekUs.set(-1L)
        videoSeekUs.set(-1L)
        muxedSeekUs.set(-1L)
        prepareStartMs = SystemClock.elapsedRealtime()

        requestAudioFocus()
        if (nativeHandle == 0L) nativeHandle = NativeLunoPlayer.create()
        NativeLunoPlayer.start(nativeHandle, safeStartMs * 1000L, speed)
        NativeLunoPlayer.setBuffering(nativeHandle, true)
        updateState(Player.STATE_BUFFERING, playing = false)

        LogRecorder.i(TAG, "play start: mode=${if (audioUrl != null) "adaptive" else "muxed"} video=$videoOutputEnabled start=${safeStartMs}ms speed=$speed net=NetCache")

        if (audioUrl != null) {
            val aDs = ChunkedMediaDataSource(appContext, audioUrl, readAheadBlocks = 6, maxCachedBlocks = 24, tagLabel = "audio", prioritizeAudio = true)
            if (videoOutputEnabled) {
                val vDs = ChunkedMediaDataSource(appContext, videoUrl, readAheadBlocks = 10, maxCachedBlocks = 40, tagLabel = "video", prioritizeAudio = false)
                activeDataSources = listOf(aDs, vDs)
                Thread({ runAdaptiveAudio(myGen, aDs, safeStartMs * 1000L) }, "luno-audio-$myGen").start()
                Thread({ runAdaptiveVideo(myGen, vDs, safeStartMs * 1000L) }, "luno-video-$myGen").start()
            } else {
                // Music Mode: zero video bandwidth/TLS overhead until user toggles back to Normal Mode.
                deferredVideoUrl = videoUrl
                activeDataSources = listOf(aDs)
                Thread({ runAdaptiveAudio(myGen, aDs, safeStartMs * 1000L) }, "luno-audio-$myGen").start()
            }
        } else {
            val mDs = ChunkedMediaDataSource(appContext, videoUrl, readAheadBlocks = 10, maxCachedBlocks = 40, tagLabel = "muxed", prioritizeAudio = true)
            activeDataSources = listOf(mDs)
            Thread({ runMuxed(myGen, mDs, safeStartMs * 1000L) }, "luno-muxed-$myGen").start()
        }
    }

    fun pause() {
        pausedByFocus = false
        pauseInternal(abandonFocus = true)
    }

    private fun pauseInternal(abandonFocus: Boolean) {
        if (!running || paused) return
        frozenPosMs.set(currentPositionMs)
        paused = true
        NativeLunoPlayer.pause(nativeHandle)
        runCatching { activeAudioTrack?.pause() }
        if (abandonFocus) abandonAudioFocus()
        updateState(playbackState, playing = false)
        synchronized(waitLock) { waitLock.notifyAll() }
    }

    fun resume() {
        if (!running || !paused) return
        paused = false
        pausedByFocus = false
        requestAudioFocus()
        NativeLunoPlayer.resume(nativeHandle)
        if (!bufferingFlag.get()) {
            runCatching {
                activeAudioTrack?.let {
                    it.play()
                    applyTrackSpeed(it, speed)
                }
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
        frozenPosMs.set(clampedMs)
        lastSeekTargetMs.set(clampedMs)
        audioSeekUs.set(targetUs)
        videoSeekUs.set(targetUs)
        muxedSeekUs.set(targetUs)
        endedFired.set(false)
        setBufferingState(true)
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
        pausedByFocus = false
        val prevTrack = activeAudioTrack
        activeAudioTrack = null
        if (prevTrack != null) {
            runCatching { prevTrack.setVolume(0f); prevTrack.pause() }
        }
        val oldDs = activeDataSources
        activeDataSources = emptyList()
        for (ds in oldDs) runCatching { ds.close() }
        abandonAudioFocus()
        durationMs = 0L
        lastSeekTargetMs.set(-1L)
        bufferingFlag.set(true)
        synchronized(waitLock) { waitLock.notifyAll() }
        if (notifyIdle) updateState(Player.STATE_IDLE, playing = false)
    }

    private fun requestAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setOnAudioFocusChangeListener(focusListener)
                    .build().also { focusRequest = it }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusListener)
            }
        }
    }

    private fun isActive(myGen: Int): Boolean = running && generation.get() == myGen

    private fun setBufferingState(isBuffering: Boolean) {
        if (bufferingFlag.getAndSet(isBuffering) == isBuffering) return
        if (isBuffering) {
            if (nativeHandle != 0L) {
                frozenPosMs.set((NativeLunoPlayer.positionUs(nativeHandle) / 1000L).coerceAtLeast(0L))
                NativeLunoPlayer.setBuffering(nativeHandle, true)
            }
            updateState(Player.STATE_BUFFERING, playing = false)
        } else {
            if (nativeHandle != 0L) NativeLunoPlayer.setBuffering(nativeHandle, false)
            updateState(Player.STATE_READY, playing = !paused)
        }
    }

    private fun maybeEnterReady(myGen: Int) {
        if (!isActive(myGen)) return
        val aOk = audioReadyFlag.get()
        val vOk = !videoEnabled || !hasVideoTrack || videoReadyFlag.get()
        if (aOk && vOk) {
            setBufferingState(false)
            fireFirstFrame(myGen)
            synchronized(waitLock) { waitLock.notifyAll() }
        } else if (aOk && !vOk) {
            // If video decoder takes slightly longer than audio, unfreeze after a short 350ms grace so audio never feels stuck.
            mainHandler.postDelayed({
                if (isActive(myGen) && audioReadyFlag.get() && bufferingFlag.get()) {
                    setBufferingState(false)
                    fireFirstFrame(myGen)
                    synchronized(waitLock) { waitLock.notifyAll() }
                }
            }, 350L)
        }
    }

    private fun updateState(state: Int, playing: Boolean) {
        playbackState = state
        isPlaying = playing
        mainHandler.post { listener.onStateChanged(state, playing) }
    }

    private fun fireFirstFrame(myGen: Int) {
        if (!isActive(myGen)) return
        if (firstFrameFired.compareAndSet(false, true)) {
            NativeLunoPlayer.markFirstFrame(nativeHandle, prepareStartMs)
            val dt = (SystemClock.elapsedRealtime() - prepareStartMs).coerceAtLeast(0L)
            ttffMs = dt
            LogRecorder.i(TAG, "first frame / audio ready in ${dt}ms (${badgeText()})")
            mainHandler.post { if (isActive(myGen)) listener.onFirstFrame(dt) }
        }
    }

    private fun fireError(myGen: Int, reason: String) {
        if (generation.get() != myGen) return
        if (errorFired.compareAndSet(false, true)) {
            LogRecorder.w(TAG, "error: $reason (falling back to ExoPlayer)")
            running = false
            synchronized(waitLock) { waitLock.notifyAll() }
            mainHandler.post { if (generation.get() == myGen) listener.onError(reason) }
        }
    }

    private fun fireEnded(myGen: Int) {
        if (!isActive(myGen)) return
        if (endedFired.compareAndSet(false, true)) {
            NativeLunoPlayer.setBuffering(nativeHandle, true)
            updateState(Player.STATE_ENDED, playing = false)
            mainHandler.post { if (isActive(myGen)) listener.onEnded() }
        }
    }

    private fun openExtractor(ds: ChunkedMediaDataSource): MediaExtractor {
        return MediaExtractor().apply { setDataSource(ds) }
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
        val targetBuf = maxOf(minBuf * 2, (sampleRate / 3) * bytesPerFrame)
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
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        ).apply {
            setVolume(if (muted) 0f else 1f)
            play()
            applyTrackSpeed(this, speed)
        }
    }

    private fun applyTrackSpeed(track: AudioTrack, s: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                track.playbackParams = PlaybackParams().setSpeed(s.coerceIn(0.25f, 3.0f)).setPitch(1.0f)
            }
        }
    }

    private fun computeAudioPtsUs(
        track: AudioTrack,
        ts: AudioTimestamp,
        firstPtsUs: Long,
        headBaseline: Long,
        sampleRate: Int,
        lastPtsUs: Long,
    ): Long {
        val rawPts = if (runCatching { track.getTimestamp(ts) }.getOrDefault(false) && ts.framePosition >= headBaseline) {
            val deltaFrames = ts.framePosition - headBaseline
            val ageUs = ((System.nanoTime() - ts.nanoTime) / 1000L).coerceIn(0L, 120_000L)
            firstPtsUs + (deltaFrames * 1_000_000L) / sampleRate + (ageUs * speed).toLong()
        } else {
            val curHead = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val played = (curHead - headBaseline).coerceAtLeast(0L)
            firstPtsUs + (played * 1_000_000L) / sampleRate
        }
        // Keep audio master clock monotonic within normal playback.
        return if (rawPts < lastPtsUs && (lastPtsUs - rawPts) < 250_000L) lastPtsUs else rawPts
    }

    private fun waitWhilePaused(myGen: Int) {
        synchronized(waitLock) {
            while (isActive(myGen) && paused && audioSeekUs.get() < 0L && videoSeekUs.get() < 0L && muxedSeekUs.get() < 0L) {
                try { waitLock.wait(80L) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun runAdaptiveAudio(myGen: Int, dataSource: ChunkedMediaDataSource, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var ext: MediaExtractor? = null
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            ext = openExtractor(dataSource)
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
            val ts = AudioTimestamp()
            var inputEos = false
            var writtenFrames = 0L
            var headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            var firstPtsUs = -1L
            var lastPtsUs = startUs.coerceAtLeast(0L)
            var lastOutputAtMs = SystemClock.elapsedRealtime()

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
                    lastPtsUs = seekTarget
                    inputEos = false
                    audioReadyFlag.set(false)
                    lastOutputAtMs = SystemClock.elapsedRealtime()
                    if (!paused) {
                        curTrack.play()
                        applyTrackSpeed(curTrack, speed)
                    }
                    lastSeekTargetMs.set(-1L)
                }

                if (paused) {
                    waitWhilePaused(myGen)
                    lastOutputAtMs = SystemClock.elapsedRealtime()
                    continue
                }

                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(5_000L)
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

                val outIdx = codec.dequeueOutputBuffer(info, 5_000L)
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
                        if (outBuf != null && info.size > 0 && !paused) {
                            if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs.coerceAtLeast(0L)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            val writtenBytes = curTrack.write(outBuf, info.size, AudioTrack.WRITE_BLOCKING)
                            if (writtenBytes > 0) {
                                lastOutputAtMs = SystemClock.elapsedRealtime()
                                writtenFrames += writtenBytes / bytesPerFrame
                                val curHead = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                val played = (curHead - headBaseline).coerceAtLeast(0L)
                                val queued = (writtenFrames - played).coerceAtLeast(0L)
                                val audioPtsUs = computeAudioPtsUs(curTrack, ts, firstPtsUs, headBaseline, sampleRate, lastPtsUs)
                                lastPtsUs = audioPtsUs
                                NativeLunoPlayer.syncAudio(nativeHandle, audioPtsUs, queued, sampleRate)
                                frozenPosMs.set(audioPtsUs / 1000L)
                                if (audioReadyFlag.compareAndSet(false, true)) {
                                    maybeEnterReady(myGen)
                                } else if (bufferingFlag.get() && (!videoEnabled || !hasVideoTrack || videoReadyFlag.get())) {
                                    setBufferingState(false)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            val dur = durationMs
                            val pos = lastPtsUs / 1000L
                            if (looping && isActive(myGen)) {
                                seekTo(0L)
                            } else if (dur > 10_000L && pos < dur - 5_000L) {
                                fireError(myGen, "audio ended early at ${pos}ms of ${dur}ms")
                                break
                            } else {
                                fireEnded(myGen)
                                break
                            }
                        }
                    }
                    else -> {
                        // Match ExoPlayer DefaultAudioSink: never trip buffering while hardware AudioTrack still holds PCM.
                        val curHead = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        val played = (curHead - headBaseline).coerceAtLeast(0L)
                        val queued = (writtenFrames - played).coerceAtLeast(0L)
                        if (!inputEos && audioReadyFlag.get() && !bufferingFlag.get() && queued <= 0L &&
                            SystemClock.elapsedRealtime() - lastOutputAtMs > 500L
                        ) {
                            NativeLunoPlayer.recordUnderrun(nativeHandle)
                            setBufferingState(true)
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
            runCatching { dataSource.close() }
        }
    }

    private fun runAdaptiveVideo(myGen: Int, dataSource: ChunkedMediaDataSource, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var ext: MediaExtractor? = null
        var codec: MediaCodec? = null
        try {
            val waitUntil = SystemClock.elapsedRealtime() + 800L
            while (isActive(myGen) && videoEnabled && surface == null && SystemClock.elapsedRealtime() < waitUntil) {
                synchronized(waitLock) { try { waitLock.wait(25L) } catch (_: InterruptedException) { return } }
            }
            if (!isActive(myGen)) return

            ext = openExtractor(dataSource)
            val videoTrack = findTrack(ext, "video/")
            if (videoTrack == null) {
                hasVideoTrack = false
                videoReadyFlag.set(true)
                maybeEnterReady(myGen)
                return
            }
            val (idx, fmt) = videoTrack
            ext.selectTrack(idx)
            updateDurationFromFormat(fmt)
            reportVideoSize(myGen, fmt)
            if (startUs > 0L) ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("Missing video mime")
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var boundSurface: Surface? = null
            var renderedFirst = false
            var pendingOutIdx = -1
            var pendingOutPtsUs = 0L
            var pendingHeldSinceMs = 0L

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
                            pendingOutIdx = -1
                            pendingHeldSinceMs = 0L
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
                renderedFirst = false
                pendingOutIdx = -1
                pendingHeldSinceMs = 0L
                return true
            }

            while (isActive(myGen)) {
                val seekTarget = videoSeekUs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    if (pendingOutIdx >= 0) {
                        runCatching { codec?.releaseOutputBuffer(pendingOutIdx, false) }
                        pendingOutIdx = -1
                        pendingHeldSinceMs = 0L
                    }
                    ext.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    runCatching { codec?.flush() }
                    inputEos = false
                    renderedFirst = false
                    videoReadyFlag.set(false)
                }

                if (paused || !videoEnabled || surface == null || surface?.isValid != true) {
                    synchronized(waitLock) { try { waitLock.wait(40L) } catch (_: InterruptedException) { break } }
                    continue
                }

                if (!ensureCodec()) continue
                val c = codec ?: continue

                // If a frame was held (>50ms ahead of audio), retry VSYNC scheduling; force-render after 400ms so video never freezes.
                if (pendingOutIdx >= 0) {
                    val heldLong = pendingHeldSinceMs > 0L && (SystemClock.elapsedRealtime() - pendingHeldSinceMs) > 400L
                    if (heldLong && !bufferingFlag.get()) {
                        c.releaseOutputBuffer(pendingOutIdx, System.nanoTime())
                        pendingOutIdx = -1
                        pendingHeldSinceMs = 0L
                    } else {
                        val renderNs = NativeLunoPlayer.renderTimeNs(nativeHandle, pendingOutPtsUs, false, System.nanoTime())
                        when {
                            renderNs == NativeLunoPlayer.FRAME_DROP -> {
                                c.releaseOutputBuffer(pendingOutIdx, false)
                                pendingOutIdx = -1
                                pendingHeldSinceMs = 0L
                            }
                            renderNs == NativeLunoPlayer.FRAME_WAIT -> {
                                synchronized(waitLock) { try { waitLock.wait(10L) } catch (_: InterruptedException) { break } }
                            }
                            else -> {
                                c.releaseOutputBuffer(pendingOutIdx, renderNs)
                                pendingOutIdx = -1
                                pendingHeldSinceMs = 0L
                            }
                        }
                    }
                }

                if (!inputEos) {
                    val inIdx = c.dequeueInputBuffer(4_000L)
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

                if (pendingOutIdx >= 0) continue

                val outIdx = c.dequeueOutputBuffer(info, 4_000L)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportVideoSize(myGen, c.outputFormat)
                    outIdx >= 0 -> {
                        val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                        val first = !renderedFirst
                        val renderNs = NativeLunoPlayer.renderTimeNs(nativeHandle, ptsUs, first, System.nanoTime())
                        when {
                            first -> {
                                c.releaseOutputBuffer(outIdx, System.nanoTime())
                                renderedFirst = true
                                videoReadyFlag.set(true)
                                maybeEnterReady(myGen)
                                if (videoResyncPending.getAndSet(false)) {
                                    mainHandler.post { if (isActive(myGen)) listener.onVideoResynced() }
                                }
                            }
                            renderNs == NativeLunoPlayer.FRAME_DROP -> c.releaseOutputBuffer(outIdx, false)
                            renderNs == NativeLunoPlayer.FRAME_WAIT -> {
                                pendingOutIdx = outIdx
                                pendingOutPtsUs = ptsUs
                                pendingHeldSinceMs = SystemClock.elapsedRealtime()
                                synchronized(waitLock) { try { waitLock.wait(10L) } catch (_: InterruptedException) { break } }
                            }
                            else -> c.releaseOutputBuffer(outIdx, renderNs)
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
            runCatching { dataSource.close() }
        }
    }

    // Muxed MP4 single-connection fast path using ChunkedMediaDataSource + VSYNC video rendering.
    private fun runMuxed(myGen: Int, dataSource: ChunkedMediaDataSource, startUs: Long) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        var ext: MediaExtractor? = null
        var audioCodec: MediaCodec? = null
        var videoCodec: MediaCodec? = null
        var track: AudioTrack? = null
        var audioDrain: Thread? = null
        var videoDrain: Thread? = null
        val localRunning = AtomicBoolean(true)
        try {
            ext = openExtractor(dataSource)
            val audioPair = findTrack(ext, "audio/")
            val videoPair = findTrack(ext, "video/")
            if (audioPair == null && videoPair == null) {
                throw IllegalStateException("No audio or video tracks")
            }
            hasVideoTrack = videoPair != null
            if (videoPair == null) videoReadyFlag.set(true)
            if (audioPair == null) audioReadyFlag.set(true)

            audioPair?.second?.let { updateDurationFromFormat(it) }
            videoPair?.second?.let { updateDurationFromFormat(it); reportVideoSize(myGen, it) }

            val audioIdx = audioPair?.first ?: -1
            val videoIdx = videoPair?.first ?: -1
            if (audioIdx >= 0) ext.selectTrack(audioIdx)
            if (videoIdx >= 0 && videoEnabled) ext.selectTrack(videoIdx)
            if (startUs > 0L) ext.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val audioReset = AtomicBoolean(false)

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
                    val ts = AudioTimestamp()
                    var writtenFrames = 0L
                    var headBaseline = at.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    var firstPtsUs = -1L
                    var lastPtsUs = startUs.coerceAtLeast(0L)
                    var curTrack = at
                    while (isActive(myGen) && localRunning.get()) {
                        if (audioReset.getAndSet(false)) {
                            runCatching { curTrack.pause(); curTrack.flush() }
                            headBaseline = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                            writtenFrames = 0L
                            firstPtsUs = -1L
                            lastPtsUs = frozenPosMs.get() * 1000L
                            audioReadyFlag.set(false)
                            if (!paused) runCatching { curTrack.play(); applyTrackSpeed(curTrack, speed) }
                        }
                        if (paused) { waitWhilePaused(myGen); continue }
                        val outIdx = try { ac.dequeueOutputBuffer(info, 5_000L) } catch (_: Throwable) { break }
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
                                        val curHead = curTrack.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                                        val played = (curHead - headBaseline).coerceAtLeast(0L)
                                        val queued = (writtenFrames - played).coerceAtLeast(0L)
                                        val pts = computeAudioPtsUs(curTrack, ts, firstPtsUs, headBaseline, sampleRate, lastPtsUs)
                                        lastPtsUs = pts
                                        NativeLunoPlayer.syncAudio(nativeHandle, pts, queued, sampleRate)
                                        frozenPosMs.set(pts / 1000L)
                                        if (audioReadyFlag.compareAndSet(false, true)) {
                                            maybeEnterReady(myGen)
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
                        var renderedFirst = false
                        var pendingOutIdx = -1
                        var pendingOutPtsUs = 0L
                        var pendingHeldSinceMs = 0L
                        while (isActive(myGen) && localRunning.get()) {
                            if (surfaceDirty.getAndSet(false)) {
                                val next = surface
                                if (next != null && next.isValid && next !== boundSurface && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    runCatching { vc.setOutputSurface(next); boundSurface = next }
                                }
                            }
                            if (paused) { waitWhilePaused(myGen); continue }
                            if (!videoEnabled) {
                                renderedFirst = false
                                synchronized(waitLock) { try { waitLock.wait(60L) } catch (_: InterruptedException) { break } }
                                continue
                            }
                            if (pendingOutIdx >= 0) {
                                val heldLong = pendingHeldSinceMs > 0L && (SystemClock.elapsedRealtime() - pendingHeldSinceMs) > 400L
                                if (heldLong && !bufferingFlag.get()) {
                                    runCatching { vc.releaseOutputBuffer(pendingOutIdx, System.nanoTime()) }
                                    pendingOutIdx = -1
                                    pendingHeldSinceMs = 0L
                                } else {
                                    val rNs = NativeLunoPlayer.renderTimeNs(nativeHandle, pendingOutPtsUs, false, System.nanoTime())
                                    when {
                                        rNs == NativeLunoPlayer.FRAME_DROP -> {
                                            runCatching { vc.releaseOutputBuffer(pendingOutIdx, false) }
                                            pendingOutIdx = -1; pendingHeldSinceMs = 0L
                                        }
                                        rNs == NativeLunoPlayer.FRAME_WAIT -> {
                                            synchronized(waitLock) { try { waitLock.wait(10L) } catch (_: InterruptedException) { break } }
                                            continue
                                        }
                                        else -> {
                                            runCatching { vc.releaseOutputBuffer(pendingOutIdx, rNs) }
                                            pendingOutIdx = -1; pendingHeldSinceMs = 0L
                                        }
                                    }
                                }
                            }
                            val outIdx = try { vc.dequeueOutputBuffer(info, 5_000L) } catch (_: Throwable) { break }
                            when {
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> reportVideoSize(myGen, vc.outputFormat)
                                outIdx >= 0 -> {
                                    val ptsUs = info.presentationTimeUs.coerceAtLeast(0L)
                                    val first = !renderedFirst
                                    val rNs = NativeLunoPlayer.renderTimeNs(nativeHandle, ptsUs, first, System.nanoTime())
                                    when {
                                        first -> {
                                            runCatching { vc.releaseOutputBuffer(outIdx, System.nanoTime()) }
                                            renderedFirst = true
                                            videoReadyFlag.set(true)
                                            maybeEnterReady(myGen)
                                            if (videoResyncPending.getAndSet(false)) {
                                                mainHandler.post { if (isActive(myGen)) listener.onVideoResynced() }
                                            }
                                        }
                                        rNs == NativeLunoPlayer.FRAME_DROP -> runCatching { vc.releaseOutputBuffer(outIdx, false) }
                                        rNs == NativeLunoPlayer.FRAME_WAIT -> {
                                            pendingOutIdx = outIdx; pendingOutPtsUs = ptsUs
                                            pendingHeldSinceMs = SystemClock.elapsedRealtime()
                                        }
                                        else -> runCatching { vc.releaseOutputBuffer(outIdx, rNs) }
                                    }
                                    if (audioPair == null && (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                        if (looping && isActive(myGen)) seekTo(0L) else fireEnded(myGen)
                                    }
                                }
                            }
                        }
                    }, "luno-mux-v-$myGen").also { it.start() }
                } else {
                    videoReadyFlag.set(true)
                }
            }

            var lastVideoSelected = videoEnabled && videoCodec != null
            var awaitVideoSyncFrame = false
            var eosSent = false
            while (isActive(myGen)) {
                val seekTarget = muxedSeekUs.getAndSet(-1L)
                if (seekTarget >= 0L) {
                    ext.seekTo(seekTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    runCatching { audioCodec?.flush() }
                    runCatching { videoCodec?.flush() }
                    awaitVideoSyncFrame = false
                    audioReset.set(true)
                    eosSent = false
                    lastSeekTargetMs.set(-1L)
                }

                val wantVideo = videoEnabled && videoCodec != null
                if (videoIdx >= 0 && wantVideo != lastVideoSelected) {
                    if (wantVideo) {
                        ext.selectTrack(videoIdx)
                        runCatching { videoCodec?.flush() }
                        awaitVideoSyncFrame = true
                    } else {
                        ext.unselectTrack(videoIdx)
                    }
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
                if (sampleTrack == videoIdx && awaitVideoSyncFrame) {
                    if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) == 0) {
                        ext.advance()
                        continue
                    }
                    awaitVideoSyncFrame = false
                }
                val inIdx = targetCodec.dequeueInputBuffer(8_000L)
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
            runCatching { dataSource.close() }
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
