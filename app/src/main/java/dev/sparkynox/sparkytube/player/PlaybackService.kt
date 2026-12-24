package dev.sparkynox.sparkytube.player

import android.content.Intent
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import dev.sparkynox.sparkytube.net.NetCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import dev.sparkynox.sparkytube.fx.LunoAudioProcessor
import dev.sparkynox.sparkytube.fx.LunoFx
import dev.sparkynox.sparkytube.fx.LunoVideoFx
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Foreground media service backing ExoPlayer. Gives SparkyTube:
 *  - Real background playback (screen off / app backgrounded)
 *  - System notification with title, play/pause, next/previous controls
 *  - Lock-screen media controls
 *
 * IMPORTANT: this service does NOT expose custom playback methods
 * (loadAndPlay/pause/etc) anymore. All playback control goes through a
 * standard Media3 MediaController connected from MainActivity via
 * SessionToken — that's the piece that was missing before and is the
 * actual reason notifications weren't appearing reliably. A plain
 * bindService() + custom LocalBinder never triggers Media3's internal
 * MediaNotificationManager; only a real MediaController connection does.
 * See MainActivity.connectMediaController().
 *
 * Video renders into the PlayerView MainActivity attaches by setting
 * exoPlayerView.player = mediaController — actual pixels come from
 * ExoPlayer, NOT the WebView's <video> element.
 */
class PlaybackService : MediaSessionService() {

