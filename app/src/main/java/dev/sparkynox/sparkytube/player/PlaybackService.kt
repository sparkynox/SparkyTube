package dev.sparkynox.sparkytube.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.collect.ImmutableList
import dev.sparkynox.sparkytube.fx.LunoAudioProcessor
import dev.sparkynox.sparkytube.fx.LunoFx
import dev.sparkynox.sparkytube.fx.LunoVideoFx
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.NativeNet
import dev.sparkynox.sparkytube.net.NetCache
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import dev.sparkynox.sparkytube.widget.NowPlayingWidget

/**
 * Foreground media service backing ExoPlayer (Media3). Gives SparkyTube:
 *  - Real background playback (screen off / app backgrounded)
 *  - System notification with title, play/pause, next/previous controls
 *  - Deep forward buffering + back buffer for instant scrubbing and slow-network resilience
 *  - Seamless dual-player quality/audio switching (buffer the new quality ahead while the current
 *    one keeps playing uninterrupted, then hand off at the target keyframe without a 1-3s stall).
 */
class PlaybackService : MediaSessionService() {

    companion object {
        /** Bundle key MainActivity uses to smuggle an adaptive-stream's
         * audio-only URL through a MediaItem, since MediaController can only
         * carry a MediaItem (not a raw MediaSource) across the session
         * boundary. See buildMediaSourceFactory() below for the other half. */
        const val EXTRA_AUDIO_URL = "sparkytube_audio_url"

        private val AUDIO_ATTRS: AudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        private val mainHandler = Handler(Looper.getMainLooper())

        /** The service's active player while the service lives (main thread only). */
        @Volatile var currentPlayer: ExoPlayer? = null

        @Volatile private var instance: PlaybackService? = null

        /** Set once if the device refuses a second simultaneous hardware codec (e.g. tight budget SoCs). */
        @Volatile private var dualDecoderBlocked = false

        @Volatile private var codecsWarmed = false

        // Keeps the foreground notification pinned while resolving next video or buffering on slow networks.
        @Volatile var isResolvingNext = false
            private set

        // True only in the gap before playOnController sets the new MediaItem, preventing stray play() on the finished video.
        @Volatile var isWaitingForNextResolve = false

        // True from the moment playback or resolution starts until stopNativePlayback() explicitly ends the session.
        // Prevents Android from killing Music Mode / background autoplay during STATE_ENDED, STATE_IDLE, buffering, or slow network retries.
        @Volatile var keepAlive = false
            private set

        @Volatile var pendingTitle: String = ""
        @Volatile var pendingStatus: String = ""

        fun setKeepAlive(alive: Boolean) {
            keepAlive = alive
            if (alive) {
                instance?.let { svc ->
                    mainHandler.post {
                        if (svc.shouldStayForeground()) svc.repinCurrentNotification()
                    }
                }
            }
        }

        fun notePendingNotification(title: String, status: String) {
            if (title.isNotBlank()) pendingTitle = title
            if (status.isNotBlank()) pendingStatus = status
        }

        fun setResolvingNext(resolving: Boolean) {
            isResolvingNext = resolving
            if (resolving) {
                keepAlive = true
                instance?.let { svc ->
                    mainHandler.post { svc.ensureForegroundNotification() }
                }
            } else {
                isWaitingForNextResolve = false
                instance?.let { svc ->
                    mainHandler.post {
                        val p = svc.player
                        val session = svc.mediaSession
                        if (session != null && p != null && svc.hasReadyOrBufferingMedia(p)) {
                            svc.fallbackFgActive = false
                            svc.onUpdateNotification(session, true)
                        } else if (!svc.shouldStayForeground() && svc.fallbackFgActive) {
                            svc.fallbackFgActive = false
                            runCatching { ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                        }
                    }
                }
            }
        }

        /** Explicitly ends the playback foreground session (only when the user closes playback / panic wipe). */
        fun stopSession() {
            keepAlive = false
            isResolvingNext = false
            isWaitingForNextResolve = false
            pendingTitle = ""
            pendingStatus = ""
            instance?.let { svc ->
                val drop = {
                    svc.cancelPendingRepin()
                    svc.lastMediaNotification = null
                    if (!svc.shouldStayForeground()) {
                        svc.fallbackFgActive = false
                        runCatching { ServiceCompat.stopForeground(svc, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) drop() else mainHandler.post { drop() }
            }
        }

        // set by MainActivity, the notification / lock screen Next and Previous buttons end up here
        var onSkipNext: (() -> Unit)? = null
        var onSkipPrevious: (() -> Unit)? = null

        /** Elapsed realtime of the last SeamlessSwitch handoff (used to spot GPU setOutputSurface rejections). */
        @Volatile var lastSeamlessSwapAtMs: Long = 0L
            private set

        fun disableSeamlessSwitchForSession(reason: String) {
            if (!dualDecoderBlocked) {
                dualDecoderBlocked = true
                LogRecorder.w("SeamlessSwitch", "disabled for session: $reason")
            }
        }

        fun isSeamlessBlocked(): Boolean = dualDecoderBlocked

        // set by MainActivity so PlayerView rebinds cleanly onto the newly promoted ExoPlayer instance
        var onPlayerSwapped: (() -> Unit)? = null

        fun cancelPendingSwitch() {
            val run = { instance?.cancelPendingSwitchInternal() }
            if (Looper.myLooper() == Looper.getMainLooper()) run() else mainHandler.post { run() }
        }

        /**
         * Prepares [mediaItem] on a muted standby ExoPlayer slightly ahead of the active playhead so
         * playback never pauses or flashes black while switching quality or audio tracks.
         *
         * - [onSwitched] fires after atomic handoff to the new player.
         * - [onFallback] fires if dual-player switching cannot run (caller can fall back to cache-warm + swap)
         *   and is skipped when [allowRestartFallback] is false.
         * - [onFailed] fires with the HTTP status (or 0 for timeout) when the current stream should stay playing.
         */
        fun switchQualitySeamless(
            mediaItem: MediaItem,
            allowRestartFallback: Boolean,
            onSwitched: () -> Unit,
            onFallback: () -> Unit,
            onFailed: (httpCode: Int) -> Unit,
        ) {
            val start = {
                val svc = instance
                if (svc == null) {
                    if (allowRestartFallback) onFallback() else onFailed(0)
                } else {
                    svc.startSeamlessSwitch(mediaItem, allowRestartFallback, onSwitched, onFallback, onFailed)
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) start() else mainHandler.post { start() }
        }
    }

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var standbyPlayer: ExoPlayer? = null
    private var switchSeq = 0
    private var switchPollRunnable: Runnable? = null
    private val retiringPlayers = mutableListOf<ExoPlayer>()

    @Volatile private var lastMediaNotification: Notification? = null
    private var repinRunnable: Runnable? = null

    private fun cancelPendingRepin() {
        repinRunnable?.let { mainHandler.removeCallbacks(it) }
        repinRunnable = null
    }

    private fun repinCurrentNotification(): Boolean {
        val n = lastMediaNotification ?: return ensureForegroundNotification()
        return try {
            if (shouldStayForeground()) {
                n.flags = n.flags or Notification.FLAG_ONGOING_EVENT
            }
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                n,
                fgType,
            )
            fallbackFgActive = false
            true
        } catch (t: Throwable) {
            LogRecorder.w("Player", "repin startForeground failed: ${t.javaClass.simpleName}")
            ensureForegroundNotification()
        }
    }

    private fun repinForegroundSoon() {
        cancelPendingRepin()
        val r = Runnable {
            repinRunnable = null
            if (shouldStayForeground()) repinCurrentNotification()
        }
        repinRunnable = r
        mainHandler.postDelayed(r, 120L)
    }

    private val widgetListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = NowPlayingWidget.refresh(this@PlaybackService)
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            NowPlayingWidget.refresh(this@PlaybackService)
            if (!playWhenReady && shouldStayForeground()) {
                // Re-assert foreground priority after pause so heavy foreground apps (e.g. games)
                // cannot trigger LMK to kill the paused playback process.
                repinForegroundSoon()
            }
        }
        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) = NowPlayingWidget.refresh(this@PlaybackService)
    }

    private val noopErrorListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            // MainActivity's MediaController-side listener owns recovery / retries / fallbacks.
        }
    }

    private val exoPerfListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            LogRecorder.i("ExoPerf", "decoder=$decoderName init=${initializationDurationMs}ms")
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            val fps = if (format.frameRate > 0f) String.format("%.1f", format.frameRate) else "?"
            LogRecorder.i(
                "ExoPerf",
                "format=${format.sampleMimeType} codec=${format.codecs ?: "?"} ${format.width}x${format.height}@${fps}fps"
            )
        }

        override fun onDroppedVideoFrames(
            eventTime: AnalyticsListener.EventTime,
            droppedFrames: Int,
            elapsedMs: Long,
        ) {
            if (droppedFrames >= 15) {
                LogRecorder.w("ExoPerf", "dropped $droppedFrames frames in ${elapsedMs}ms")
            }
        }
    }

    private fun buildLoadControl(): DefaultLoadControl {
        val lowRam = SettingsPrefs.isLowRamHardware(this)
        val lite = SettingsPrefs.isLiteMotionEnabled(this)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                // Leaner cushions on <=2.5 GB phones (e.g. Redmi 6A) keep decoder RAM free while still avoiding stalls.
                /* minBufferMs = */ when {
                    lowRam -> 15_000
                    lite -> 20_000
                    else -> 35_000
                },
                /* maxBufferMs = */ when {
                    lowRam -> 40_000
                    lite -> 50_000
                    else -> 90_000
                },
                /* bufferForPlaybackMs = */ when {
                    lowRam -> 500
                    lite -> 650
                    else -> 450
                },
                /* bufferForPlaybackAfterRebufferMs = */ 2_000,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .setTargetBufferBytes(
                when {
                    lowRam -> 12 * 1024 * 1024
                    lite -> 16 * 1024 * 1024
                    else -> 32 * 1024 * 1024
                }
            )
            .setBackBuffer(
                when {
                    lowRam -> 8_000
                    lite -> 15_000
                    else -> 30_000
                },
                true
            )
            .build()
    }

    private fun createExoPlayer(handleAudioFocus: Boolean): ExoPlayer {
        val lowRam = SettingsPrefs.isLowRamHardware(this)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink? {
                val pcmBuffer = DefaultAudioTrackBufferSizeProvider.Builder()
                    .setMinPcmBufferDurationUs(600_000)
                    .setMaxPcmBufferDurationUs(1_200_000)
                    .build()
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioTrackBufferSizeProvider(pcmBuffer)
                    .setAudioProcessors(arrayOf(LunoAudioProcessor()))
                    .build()
            }
        }
        renderers.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
        renderers.setEnableDecoderFallback(true)
        renderers.setAllowedVideoJoiningTimeMs(if (lowRam) 1_500L else 3_000L)
        // Async queueing helps API 24-30 Qualcomm/Exynos devices, but can jitter on older MediaTek OMX (e.g. Helio A22).
        if (!lowRam && !VideoCodecHelper.isLegacyMediaTek()) {
            renderers.forceEnableMediaCodecAsynchronousQueueing()
        }

        val trackSelector = DefaultTrackSelector(this).apply {
            setParameters(
                buildUponParameters()
                    .setPreferredVideoMimeTypes(*VideoCodecHelper.preferredMimeOrder(this@PlaybackService))
                    .apply {
                        if (lowRam) {
                            setMaxVideoFrameRate(30)
                            setExceedVideoConstraintsIfNecessary(true)
                            setExceedRendererCapabilitiesIfNecessary(false)
                        }
                    }
            )
        }

        return ExoPlayer.Builder(this, renderers)
            .setTrackSelector(trackSelector)
            // weak phones miss the 2s default while the CPU is busy extracting
            .setDetachSurfaceTimeoutMs(6_000)
            .setReleaseTimeoutMs(3_000)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(AUDIO_ATTRS, handleAudioFocus)
            .setLoadControl(buildLoadControl())
            .setUseLazyPreparation(false)
            .setMediaSourceFactory(buildMediaSourceFactory())
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
            .also { it.setSeekParameters(SeekParameters.CLOSEST_SYNC) }
    }

    private fun attachPlayerHooks(exo: ExoPlayer) {
        exo.addListener(noopErrorListener)
        exo.addListener(widgetListener)
        exo.addAnalyticsListener(exoPerfListener)
        LunoVideoFx.attach(exo)
        LunoFx.speedHook = { speed, pitch ->
            exo.playbackParameters = PlaybackParameters(speed, pitch)
        }
    }

    private fun detachPlayerHooks(exo: ExoPlayer) {
        exo.removeAnalyticsListener(exoPerfListener)
        exo.removeListener(widgetListener)
        exo.removeListener(noopErrorListener)
        LunoVideoFx.detach()
    }

    // single-video playback has no real queue inside ExoPlayer, so the skip buttons are handed to the app
    private fun wrapSkipPlayer(exo: ExoPlayer): Player = object : ForwardingPlayer(exo) {
        private val skipCommands = setOf(
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )

        override fun getAvailableCommands(): Player.Commands {
            val b = super.getAvailableCommands().buildUpon()
            skipCommands.forEach { b.add(it) }
            return b.build()
        }

        override fun isCommandAvailable(command: Int) = command in skipCommands || super.isCommandAvailable(command)
        override fun play() {
            if (isWaitingForNextResolve) return
            super.play()
        }
        override fun seekToNext() { onSkipNext?.invoke() }
        override fun seekToNextMediaItem() { onSkipNext?.invoke() }
        override fun seekToPrevious() { onSkipPrevious?.invoke() }
        override fun seekToPreviousMediaItem() { onSkipPrevious?.invoke() }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        NetCache.init(this)
        LunoFx.init(this)
        LunoVideoFx.init(this)
        if (SettingsPrefs.isLowRamHardware(this)) {
            disableSeamlessSwitchForSession("low-RAM hardware")
        }

        // Android 12+ can refuse a late foreground start (slow resolve, app already in background). log it, don't die
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                LogRecorder.w("Player", "foreground start refused by Android")
            }
        })

        val exoPlayer = createExoPlayer(handleAudioFocus = true)
        player = exoPlayer
        currentPlayer = exoPlayer
        attachPlayerHooks(exoPlayer)

        val openAppIntent = Intent(this, dev.sparkynox.sparkytube.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        val sessionActivityPendingIntent = android.app.PendingIntent.getActivity(this, 0, openAppIntent, piFlags)

        mediaSession = MediaSession.Builder(this, wrapSkipPlayer(exoPlayer))
            .setSessionActivity(sessionActivityPendingIntent)
            .setBitmapLoader(thumbs)
            .build()

        val baseProvider = DefaultMediaNotificationProvider.Builder(this).build()
        setMediaNotificationProvider(object : MediaNotification.Provider {
            override fun createNotification(
                mediaSession: MediaSession,
                customLayout: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                val wrappedCallback = MediaNotification.Provider.Callback { updated ->
                    if (shouldStayForeground()) {
                        updated.notification.flags = updated.notification.flags or Notification.FLAG_ONGOING_EVENT
                    }
                    lastMediaNotification = updated.notification
                    onNotificationChangedCallback.onNotificationChanged(updated)
                }
                val mn = baseProvider.createNotification(mediaSession, customLayout, actionFactory, wrappedCallback)
                if (shouldStayForeground()) {
                    mn.notification.flags = mn.notification.flags or Notification.FLAG_ONGOING_EVENT
                }
                lastMediaNotification = mn.notification
                return mn
            }

            override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean =
                baseProvider.handleCustomCommand(session, action, extras)
        })
        // Warm Android's MediaCodecList + Media3's decoder info cache off the main thread so the first play skips codec lookup delay without keeping unused hardware decoders in RAM.
        mainHandler.postDelayed({ warmCodecCache() }, 300L)
    }

    private fun warmCodecCache() {
        if (codecsWarmed) return
        codecsWarmed = true
        Thread({
            for (mime in arrayOf(
                MimeTypes.VIDEO_H264,
                MimeTypes.VIDEO_VP9,
                MimeTypes.AUDIO_AAC,
                MimeTypes.AUDIO_OPUS,
            )) {
                runCatching { MediaCodecSelector.DEFAULT.getDecoderInfos(mime, false, false) }
            }
        }, "exo-codec-warm").apply {
            isDaemon = true
            start()
        }
    }

    private fun cancelPendingSwitchInternal() {
        switchSeq++
        switchPollRunnable?.let { mainHandler.removeCallbacks(it) }
        switchPollRunnable = null
        standbyPlayer?.let { p ->
            standbyPlayer = null
            runCatching { p.stop(); p.release() }
        }
    }

    private fun isDecoderInitError(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED
        ) return true
        val msg = generateSequence<Throwable>(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return msg.contains("NO_MORE_CODECS", ignoreCase = true) ||
            msg.contains("insufficient resource", ignoreCase = true) ||
            (msg.contains("MediaCodec", ignoreCase = true) && msg.contains("resource", ignoreCase = true))
    }

    private fun httpCodeOf(error: PlaybackException): Int? {
        return generateSequence<Throwable>(error) { it.cause }
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()
            ?.responseCode
    }

    private fun startSeamlessSwitch(
        mediaItem: MediaItem,
        allowRestartFallback: Boolean,
        onSwitched: () -> Unit,
        onFallback: () -> Unit,
        onFailed: (httpCode: Int) -> Unit,
    ) {
        val active = player
        val session = mediaSession
        if (active == null || session == null || dualDecoderBlocked) {
            if (allowRestartFallback) onFallback() else onFailed(0)
            return
        }
        val dur = active.duration
        val activePos = active.currentPosition.coerceAtLeast(0L)
        if (active.playbackState != Player.STATE_READY || !active.isPlaying || active.isCurrentMediaItemLive ||
            (dur != C.TIME_UNSET && dur > 0L && activePos >= dur - 4_000L)
        ) {
            if (allowRestartFallback) onFallback() else onFailed(0)
            return
        }

        cancelPendingSwitchInternal()
        val seq = switchSeq
        val bps = NativeNet.bytesPerSecond()
        val slowNet = bps in 1..250_000L
        val leadMs = if (slowNet) 3_000L else 1_800L
        val maxStart = if (dur != C.TIME_UNSET && dur > 0L) (dur - 2_500L).coerceAtLeast(0L) else Long.MAX_VALUE
        val targetStart = minOf(activePos + leadMs, maxStart)
        val initialAPos = activePos
        val deadlineMs = SystemClock.elapsedRealtime() + if (slowNet) 18_000L else 14_000L
        var reseekCount = 0
        var standbyError: PlaybackException? = null

        val standby = try {
            createExoPlayer(handleAudioFocus = false)
        } catch (t: Throwable) {
            LogRecorder.w("SeamlessSwitch", "couldn't create standby player", t)
            dualDecoderBlocked = true
            if (allowRestartFallback) onFallback() else onFailed(0)
            return
        }
        standbyPlayer = standby

        standby.volume = 0f
        standby.repeatMode = active.repeatMode
        standby.playbackParameters = active.playbackParameters
        standby.trackSelectionParameters = active.trackSelectionParameters
        standby.playWhenReady = false

        var checkRunnable: Runnable? = null
        val standbyListener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                standbyError = error
                checkRunnable?.let {
                    mainHandler.removeCallbacks(it)
                    mainHandler.post(it)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    checkRunnable?.let {
                        mainHandler.removeCallbacks(it)
                        mainHandler.post(it)
                    }
                }
            }
        }
        standby.addListener(standbyListener)

        LogRecorder.d("SeamlessSwitch", "prebuffer standby at ${targetStart}ms (playhead=${activePos}ms, lead=${leadMs}ms, net=${bps / 1024} KB/s)")
        standby.setMediaItem(mediaItem, targetStart)
        standby.prepare()

        val minStandbyAheadMs = if (slowNet) 1_200L else 2_000L

        val runner = object : Runnable {
            override fun run() {
                if (seq != switchSeq || player !== active || standbyPlayer !== standby) return

                val err = standbyError
                if (err != null) {
                    standby.removeListener(standbyListener)
                    cancelPendingSwitchInternal()
                    val code = httpCodeOf(err)
                    if (code != null && code in intArrayOf(403, 410, 429)) {
                        LogRecorder.w("SeamlessSwitch", "standby refused (HTTP $code), keeping current quality")
                        onFailed(code)
                        return
                    }
                    if (isDecoderInitError(err)) {
                        dualDecoderBlocked = true
                        LogRecorder.w("SeamlessSwitch", "dual hardware decoder unavailable, using fallback for this session")
                    } else {
                        LogRecorder.w("SeamlessSwitch", "standby error (${err.errorCodeName})")
                    }
                    if (allowRestartFallback) onFallback() else onFailed(0)
                    return
                }

                if (!active.playWhenReady || active.playbackState == Player.STATE_ENDED || active.playbackState == Player.STATE_IDLE) {
                    standby.removeListener(standbyListener)
                    cancelPendingSwitchInternal()
                    return
                }

                val aPos = active.currentPosition.coerceAtLeast(0L)
                // User scrubbed backwards while standby was warming up — cancel silently so seek wins.
                if (aPos + 1_500L < initialAPos) {
                    standby.removeListener(standbyListener)
                    cancelPendingSwitchInternal()
                    return
                }

                if (SystemClock.elapsedRealtime() > deadlineMs) {
                    standby.removeListener(standbyListener)
                    cancelPendingSwitchInternal()
                    LogRecorder.w("SeamlessSwitch", "standby timed out; ${if (allowRestartFallback) "falling back" else "keeping current quality"}")
                    if (allowRestartFallback) onFallback() else onFailed(0)
                    return
                }

                if (standby.playbackState == Player.STATE_READY) {
                    val bPos = standby.currentPosition.coerceAtLeast(0L)
                    val sDur = standby.duration
                    val standbyAhead = (standby.bufferedPosition - bPos).coerceAtLeast(0L)
                    val nearEnd = sDur != C.TIME_UNSET && sDur > 0L && standby.bufferedPosition >= sDur - 1_500L

                    // Active player ran past the standby keyframe while it was still buffering.
                    if (aPos > bPos + 700L) {
                        if (reseekCount < 2) {
                            reseekCount++
                            val nextTarget = minOf(aPos + leadMs, maxStart)
                            LogRecorder.d("SeamlessSwitch", "catching up standby #$reseekCount: ${bPos}ms -> ${nextTarget}ms (active=${aPos}ms)")
                            standby.seekTo(nextTarget)
                            mainHandler.postDelayed(this, 60L)
                            return
                        }
                        standby.removeListener(standbyListener)
                        cancelPendingSwitchInternal()
                        if (allowRestartFallback) onFallback() else onFailed(0)
                        return
                    }

                    if (standbyAhead >= minStandbyAheadMs || nearEnd) {
                        // Wait until the active playhead arrives at standby's exact decoded keyframe.
                        if (aPos < bPos - 45L) {
                            mainHandler.postDelayed(this, 50L)
                            return
                        }
                        // Atomic handoff: old frame stays on TextureView until standby paints its first frame.
                        standby.removeListener(standbyListener)
                        switchPollRunnable = null
                        standbyPlayer = null
                        switchSeq++

                        val targetVol = active.volume
                        val keepPlaying = active.playWhenReady
                        standby.repeatMode = active.repeatMode
                        standby.playbackParameters = active.playbackParameters
                        standby.trackSelectionParameters = active.trackSelectionParameters
                        standby.setAudioAttributes(AUDIO_ATTRS, true)
                        standby.volume = targetVol

                        detachPlayerHooks(active)
                        active.volume = 0f
                        active.pause()
                        // Release active MediaCodec's producer lock on the TextureView Surface BEFORE standby attaches it.
                        runCatching { active.clearVideoSurface() }

                        player = standby
                        currentPlayer = standby
                        lastSeamlessSwapAtMs = SystemClock.elapsedRealtime()
                        attachPlayerHooks(standby)
                        session.setPlayer(wrapSkipPlayer(standby))
                        onPlayerSwapped?.invoke()
                        standby.playWhenReady = keepPlaying

                        retiringPlayers.add(active)
                        mainHandler.postDelayed({
                            if (retiringPlayers.remove(active)) {
                                runCatching { active.stop(); active.release() }
                            }
                        }, 200L)

                        LogRecorder.i("SeamlessSwitch", "swapped at ${aPos}ms -> ${bPos}ms (ahead=${standbyAhead}ms)")
                        NowPlayingWidget.refresh(this@PlaybackService)
                        onSwitched()
                        return
                    }
                }

                mainHandler.postDelayed(this, 60L)
            }
        }
        checkRunnable = runner
        switchPollRunnable = runner
        mainHandler.postDelayed(runner, 80L)
    }

    // googlevideo saying 403 / 410 / 429 won't change by asking again, so fail right away instead of the default
    // 3 retries with a growing delay (that was ~5 s per refused stream). Everything else keeps the default behaviour
    private val failFast = object : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val e = loadErrorInfo.exception
            if (e is HttpDataSource.InvalidResponseCodeException && e.responseCode in intArrayOf(403, 410, 429)) {
                return C.TIME_UNSET
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private fun buildMediaSourceFactory(): MediaSource.Factory {
        // OkHttp/Cronet (pooled, HTTP/2 & HTTP/3) + disk cache for progressive files; HLS skips the cache
        val dataSourceFactory = NetCache.cachedFactory(this)
        val hlsDataSourceFactory = NetCache.plainFactory(this)

        return object : MediaSource.Factory {
            private var drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider? = null
            private var loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null

            override fun setDrmSessionManagerProvider(
                provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider
            ): MediaSource.Factory {
                drmSessionManagerProvider = provider
                return this
            }

            override fun setLoadErrorHandlingPolicy(
                policy: LoadErrorHandlingPolicy
            ): MediaSource.Factory {
                loadErrorHandlingPolicy = policy
                return this
            }

            override fun getSupportedTypes(): IntArray {
                return intArrayOf(C.CONTENT_TYPE_OTHER, C.CONTENT_TYPE_HLS)
            }

            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val audioUrl = mediaItem.requestMetadata.extras?.getString(EXTRA_AUDIO_URL)
                val isHls = mediaItem.localConfiguration?.mimeType == MimeTypes.APPLICATION_M3U8

                if (isHls) {
                    // chunkless: start from the master playlist alone, no probe of the first segment, a few seconds faster to the first frame
                    return HlsMediaSource.Factory(hlsDataSourceFactory)
                        .setLoadErrorHandlingPolicy(failFast)
                        .setAllowChunklessPreparation(true)
                        .createMediaSource(mediaItem)
                }

                val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setContinueLoadingCheckIntervalBytes(256 * 1024)
                    .setLoadErrorHandlingPolicy(failFast)
                    .createMediaSource(mediaItem)

                if (audioUrl.isNullOrBlank()) {
                    // Progressive stream (360p or below) — already has audio baked in.
                    return videoSource
                }

                // Adaptive stream (480p+) — video-only, mux in the separate audio track.
                val audioItem = MediaItem.fromUri(Uri.parse(audioUrl))
                val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setContinueLoadingCheckIntervalBytes(256 * 1024)
                    .setLoadErrorHandlingPolicy(failFast)
                    .createMediaSource(audioItem)

                return MergingMediaSource(videoSource, audioSource)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    @Volatile private var fallbackFgActive = false

    private fun hasReadyOrBufferingMedia(p: Player?): Boolean =
        p != null &&
            p.currentMediaItem != null &&
            (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING)

    private fun shouldStayForeground(): Boolean {
        val p = player
        return keepAlive ||
            isResolvingNext ||
            isWaitingForNextResolve ||
            (p != null && p.currentMediaItem != null && p.playbackState != Player.STATE_IDLE)
    }

    private fun ensureForegroundNotification(): Boolean {
        return try {
            val channelId = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(channelId) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(channelId, "Playback", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
            val open = PendingIntent.getActivity(
                this,
                0,
                Intent(this, dev.sparkynox.sparkytube.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val metaTitle = player?.mediaMetadata?.title?.toString().orEmpty()
            val title = pendingTitle.ifBlank { metaTitle }.ifBlank { "SparkyTube" }
            val text = when {
                pendingStatus.isNotBlank() -> pendingStatus
                isResolvingNext || isWaitingForNextResolve -> "Loading next…"
                player?.playbackState == Player.STATE_BUFFERING -> "Buffering…"
                player?.playbackState == Player.STATE_ENDED -> "Up next…"
                player?.playbackState == Player.STATE_IDLE && keepAlive -> "Reconnecting…"
                else -> "Playing in background"
            }
            val ongoing = shouldStayForeground()
            val notification = NotificationCompat.Builder(this, channelId)
                .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setProgress(0, 0, isResolvingNext || player?.playbackState == Player.STATE_BUFFERING)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .build()
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID,
                notification,
                fgType,
            )
            fallbackFgActive = true
            true
        } catch (t: Throwable) {
            LogRecorder.w("Player", "fallback startForeground failed: ${t.javaClass.simpleName}")
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val result = super.onStartCommand(intent, flags, startId)
        val stay = shouldStayForeground()
        if (!stay) {
            // App started idle with nothing playing: satisfy Android's 5s startForeground requirement then stop cleanly.
            val promoted = ensureForegroundNotification()
            if (promoted && !shouldStayForeground()) {
                fallbackFgActive = false
                runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
                stopSelfResult(startId)
            }
        } else if (!hasReadyOrBufferingMedia(player) || isResolvingNext || isWaitingForNextResolve) {
            // Transitioning between songs (STATE_ENDED), retrying (STATE_IDLE), or resolving next: pin foreground directly.
            ensureForegroundNotification()
        }
        return result
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val p = player
        val stay = shouldStayForeground()
        val wantForeground = startInForegroundRequired || stay

        // During song transitions (STATE_ENDED), network retry gaps (STATE_IDLE), or active resolution,
        // keep our ongoing foreground notification pinned directly so Media3 cannot demote or remove it.
        val inTransitionGap = isResolvingNext ||
            isWaitingForNextResolve ||
            p == null ||
            p.currentMediaItem == null ||
            p.playbackState == Player.STATE_ENDED ||
            p.playbackState == Player.STATE_IDLE

        if (wantForeground && inTransitionGap) {
            ensureForegroundNotification()
            return
        }

        if (stay && hasReadyOrBufferingMedia(p)) {
            fallbackFgActive = false
        }
        try {
            super.onUpdateNotification(session, wantForeground)
            if (wantForeground && p != null && !p.playWhenReady) {
                repinForegroundSoon()
            }
        } catch (t: Throwable) {
            LogRecorder.w("Player", "onUpdateNotification failed: ${t.javaClass.simpleName}")
            if (wantForeground) repinCurrentNotification()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val exoPlayer = player
        if (!shouldStayForeground() && (exoPlayer == null || !exoPlayer.isPlaying)) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    private val thumbs by lazy { ThumbBitmapLoader() }

    override fun onDestroy() {
        if (instance === this) instance = null
        cancelPendingRepin()
        lastMediaNotification = null
        cancelPendingSwitchInternal()
        for (p in retiringPlayers.toList()) {
            retiringPlayers.remove(p)
            runCatching { p.stop(); p.release() }
        }
        currentPlayer = null
        NowPlayingWidget.refresh(this)
        LunoFx.speedHook = null
        LunoVideoFx.detach()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        player = null
        thumbs.release()
        super.onDestroy()
    }
}