    companion object {
        /** Bundle key MainActivity uses to smuggle an adaptive-stream's
         * audio-only URL through a MediaItem, since MediaController can only
         * carry a MediaItem (not a raw MediaSource) across the session
         * boundary. See buildMediaSourceFactory() below for the other half. */
        const val EXTRA_AUDIO_URL = "sparkytube_audio_url"

        /** The service's player while the service lives, for the home screen widget (main thread only). */
        @Volatile var currentPlayer: ExoPlayer? = null

        // set by MainActivity, the notification / lock screen Next and Previous buttons end up here
        var onSkipNext: (() -> Unit)? = null
        var onSkipPrevious: (() -> Unit)? = null
    }

    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        NetCache.init(this)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 50_000,
                // Lowered from 1000/2000 -- these were forcing ExoPlayer to
                // sit on a fully-buffered chunk before it would even start
                // rendering the first frame, which is backwards for "start
                // playing fast": 500ms of buffered 144p video is more than
                // enough to start smoothly, and cutting this in half was a
                // meaningful chunk of the "takes a while to actually show
                // anything" delay reported at low quality.
                /* bufferForPlaybackMs = */ 500,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000
            )
            // Don't wait to build up a big buffer before allowing playback
            // to actually begin -- prioritize starting fast over starting
            // "safe" with a large buffer cushion already banked.
            .setPrioritizeTimeOverSizeThresholds(true)
            // keep the last 20s so small rewinds come from memory, not the network
            .setBackBuffer(20_000, true)
            .build()

        LunoFx.init(this)
        // same default audio path, plus the native LunoFX processor (16-bit PCM so it can touch the audio)
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(LunoAudioProcessor()))
                    .build()
            }
        }
        renderers.setEnableDecoderFallback(true)

        // Android 12+ can refuse a late foreground start (slow resolve, app already in background). log it, don't die
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "foreground start refused by Android")
            }
        })

        val exoPlayer = ExoPlayer.Builder(this, renderers)
            // weak phones miss the 2s default while the CPU is busy extracting
            .setDetachSurfaceTimeoutMs(6_000)
            .setReleaseTimeoutMs(3_000)
            .setHandleAudioBecomingNoisy(true)
            .setLoadControl(loadControl)
            .setUseLazyPreparation(false)
            .setMediaSourceFactory(buildMediaSourceFactory())
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
            .build()

        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // No-op here on purpose — MainActivity's MediaController-side
                // Player.Listener.onPlayerError is the one that actually
                // handles this (expired signature, throttled URL, geo-block,
                // etc.): it invalidates the cached stream, re-resolves the
                // same video fresh, and falls through to the next video
                // after repeated failures. That handler previously didn't
                // exist, which meant this exact error (ExoPlayer failing to
                // play a URL extraction handed it) went unhandled entirely —
                // playback would silently freeze while the session still
                // reported "playing". Kept as a no-op here rather than
                // removed so the service-level player always has an
                // explicit error listener, even though the real handling
                // lives one layer up.
            }
        })

        player = exoPlayer
        currentPlayer = exoPlayer
        // keeps the home screen widget in step with what plays
        exoPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = dev.sparkynox.sparkytube.widget.NowPlayingWidget.refresh(this@PlaybackService)
            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) =
                dev.sparkynox.sparkytube.widget.NowPlayingWidget.refresh(this@PlaybackService)
        })
        LunoVideoFx.init(this)
        LunoVideoFx.attach(exoPlayer)
        LunoFx.speedHook = { speed, pitch ->
            exoPlayer.playbackParameters = androidx.media3.common.PlaybackParameters(speed, pitch)
        }

        // Notification tap target: without this, tapping the media
        // notification/lock-screen controls does nothing (Media3's
        // default notification has no launch intent unless the session
        // is explicitly given one). FLAG_ACTIVITY_NEW_TASK is required
        // since this PendingIntent fires from outside any activity
        // context (the notification, possibly with the app fully
        // backgrounded/task-less at the time).
        val openAppIntent = Intent(this, dev.sparkynox.sparkytube.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        val sessionActivityPendingIntent = android.app.PendingIntent.getActivity(this, 0, openAppIntent, piFlags)

        // single-video playback has no real queue inside ExoPlayer, so the skip buttons are handed to the app
        val skipPlayer = object : androidx.media3.common.ForwardingPlayer(exoPlayer) {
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
            override fun seekToNext() { onSkipNext?.invoke() }
            override fun seekToNextMediaItem() { onSkipNext?.invoke() }
            override fun seekToPrevious() { onSkipPrevious?.invoke() }
            override fun seekToPreviousMediaItem() { onSkipPrevious?.invoke() }
        }

        mediaSession = MediaSession.Builder(this, skipPlayer)
            .setSessionActivity(sessionActivityPendingIntent)
            .setBitmapLoader(thumbs)
            .build()

        // Explicit: makes sure this service's notification always uses
        // Media3's default provider (title/artwork/play-pause/next/previous
        // built from MediaSession + MediaMetadata). Combined with a real
        // MediaController being connected (see MainActivity), this is what
        // produces the system notification + lock-screen controls.
        //
        // NOTE: next/previous buttons appear because DefaultMediaNotificationProvider
        // always includes them, but they're no-ops right now since there's no
        // real queue behind single-video playback.
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build()
        )
    }

    /**
     * A MediaSource.Factory that checks each MediaItem's requestMetadata
     * extras for EXTRA_AUDIO_URL. If present (a 480p+ adaptive video-only
     * stream was selected), builds a MergingMediaSource combining the
     * video-only URI with a separate ProgressiveMediaSource for the audio
     * track, so ExoPlayer plays them in sync as if they were one file.
     * Falls back to a plain HLS or progressive source otherwise (360p
     * progressive streams and HLS manifests already contain audio).
     */
    // googlevideo saying 403 / 410 / 429 won't change by asking again, so fail right away instead of the default
    // 3 retries with a growing delay (that was ~5 s per refused stream). Everything else keeps the default behaviour
    private val failFast = object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val e = loadErrorInfo.exception
            if (e is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException && e.responseCode in intArrayOf(403, 410, 429)) {
                return androidx.media3.common.C.TIME_UNSET
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    private fun buildMediaSourceFactory(): MediaSource.Factory {
        // OkHttp (pooled, HTTP/2) + disk cache for progressive files; HLS skips the cache
        val dataSourceFactory = NetCache.cachedFactory(this)
        val hlsDataSourceFactory = NetCache.plainFactory(this)

        return object : MediaSource.Factory {
            private var drmSessionManagerProvider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider? = null
            private var loadErrorHandlingPolicy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy? = null

            override fun setDrmSessionManagerProvider(
                provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider
            ): MediaSource.Factory {
                drmSessionManagerProvider = provider
                return this
            }

            override fun setLoadErrorHandlingPolicy(
                policy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
            ): MediaSource.Factory {
                loadErrorHandlingPolicy = policy
                return this
            }

            override fun getSupportedTypes(): IntArray {
                return intArrayOf(androidx.media3.common.C.CONTENT_TYPE_OTHER, androidx.media3.common.C.CONTENT_TYPE_HLS)
            }

            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val audioUrl = mediaItem.requestMetadata.extras?.getString(EXTRA_AUDIO_URL)
                val isHls = mediaItem.localConfiguration?.mimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8

                if (isHls) {
                    // chunkless: start from the master playlist alone, no probe of the first segment, a few seconds faster to the first frame
                    return HlsMediaSource.Factory(hlsDataSourceFactory)
                        .setLoadErrorHandlingPolicy(failFast)
                        .setAllowChunklessPreparation(true)
                        .createMediaSource(mediaItem)
                }

                val videoSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(failFast)
                    .createMediaSource(mediaItem)

                if (audioUrl.isNullOrBlank()) {
                    // Progressive stream (360p or below) — already has audio baked in.
                    return videoSource
                }

                // Adaptive stream (480p+) — video-only, mux in the separate audio track.
                val audioItem = MediaItem.fromUri(Uri.parse(audioUrl))
                val audioSource = ProgressiveMediaSource.Factory(dataSourceFactory)
                    .setLoadErrorHandlingPolicy(failFast)
                    .createMediaSource(audioItem)

                return MergingMediaSource(videoSource, audioSource)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    /**
     * Called when the app task is swiped away from Recents. Media3's default
     * behavior on some OEM skins is to kill the service along with the task;
     * this override keeps playback (and the notification) alive if audio is
     * still playing, matching how other media apps behave — only stop if
     * playback has already ended/paused.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val exoPlayer = player
        if (exoPlayer == null || !exoPlayer.isPlaying) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    private val thumbs by lazy { ThumbBitmapLoader() }

    override fun onDestroy() {
        currentPlayer = null
        dev.sparkynox.sparkytube.widget.NowPlayingWidget.refresh(this)
        LunoFx.speedHook = null
        LunoVideoFx.detach()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        thumbs.release()
        super.onDestroy()
    }
}
