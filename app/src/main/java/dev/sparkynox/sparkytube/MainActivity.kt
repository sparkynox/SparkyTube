package dev.sparkynox.sparkytube

import kotlinx.coroutines.flow.first
import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.activity.result.contract.ActivityResultContracts
import dev.sparkynox.sparkytube.ui.ComposeAlertDialog as AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.media3.common.Player
import coil.load
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dev.sparkynox.sparkytube.adblock.AdBlockEngine
import dev.sparkynox.sparkytube.databinding.ActivityMainBinding
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.player.PlaybackService
import dev.sparkynox.sparkytube.update.UpdateChecker
import dev.sparkynox.sparkytube.update.UpdateNotifier
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity(), JsBridge.VideoStateListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var playerView: androidx.media3.ui.PlayerView
    private lateinit var webView: dev.sparkynox.sparkytube.webview.AlwaysVisibleWebView
    private lateinit var adBlockEngine: AdBlockEngine
    private lateinit var prefs: SharedPreferences

    private var cssPayload: String = ""
    private var jsPayload: String = ""

    // MediaController is the correct way to connect to a MediaSessionService —
    // a plain bindService() with a custom LocalBinder (the old approach) never
    // triggers Media3's automatic startForeground()+notification flow. The
    // system notification, lock-screen controls, and reliable background
    // survival all depend on a real MediaController being connected.
    private var mediaController: MediaController? = null
    private var controllerFuture: ListenableFuture<MediaController>? = null

    // Guards against re-resolving/re-playing the same video repeatedly.
    private var lastResolvedVideoId: String? = null

    private var isNativePlaybackActive = false
    // Counts consecutive ExoPlayer errors for the SAME video id, reset the
    // moment a video actually starts playing successfully (see
    // onIsPlayingChanged below). Caps same-video retries so a genuinely
    // broken/dead stream doesn't retry forever -- falls through to
    // advanceToNextVideo() once the cap is hit.
    private var consecutivePlayerErrorCount = 0

    // ---- connection trouble: stay on the video, retry, and ask when it does not work
    private var netRetryCount = 0
    private var resumeAtMs = -1L // exact spot to pick up from after a reload, beats the saved one
    private var resumeForId: String? = null
    private var firstFrameSeen = false
    private var endStuckTicks = 0
    private var netWasUp = true
    private var liveNetCb: android.net.ConnectivityManager.NetworkCallback? = null
    private var retryVideoId: String? = null
    private var retrySnackbar: com.google.android.material.snackbar.Snackbar? = null
    private var networkWatcher: android.net.ConnectivityManager.NetworkCallback? = null

    private fun networkUp(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // the video the controller actually holds. lastResolvedVideoId flips to the new id the moment a
    // tap happens, so anything that reads controller.currentPosition must check this one instead
    private var controllerVideoId: String? = null
    private var lastGoodPos = 0L
    private var lastGoodPosId: String? = null
    private var pendingSeekMs = 0L
    private var pendingSeekForId: String? = null
    private var pendingRestoreMini = false
    // red line from youtube's own progress overlay, remembered when a card is tapped
    private val ytWatchedPercent = HashMap<String, Int>()

    private fun rememberSpot(id: String) {
        if (isLiveStream) return
        val livePos = if (controllerVideoId == id) bestPosition() else 0L
        val pos = when {
            livePos >= 3_000L -> livePos
            lastGoodPosId == id && lastGoodPos >= 3_000L -> lastGoodPos
            else -> dev.sparkynox.sparkytube.history.WatchHistoryStore.getPosition(this, id) ?: 0L
        }
        if (pos >= 3_000L) {
            resumeAtMs = pos
            resumeForId = id
        }
    }

    // connection is back (or Try again was tapped): ask InnerTube again for whatever failed while offline
    private fun reviveInnerTube() {
        dev.sparkynox.sparkytube.extractor.LazyLunoResolver.prewarm(this)
        nav.reloadAfterOffline()
        homeFeedVm.onShown()
    }

    private fun isNetworkError(e: androidx.media3.common.PlaybackException): Boolean {
        when (e.errorCode) {
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            androidx.media3.common.PlaybackException.ERROR_CODE_TIMEOUT -> return true
        }
        var t: Throwable? = e
        while (t != null) {
            if (t is java.net.UnknownHostException || t is java.net.SocketTimeoutException || t is java.net.ConnectException ||
                t is java.net.SocketException || t is javax.net.ssl.SSLException || t is java.io.EOFException
            ) return true
            // a refused url (403 / 410 / 429) is not a network problem, that one is handled as before
            if (t is androidx.media3.datasource.HttpDataSource.HttpDataSourceException &&
                t !is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
            ) return true
            t = t.cause
        }
        return false
    }

    private fun onNetworkTrouble(videoId: String) {
        retryVideoId = videoId
        val curTitle = mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
        dev.sparkynox.sparkytube.player.PlaybackService.setKeepAlive(true)
        mediaController?.let { c ->
            if (c.duration > 0 && controllerVideoId == videoId) dev.sparkynox.sparkytube.history.WatchHistoryStore.savePosition(this, videoId, c.currentPosition, c.duration)
        }
        if (!networkUp()) {
            netRetryCount = 0
            dev.sparkynox.sparkytube.player.LoadingNotification.show(
                this, curTitle, videoId = videoId, statusOverride = "Connection lost · Waiting…",
            )
            showRetryBar("Connection lost", true)
            waitForNetwork()
            return
        }
        netRetryCount++
        if (netRetryCount <= 4) {
            dev.sparkynox.sparkytube.logs.LogRecorder.i("Player", "slow connection, retry $netRetryCount of 4 on the same video")
            dev.sparkynox.sparkytube.player.LoadingNotification.show(
                this, curTitle, videoId = videoId, statusOverride = "Slow connection · Retrying ($netRetryCount/4)…",
            )
            showRetryBar("Slow connection, trying again ($netRetryCount/4)", false)
            pollHandler.postDelayed({
                if (retryVideoId != videoId) return@postDelayed
                val c = mediaController
                // first tries just kick the same stream again, it keeps its spot and nothing gets re-resolved
                if (netRetryCount <= 2 && c != null && c.currentMediaItem != null && c.playbackState == Player.STATE_IDLE) {
                    c.prepare()
                    c.play()
                } else {
                    retryCurrentVideo(keepBar = true)
                }
            }, 1500L * netRetryCount)
        } else {
            netRetryCount = 0
            dev.sparkynox.sparkytube.player.LoadingNotification.show(
                this, curTitle, videoId = videoId, statusOverride = "Couldn't load · Tap to retry",
            )
            showRetryBar("Couldn't load this video", true)
        }
    }

    private var retryBarHideRunnable: Runnable? = null

    private fun showRetryBar(text: String, withButton: Boolean) {
        if (isFinishing || isDestroyed) return
        retryBarHideRunnable?.let { pollHandler.removeCallbacks(it) }
        retrySnackbar?.dismiss()
        val bar = com.google.android.material.snackbar.Snackbar.make(binding.root, text, 4_000)
        if (withButton) bar.setAction("Try again") {
            retryBarHideRunnable?.let { pollHandler.removeCallbacks(it) }
            retryBarHideRunnable = null
            netRetryCount = 0
            retryCurrentVideo()
        }
        retrySnackbar = bar
        bar.show()
        val hide = Runnable {
            if (retrySnackbar === bar) {
                bar.dismiss()
                retrySnackbar = null
            }
            retryBarHideRunnable = null
        }
        retryBarHideRunnable = hide
        pollHandler.postDelayed(hide, 4_000L)
    }

    // when the connection comes back, carry on with the video the person was on
    private fun waitForNetwork() {
        if (networkWatcher != null) return
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                runOnUiThread {
                    stopWaitingForNetwork()
                    reviveInnerTube()
                    if (retryVideoId != null) {
                        android.widget.Toast.makeText(this@MainActivity, "Back online", android.widget.Toast.LENGTH_SHORT).show()
                        retryCurrentVideo()
                    }
                }
            }
        }
        networkWatcher = cb
        try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) { networkWatcher = null }
    }

    private fun stopWaitingForNetwork() {
        val cb = networkWatcher ?: return
        networkWatcher = null
        try { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } catch (_: Exception) { }
    }

    // reload the same video (fresh urls), it picks up where it was
    private fun retryCurrentVideo(keepBar: Boolean = false) {
        val id = retryVideoId ?: lastResolvedVideoId ?: nav.watchId ?: return
        val wasMini = isMiniPlayerActive
        val title = mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
        stopWaitingForNetwork()
        if (!keepBar) retrySnackbar?.dismiss()
        consecutivePlayerErrorCount = 0
        muxedRescueTriedForId = null
        if (!keepBar) reviveInnerTube()
        rememberSpot(id)
        dev.sparkynox.sparkytube.extractor.StreamExtractor.invalidate(id)
        keepMiniOnce = wasMini
        lastResolvedVideoId = null
        resolveAndPlayNative(id, fallbackTitle = title)
        lastResolvedVideoId = id
    }
    private var lastErroredVideoId: String? = null
    private var muxedRescueTriedForId: String? = null
    private var isResolving = false
    private var activeResolveVideoId: String? = null
    private var musicRevealFallbackRunnable: Runnable? = null
    private val qualityAuto = dev.sparkynox.sparkytube.player.QualityAutoSwitcher()
    private var userPickedQuality = false
    private var currentDurationMs = 0L
    private var pendingUpgrade: Pair<String, StreamExtractor.ResolvedStream>? = null
    // Bumped on every resolveAndPlayNative() call -- if a slower, older
    // resolve (yt-dlp especially can take several seconds since it's a
    // Python subprocess) finishes AFTER a newer one already started, its
    // result is stale and must be thrown away instead of calling
    // playOnController with a stream for a video that isn't current
    // anymore. This was the "new video plays for 1s then snaps back to
    // the old one" bug -- two resolves racing, whichever finished LAST
    // was winning even when it was the older request.
    private var resolveGeneration = 0

    // Qualities available for the currently-playing video, populated once
    // StreamExtractor resolves them — used by the quality-picker dialog.
    private var currentQualities: List<StreamExtractor.QualityOption> = emptyList()
    private var currentQualityLabel: String = ""

    // Audio tracks available for the currently-playing video (multi-dub
    // videos only) — used by the audio-track picker dialog.
    private var currentAudioTracks: List<StreamExtractor.AudioTrackOption> = emptyList()
    private var currentDownloadAudios: List<StreamExtractor.DownloadAudioOption> = emptyList()
    private var currentAudioTrackLabel: String = ""
    // When LazyAria resolves playback, NewPipe runs in the background to populate direct download links without server load.
    private var currentFromLazyAria: Boolean = false
    private var bgDownloadExtractJob: kotlinx.coroutines.Job? = null
    private var downloadForVideoId: String? = null
    private var downloadQualitiesOverride: List<StreamExtractor.QualityOption> = emptyList()
    private var downloadAudiosOverride: List<StreamExtractor.DownloadAudioOption> = emptyList()
    private var downloadOpenWhenReady: Boolean = false

    // Tracks which video ID we've already fired a pre-cache request for, so
    // we don't call prefetch() repeatedly every poll tick for the same
    // upcoming video.
    private var prefetchedForVideoId: String? = null

    // PRIMARY detection mechanism: polls webView.url directly, independent of
    // whatever YouTube's page JS/DOM is doing. The DOM-based JsBridge signal
    // (injected.js -> onVideoState) is kept as a secondary/backup trigger.
    private val pollHandler = Handler(Looper.getMainLooper())
    private val urlPollRunnable = object : Runnable {
        override fun run() {
            checkCurrentUrlForVideo()
            maybePrefetchNextVideo()
            maybeSkipSponsorSegment()
            maybeSmartDowngradeQuality()
            maybeSmartUpgradeQuality()
            maybeSaveWatchPosition()
            updateDownloadCard()
            updatePluginSnapshot()
            pollHandler.postDelayed(this, 600)
        }
    }

    /**
     * Saves the current playback position every ~5s while a native video
     * is playing, so resume works even if the app gets killed mid-video
     * instead of only on a clean stopNativePlayback(). Throttled to every
     * ~8th poll tick (600ms * 8 ≈ 5s) rather than every single tick --
     * a SharedPreferences write every 600ms for the whole video is
     * unnecessary I/O for something that just needs to be roughly current.
     */
    private var ticksSinceLastPositionSave = 0

    // chapters for the video currently playing natively, empty = none
    private var currentChapters: List<dev.sparkynox.sparkytube.extractor.Chapter> = emptyList()

    private fun applyChapters(description: String?, durationMs: Long) {
        currentChapters = dev.sparkynox.sparkytube.extractor.ChapterParser.parse(description)
        val label = playerView.findViewById<android.widget.TextView>(R.id.exo_chapter_label)
        val timeBar = playerView.findViewById<androidx.media3.ui.DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)

        if (currentChapters.isEmpty()) {
            label?.visibility = View.GONE
            timeBar?.setAdGroupTimesMs(null, null, 0)
            return
        }

        // reuse the time bar's ad-marker ticks as chapter dividers, skip
        // the first one (0:00) since a tick at the very start looks like a glitch
        val markers = currentChapters.drop(1).map { it.startMs }.toLongArray()
        timeBar?.setAdGroupTimesMs(markers, BooleanArray(markers.size), markers.size)

        label?.visibility = View.VISIBLE
        label?.setOnClickListener { showChapterList() }
        updateChapterLabel()
    }

    private fun updateChapterLabel() {
        if (currentChapters.isEmpty()) return
        val pos = mediaController?.currentPosition ?: return
        val current = currentChapters.lastOrNull { it.startMs <= pos } ?: currentChapters.first()
        playerView.findViewById<android.widget.TextView>(R.id.exo_chapter_label)?.text = current.title
    }

    private fun showChapterList() {
        if (currentChapters.isEmpty()) return
        val labels = currentChapters.map { "${formatChapterTime(it.startMs)}  ${it.title}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Chapters")
            .setItems(labels) { _, which ->
                currentChapters.getOrNull(which)?.let { mediaController?.seekTo(it.startMs) }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun formatChapterTime(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
    // same job without the hidden WebView: stats pings through InnerTube, see history/InnerTubeHistory.kt
    private val innerHistory by lazy {
        dev.sparkynox.sparkytube.history.InnerTubeHistory(
            controller = { mediaController },
            videoId = { lastResolvedVideoId },
            resolving = { isResolving },
            enabled = { dev.sparkynox.sparkytube.settings.SettingsPrefs.isInnerTubeHistoryEnabled(this) },
            context = { this },
        )
    }

    // the video that is open is a live broadcast
    private var isLiveStream = false

    // the video really finished: remember nothing, then move on to whatever is next
    private fun handleVideoEnd() {
        emitPluginEvent("videoend", "{}")
        // Pin foreground immediately before bogus-end retry, playlist lookup, or autoplay resolve runs.
        dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
        if (handledBogusEnd()) return
        // watched to the end, nothing left to resume
        lastResolvedVideoId?.let { dev.sparkynox.sparkytube.history.WatchHistoryStore.clearPosition(this@MainActivity, it) }
        bogusEndRetryFor = null
        if (!composeNav() && isMiniPlayerActive && ::webView.isInitialized && extractVideoId(webView.url ?: "") != lastResolvedVideoId) {
            // WebView is showing Home/Shorts/Subs/etc,
            // not this video's watch page anymore — the
            // related-videos DOM autoplay-next depends
            // on isn't there, so there's nothing sane to
            // advance to. Just close the mini-player.
            exitMiniPlayerMode()
            stopNativePlayback()
            nav.closeWatch()
        } else {
            advanceToNextVideo()
        }
    }

    // a video can sit on its last frame without ever saying "ended" (end card, audio a hair longer than the video): count it as over
    private fun watchStuckAtEnd() {
        val c = mediaController ?: return
        val dur = c.duration
        val near = !isResolving && dur > 0 && !isLiveStream && !c.isCurrentMediaItemLive && c.currentMediaItem != null &&
            c.currentPosition >= dur - 700 && !userInitiatedPause &&
            c.playbackState != Player.STATE_ENDED && c.playbackState != Player.STATE_IDLE
        if (!near) { endStuckTicks = 0; return }
        if (++endStuckTicks >= 3) {
            endStuckTicks = 0
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Queue", "stuck on the last frame, treating it as ended")
            handleVideoEnd()
        }
    }

    private var playSeq = 0

    // autoplay sometimes lands paused at 0:00 with everything loaded
    private fun kickIfStuckPaused(id: String, seq: Int) {
        if (seq != playSeq) return
        val c = mediaController ?: return
        if (id != controllerVideoId || userInitiatedPause || !isNativePlaybackActive) return
        if (c.playerError != null) return // errored source: never re-prepare a refused URL in a loop
        if (c.playWhenReady && c.playbackState != Player.STATE_IDLE) return
        if (c.currentMediaItem == null) return
        dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "new video sat paused (state ${c.playbackState}), starting it")
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.play()
    }

    // audio runs but no picture came: give the surface back to the player and nudge it
    private fun checkFirstFrame(id: String, tries: Int, seq: Int) {
        if (seq != playSeq) return
        if (id != lastResolvedVideoId || firstFrameSeen || !isNativePlaybackActive || isMusicModeActive) return
        val c = mediaController ?: return
        if (c.playerError != null) return
        if (c.playbackState != Player.STATE_READY || !c.playWhenReady) {
            if (tries < 5) pollHandler.postDelayed({ checkFirstFrame(id, tries + 1, seq) }, 2000L)
            return
        }
        dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "no first frame after ready, rebinding the surface (try ${tries + 1})")
        val p = playerView.player
        playerView.player = null
        playerView.player = p
        val pos = c.currentPosition
        if (tries == 0 && pos >= 4_000L && dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond() > 350_000L) {
            c.seekTo(pos)
        }
        if (tries < 3) pollHandler.postDelayed({ checkFirstFrame(id, tries + 1, seq) }, 2500L)
    }

    private fun maybeSaveWatchPosition() {
        if (!isNativePlaybackActive) return
        mediaController?.let { c ->
            val id = controllerVideoId
            if (id != null && !isResolving && c.isPlaying && c.playbackState == androidx.media3.common.Player.STATE_READY && c.currentPosition > 0) {
                lastGoodPos = c.currentPosition
                lastGoodPosId = id
            }
        }
        watchStuckAtEnd()
        updateChapterLabel()
        innerHistory.tick()
        ticksSinceLastPositionSave++
        if (ticksSinceLastPositionSave < 8) return
        ticksSinceLastPositionSave = 0

        // local stats: time actually played since the last save tick
        val statsNow = android.os.SystemClock.elapsedRealtime()
        val statsGap = statsNow - lastStatsAt
        lastStatsAt = statsNow
        val statsVideo = lastResolvedVideoId
        if (statsVideo != null && mediaController?.isPlaying == true && statsGap in 1..12_000) {
            dev.sparkynox.sparkytube.lunokit.stats.StatsStore.add(
                this, statsVideo, nav.watchTitle, nav.watchInfo?.channelName.orEmpty(), statsGap, isMusicModeActive
            )
        }

        // isResolving guards the window where lastResolvedVideoId has
        // already flipped to the NEW video (checkCurrentUrlForVideo sets
        // it as soon as the URL changes, before the async resolve/network
        // call even finishes) but controller.currentPosition still
        // reflects the OLD video's stream, since setMediaItem hasn't run
        // yet. Saving here would write the old video's timestamp under
        // the new video's id -- skip until resolve is actually done.
        if (isResolving) return

        val controller = mediaController ?: return
        val videoId = controllerVideoId ?: return
        if (controller.duration <= 0) return
        if (pendingSeekMs > 0L && pendingSeekForId == videoId) return
        if (controller.playbackState == Player.STATE_BUFFERING || controller.playbackState == Player.STATE_IDLE) return
        val pos = controller.currentPosition
        if (pos < 2_000L && lastGoodPosId == videoId && lastGoodPos >= 3_000L) return
        dev.sparkynox.sparkytube.history.WatchHistoryStore.savePosition(
            this, videoId, pos, controller.duration
        )
        nav.saveLastSession(pos, controller.duration, isMusicModeActive, isMiniPlayerActive)
    }

    // SponsorBlock segments for the currently-playing video -- fetched
    // once per video (see fetchSponsorSegmentsForCurrentVideo) rather
    // than re-fetched every poll tick.
    private var sponsorSegments: List<dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Segment> = emptyList()
    private var sponsorSegmentsFetchedForVideoId: String? = null
    private var lastSkippedSegmentEnd: Double = -1.0

    companion object {
        private const val HOME_URL = "https://m.youtube.com/"
        private const val PREFS_NAME = "sparkytube_prefs"
        private const val KEY_FIRST_LAUNCH_DONE = "first_launch_done"
        private const val GITHUB_ISSUES_URL = "https://github.com/sparkynox/SparkyTube/issues"
    }

    // Which site the WebView is currently showing — controls ad-domain
    // matching scope and popup/redirect filtering behavior.
    private enum class BrowseMode { YOUTUBE }
    private var browseMode = BrowseMode.YOUTUBE

    /**
     * Connects a real Media3 MediaController to PlaybackService's session.
     * This is what actually makes the system notification + lock-screen
     * controls appear reliably — see PlaybackService's class doc for why
     * the previous plain bindService() approach silently never posted one.
     */
    // the video view shows the MediaController's video, except once the anime upscaler was used: then it is bound to the
    // ExoPlayer itself so the effects pipeline gets a surface with a size (see LunoVideoFx.directSurface)
    private fun bindVideoSurface(forceRebind: Boolean = false) {
        val c = mediaController ?: return
        val target: androidx.media3.common.Player =
            if (dev.sparkynox.sparkytube.fx.LunoVideoFx.directSurface) (PlaybackService.currentPlayer ?: c) else c
        playerView.setKeepContentOnPlayerReset(true)
        if (forceRebind && playerView.player === target) {
            playerView.player = null
            playerView.player = target
        } else if (playerView.player !== target) {
            playerView.player = target
        }
    }

    private fun connectMediaController() {
        dev.sparkynox.sparkytube.fx.LunoVideoFx.surfaceHook = { bindVideoSurface() }
        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val controller = future.get()
                mediaController = controller
                bindVideoSurface()
                controller.addListener(object : Player.Listener {
                    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                        dev.sparkynox.sparkytube.logs.LogRecorder.d("Player", "playWhenReady=$playWhenReady reason=$reason")
                        // first seconds of an autoplay video: a pause nobody asked for (audio focus hiccup between the
                        // two items) is undone, a real tap on pause sets userInitiatedPause and is left alone
                        if (!playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST &&
                            !userInitiatedPause && android.os.SystemClock.elapsedRealtime() - maxOf(autoStartedAt, playStartedAt) < 10_000
                        ) {
                            pollHandler.postDelayed({
                                val c = mediaController
                                if (c != null && !userInitiatedPause && !c.playWhenReady && c.currentMediaItem != null) {
                                    dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "autoplay came up paused (reason $reason), resuming")
                                    c.play()
                                }
                            }, 400L)
                        }
                        // notification / lockscreen pause comes in as USER_REQUEST,
                        // audio focus loss etc. don't, so those can still be force-resumed
                        if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                            userInitiatedPause = !playWhenReady
                        }
                        // the hidden web player follows the native one, so history time only
                        // moves while the video is really playing
                        if (::webView.isInitialized) {
                            webView.post {
                                webView.evaluateJavascript(
                                    "window.__sparkyWebHold&&window.__sparkyWebHold(${!playWhenReady})", null
                                )
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        emitPluginEvent(if (isPlaying) "play" else "pause", "{}")
                        // Screen-off during playback bug: Android's normal
                        // sleep timer doesn't know a video is playing
                        // (native ExoPlayer draws to its own SurfaceView,
                        // not something the OS associates with "user is
                        // active"), so without this the screen would just
                        // turn off mid-video like it would during any
                        // other idle period. FLAG_KEEP_SCREEN_ON is the
                        // same mechanism the real YouTube app uses --
                        // tied directly to actual playing state, not just
                        // "a video is loaded," so it correctly releases
                        // when paused (screen can sleep normally then) and
                        // re-applies on resume/mini-player without needing
                        // a manual WakeLock to acquire/release.
                        if (isPlaying) {
                            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        } else {
                            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

                            // Force-resume: playback stopped but the user
                            // never tapped pause -- most often a brief
                            // network hiccup or the stream stalling
                            // mid-buffer rather than a real end-of-video
                            // (STATE_ENDED is handled separately below and
                            // isn't affected by this). Keep retrying play()
                            // until the user explicitly pauses.
                            val controller = mediaController
                            if (!userInitiatedPause && controller != null &&
                                controller.currentMediaItem != null &&
                                controller.playWhenReady &&
                                controller.playbackState != Player.STATE_ENDED &&
                                controller.playbackState != Player.STATE_IDLE
                            ) {
                                pollHandler.postDelayed({
                                    if (!userInitiatedPause && mediaController?.isPlaying == false &&
                                        mediaController?.currentMediaItem != null &&
                                        mediaController?.playbackState != Player.STATE_ENDED
                                    ) {
                                        mediaController?.play()
                                    }
                                }, 800L)
                            }
                        }
                    }

                    override fun onRenderedFirstFrame() {
                        firstFrameSeen = true
                        musicRevealFallbackRunnable?.let { pollHandler.removeCallbacks(it) }
                        musicRevealFallbackRunnable = null
                        if (!isMusicModeActive && isNativePlaybackActive) {
                            playerView.findViewById<View>(androidx.media3.ui.R.id.exo_content_frame)?.visibility = View.VISIBLE
                            binding.musicModeThumbnail.visibility = View.GONE
                        }
                        pendingUpgrade?.let { (uid, first) ->
                            pendingUpgrade = null
                            if (uid == lastResolvedVideoId && isNativePlaybackActive) startQualityUpgrade(uid, first)
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        qualityAuto.onBufferingChanged(playbackState == Player.STATE_BUFFERING)
                        if (playbackState == Player.STATE_READY) {
                            dev.sparkynox.sparkytube.player.PlaybackService.pendingTitle = ""
                            dev.sparkynox.sparkytube.player.PlaybackService.pendingStatus = ""
                            dev.sparkynox.sparkytube.player.PlaybackService.setKeepAlive(true)
                            dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(false)
                            dev.sparkynox.sparkytube.player.LoadingNotification.clearPendingUpdate()
                            netRetryCount = 0
                            val cReady = mediaController
                            if (cReady != null && pendingSeekMs >= 3_000L && pendingSeekForId == controllerVideoId) {
                                val target = pendingSeekMs
                                pendingSeekMs = 0L
                                pendingSeekForId = null
                                if (cReady.currentPosition < target - 3_000L && (cReady.duration <= 0 || target < cReady.duration - 10_000L)) {
                                    dev.sparkynox.sparkytube.logs.LogRecorder.i("Player", "restoring resume position -> ${target / 1000}s")
                                    cReady.seekTo(target)
                                }
                            }
                        }
                        if (playbackState == Player.STATE_READY && prepareAtMs > 0) {
                            dev.sparkynox.sparkytube.logs.LogRecorder.i(
                                "Player", "ready ${android.os.SystemClock.elapsedRealtime() - prepareAtMs} ms after prepare ($prepareDesc)"
                            )
                            prepareAtMs = 0
                        }
                        if (playbackState == Player.STATE_ENDED) {
                            // an empty player reports "ended" too (that is what skipped the next video after a second)
                            val c = mediaController
                            if (c == null || c.currentMediaItem == null || c.duration <= 0) {
                                dev.sparkynox.sparkytube.logs.LogRecorder.d("Queue", "ended ignored, nothing is loaded")
                                return
                            }
                            handleVideoEnd()
                        } else if (playbackState == Player.STATE_READY) {
                            // Real playback actually started -- clear the
                            // error-retry counter so a later, unrelated
                            // failure on this same video still gets its
                            // own fresh set of retries.
                            consecutivePlayerErrorCount = 0
                            advancePendingAt = 0L
                            nav.playerReady = true
                            // a new video that came up paused although nobody paused it (music mode, autoplay, focus hiccup)
                            mediaController?.let { rc ->
                                if (!rc.playWhenReady && !userInitiatedPause &&
                                    android.os.SystemClock.elapsedRealtime() - playStartedAt < 15_000
                                ) {
                                    dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "ready but paused after a start, resuming")
                                    rc.play()
                                }
                            }
                            if (isNativePlaybackActive) playerView.visibility = View.VISIBLE
                        }
                    }

                    // This is the fix for the "notification still says
                    // Playing, but the video is frozen on the last frame
                    // and there's no audio" bug -- it happens when
                    // ExoPlayer fails to load a source (most often during
                    // an autoplay transition: the resolved stream URL is
                    // throttled or its signature expired between
                    // extraction and actual playback start). Without this
                    // listener that failure was silent: playbackState just
                    // moves to STATE_IDLE with no STATE_ENDED, so
                    // advanceToNextVideo() never fired and the session's
                    // playWhenReady (which the notification reflects)
                    // never got corrected either.
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        val cause = error.cause
                        val causeDetail = if (cause != null) {
                            val top = cause.stackTrace.firstOrNull {
                                it.className.startsWith("dev.sparkynox") || it.className.contains("media3")
                            } ?: cause.stackTrace.firstOrNull()
                            " [cause=${cause.javaClass.simpleName}: ${cause.message?.take(120)} @ $top]"
                        } else ""
                        dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "error ${error.errorCodeName}: ${error.message}$causeDetail")
                        // No connection or a slow one is not a broken video: never skip it, stay on it and retry / ask
                        val netVideoId = lastResolvedVideoId
                        if (netVideoId != null && (!networkUp() || isNetworkError(error))) {
                            onNetworkTrouble(netVideoId)
                            return
                        }
                        val failedVideoId = lastResolvedVideoId
                        val failedTitle = mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
                        val currentItem = mediaController?.currentMediaItem
                        val failingUrl = currentItem?.localConfiguration?.uri?.toString()
                        val failingAudio = currentItem?.requestMetadata?.extras?.getString(dev.sparkynox.sparkytube.player.PlaybackService.EXTRA_AUDIO_URL)

                        // Adaptive audio (itag=140/251) or a newly switched HD quality can 403 while a muxed 360p stream plays fine.
                        val refusedBy = generateSequence<Throwable>(error) { it.cause }
                            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                        val isHttpRefusal = (refusedBy != null && refusedBy.responseCode in listOf(403, 410, 429)) ||
                            (refusedBy == null && error.errorCodeName == "ERROR_CODE_IO_BAD_HTTP_STATUS")

                        // Some GPU/MediaCodec drivers throw IllegalArgumentException in setOutputSurface() during
                        // dual-player handoff. Disable SeamlessSwitch for this session and restart cleanly in-place.
                        val recentSwap = android.os.SystemClock.elapsedRealtime() -
                            dev.sparkynox.sparkytube.player.PlaybackService.lastSeamlessSwapAtMs < 3_000L
                        val isSurfaceHandoffError =
                            error.errorCode == androidx.media3.common.PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK &&
                                (cause is IllegalArgumentException || recentSwap)
                        if (isSurfaceHandoffError && failedVideoId != null && !failingUrl.isNullOrBlank()) {
                            dev.sparkynox.sparkytube.player.PlaybackService.disableSeamlessSwitchForSession(
                                "${cause?.javaClass?.simpleName ?: error.errorCodeName} after swap"
                            )
                            val sameErrCount = if (failedVideoId == lastErroredVideoId) ++consecutivePlayerErrorCount else {
                                lastErroredVideoId = failedVideoId
                                consecutivePlayerErrorCount = 1
                                1
                            }
                            if (sameErrCount <= 2) {
                                rememberSpot(failedVideoId)
                                qualitySwitchSeq++
                                dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
                                playOnController(
                                    streamUrl = failingUrl,
                                    title = failedTitle,
                                    isHls = false,
                                    startPositionMs = bestPosition(),
                                    audioUrl = failingAudio,
                                    videoId = failedVideoId,
                                    audioOnly = isAudioOnlyStream,
                                )
                                return
                            }
                        }

                        // Ignore duplicate retries from a dying MediaItem while we are already re-resolving this video;
                        // otherwise resolveGeneration keeps bumping and throws away working LazyAria/NewPipe results.
                        if (failedVideoId != null && isResolving && activeResolveVideoId == failedVideoId) {
                            mediaController?.stop()
                            return
                        }

                        if (failedVideoId != null && dev.sparkynox.sparkytube.extractor.LazyAria.failed(failedVideoId, failingUrl, failingAudio)) {
                            rememberSpot(failedVideoId)
                            dev.sparkynox.sparkytube.extractor.StreamExtractor.invalidate(failedVideoId)
                            dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
                            mediaController?.stop()
                            keepMiniOnce = isMiniPlayerActive
                            lastResolvedVideoId = null
                            resolveAndPlayNative(failedVideoId, fallbackTitle = failedTitle)
                            lastResolvedVideoId = failedVideoId
                            return
                        }

                        val failingClient = dev.sparkynox.sparkytube.extractor.ClientHealth.clientFromUrl(failingUrl ?: failingAudio)
                        if (failedVideoId != null && isHttpRefusal && (failingAudio != null || isAudioOnlyStream) && muxedRescueTriedForId != failedVideoId) {
                            val muxedOnly = currentQualities.filter {
                                it.audioUrl == null && it.url != failingUrl && it.url.isNotBlank() &&
                                    (failingClient == null || dev.sparkynox.sparkytube.extractor.ClientHealth.clientFromUrl(it.url) != failingClient)
                            }
                            val muxed = muxedOnly.minByOrNull { kotlin.math.abs(it.resolutionValue - 360) }
                            if (muxed != null) {
                                muxedRescueTriedForId = failedVideoId
                                dev.sparkynox.sparkytube.logs.LogRecorder.i("Player", "adaptive/audio-only stream refused, rescuing $failedVideoId with muxed ${muxed.label}")
                                rememberSpot(failedVideoId)
                                // Drop refused adaptive entries and cancel any standby switch so Auto cannot bounce back to HTTP 403.
                                qualitySwitchSeq++
                                dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
                                currentQualities = muxedOnly
                                topQuality = currentQualities.size > 1
                                currentQualityLabel = muxed.label
                                updateWatchSourceLabel("Progressive (muxed)")
                                playOnController(muxed.url, failedTitle, isHls = false, startPositionMs = bestPosition(), audioUrl = null, videoId = failedVideoId, audioOnly = false)
                                return
                            }
                        }

                        if (failedVideoId != null && failedVideoId == lastErroredVideoId) {
                            consecutivePlayerErrorCount++
                        } else {
                            lastErroredVideoId = failedVideoId
                            consecutivePlayerErrorCount = 1
                        }

                        if (failedVideoId != null && isHttpRefusal) {
                            dev.sparkynox.sparkytube.extractor.LazyLunoResolver.onRefused(failedVideoId, failingUrl ?: failingAudio)
                            // age-gated and googlevideo said no: re-resolving gives the same answer, YouTube's own signed-in page plays it
                            if (dev.sparkynox.sparkytube.history.AgeRestrictedStore.has(this@MainActivity, failedVideoId) &&
                                dev.sparkynox.sparkytube.auth.Session.loggedIn
                            ) {
                                consecutivePlayerErrorCount = 0
                                stopNativePlayback()
                                playInYouTubePage(failedVideoId)
                                return
                            }
                        }

                        if (consecutivePlayerErrorCount <= 3 && failedVideoId != null) {
                            // Drop the cached (bad) entry, stop ExoPlayer from retrying the dead URL in the background,
                            // and re-resolve the SAME video fresh (different server/client) rather than skipping it outright.
                            rememberSpot(failedVideoId)
                            dev.sparkynox.sparkytube.extractor.StreamExtractor.invalidate(failedVideoId)
                            dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
                            mediaController?.stop()
                            keepMiniOnce = isMiniPlayerActive
                            lastResolvedVideoId = null
                            resolveAndPlayNative(failedVideoId, fallbackTitle = failedTitle)
                            lastResolvedVideoId = failedVideoId
                        } else {
                            consecutivePlayerErrorCount = 0
                            playSeq++
                            val wasPlaying = bestPosition() >= 5_000L
                            mediaController?.stop()
                            dev.sparkynox.sparkytube.logs.LogRecorder.w("Player", "gave up on ${failedVideoId} after repeated errors (autoplay=$lastOpenAuto, wasPlaying=$wasPlaying): ${error.errorCodeName}")
                            if ((!lastOpenAuto || wasPlaying) && failedVideoId != null) {
                                // Never randomly skip a video the user tapped OR was already listening to (>= 5s).
                                retryVideoId = failedVideoId
                                showRetryBar("Couldn't keep playing — tap Retry", true)
                            } else {
                                advanceToNextVideo(force = true)
                            }
                        }
                    }
                })
                setupCustomPlayerControls()
                attachPlayerControls()

                // Flush anything that was requested before we got here.
                pendingPlay?.let { pending ->
                    pendingPlay = null
                    playOnController(pending.streamUrl, pending.title, pending.isHls, pending.startPositionMs, pending.audioUrl, pending.videoId, audioOnly = pending.audioOnly)
                }
            } catch (e: Exception) {
                // Controller connection failed (service crashed on start, etc.)
                // — native playback won't be available this session. Since
                // WebView video is permanently blocked (see AdBlockEngine),
                // resolveAndPlayNative's error dialog is what the user sees
                // if this happens right before they try to play something.
            }
        }, MoreExecutors.directExecutor())
    }


    private var isPlayerFullscreen = false
    private var miniSwipeDy = 0f // how far the video was dragged down in the normal screen
    // Holds whatever view WebChromeClient.onShowCustomView hands us
    // (Crunchyroll's own fullscreen video element) and the callback to
    // invoke when exiting -- separate from the native ExoPlayer fullscreen
    // toggle above, since Crunchyroll plays through WebView's own player,
    // not the native one.
    private var fullscreenVideoView: android.view.View? = null
    private var fullscreenVideoCallback: android.webkit.WebChromeClient.CustomViewCallback? = null
    // True while the player is collapsed into the floating mini-player box.
    // Mutually exclusive with isPlayerFullscreen in practice (you can't
    // fullscreen a video that's currently minimized -- the fullscreen
    // button lives on the full player's controls, which aren't visible
    // while minimized).
    private var isMiniPlayerActive = false
    // The exoPlayerView's original FrameLayout.LayoutParams from
    // webViewContainer, captured once before the first minimize so
    // restoring it later doesn't have to guess sizes/gravity back.
    private var originalPlayerLayoutParams: android.widget.FrameLayout.LayoutParams? = null
    // Raw touch state for dragging the mini-player box around the screen.
    private var miniPlayerDragStartX = 0f
    private var miniPlayerDragStartY = 0f
    private var miniPlayerDragStartMarginEnd = 0
    private var miniPlayerDragStartMarginBottom = 0
    private var miniPlayerTouchDownX = 0f
    private var miniPlayerTouchDownY = 0f

    /**
     * Wires every button in our custom controller layout
     * (exo_player_controls.xml) manually. None of exo_prev/exo_play_pause/
     * exo_next/exo_quality_gear/exo_fullscreen_toggle are Media3's actual
     * built-in control IDs (an earlier version of this file assumed
     * exo_prev/exo_play_pause/exo_next were — they aren't, which caused an
     * "Unresolved reference" build failure), so nothing here is auto-bound
     * by PlayerView. Only the seek bar (exo_progress), position/duration
     * text, and buffering spinner use Media3's real IDs and get automatic
     * behavior.
     */
    private var videoScale = 1f
    private var videoTranslationX = 0f
    private var videoTranslationY = 0f

    // Force-resume: tracks whether the video is paused because the user
    // actually tapped pause, vs. paused for some other reason (buffering
    // stall recovering into a paused state, a transient network drop,
    // etc.). Only the former should stay paused -- anything else gets
    // resumed automatically. Defaults true so a freshly-loaded video
    // that hasn't started playing yet doesn't trigger an unwanted
    // auto-resume before playback has even begun.
    private var userInitiatedPause = true

    /**
     * Audio-only playback: hides just the video surface (exo_content_frame)
     * so the screen shows an album-art-style black area while audio keeps
     * playing through the same ExoPlayer/MediaSession -- no separate
     * playback pipeline, so background audio, the notification, and
     * lock-screen controls all keep working exactly as they do for video.
     * The invisible background WebView (real YouTube watch-history
     * tracking) is untouched by this -- it doesn't care whether the video
     * surface is visible on screen.
     */
    private var isMusicModeActive = false
    private var isAudioOnlyStream = false

    private fun updateWatchSourceLabel(streamKind: String) {
        val extractorLabel = dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this).name
        nav.watchSourceLabel = listOf(extractorLabel, StreamExtractor.formatQualityLabel(currentQualityLabel), streamKind)
            .filter { it.isNotBlank() }.joinToString(" • ")
    }

    private fun musicOnlyAudioUrl(
        fallbackAudioUrl: String? = null,
        qualities: List<StreamExtractor.QualityOption> = currentQualities,
        audioTracks: List<StreamExtractor.AudioTrackOption> = currentAudioTracks,
        preferredAudioLabel: String = currentAudioTrackLabel,
        downloadAudios: List<StreamExtractor.DownloadAudioOption> = currentDownloadAudios,
    ): String? {
        val preferred = audioTracks.firstOrNull {
            preferredAudioLabel.isNotBlank() && it.label == preferredAudioLabel && it.url.isNotBlank()
        }?.url
        if (preferred != null) return preferred
        if (!fallbackAudioUrl.isNullOrBlank()) return fallbackAudioUrl
        qualities.firstNotNullOfOrNull { q -> q.audioUrl?.takeIf { it.isNotBlank() } }?.let { return it }
        val bps = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
        val slow = bps in 1..200_000L
        val dl = downloadAudios.filter { it.url.isNotBlank() }
        return (if (slow) dl.minByOrNull { it.kbps } else dl.maxByOrNull { it.kbps })?.url
    }

    private fun musicModeTargetVideoQuality(): StreamExtractor.QualityOption? {
        return currentQualities.firstOrNull { it.label == currentQualityLabel && it.url.isNotBlank() }
            ?: dev.sparkynox.sparkytube.extractor.StreamExtractor.pickSmartQuality(
                currentQualities,
                dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this),
            )?.takeIf { it.url.isNotBlank() }
            ?: currentQualities.firstOrNull { it.url.isNotBlank() }
    }

    private fun syncStreamForMusicMode(): Boolean {
        val c = mediaController
        val targetVideoId = lastResolvedVideoId
        if (c == null || !isNativePlaybackActive || isLiveStream || targetVideoId == null) return false

        val curItem = c.currentMediaItem
        val curUri = curItem?.localConfiguration?.uri?.toString()
        val curAudio = curItem?.requestMetadata?.extras?.getString(dev.sparkynox.sparkytube.player.PlaybackService.EXTRA_AUDIO_URL)
        val currentTitle = c.mediaMetadata.title?.toString() ?: ""
        val isActivelyPlaying = c.playbackState == Player.STATE_READY && c.isPlaying

        if (isMusicModeActive) {
            if (isAudioOnlyStream) {
                // Cancel any in-flight switch back to video if user toggled Music Mode ON again quickly.
                qualitySwitchSeq++
                dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
                return false
            }
            val audioOnlyUrl = musicOnlyAudioUrl(fallbackAudioUrl = curAudio) ?: return false
            if (curUri == audioOnlyUrl && curAudio == null) {
                isAudioOnlyStream = true
                updateWatchSourceLabel("Audio-only (Music)")
                return false
            }
            val seq = ++qualitySwitchSeq
            if (!isActivelyPlaying) {
                playOnController(
                    streamUrl = audioOnlyUrl,
                    title = currentTitle,
                    isHls = false,
                    startPositionMs = bestPosition(),
                    audioUrl = null,
                    videoId = targetVideoId,
                    audioOnly = true,
                )
                updateWatchSourceLabel("Audio-only (Music)")
                return true
            }
            val nextItem = buildMediaItem(audioOnlyUrl, currentTitle, isHls = false, audioUrl = null, videoId = targetVideoId)
            dev.sparkynox.sparkytube.player.PlaybackService.switchQualitySeamless(
                mediaItem = nextItem,
                allowRestartFallback = true,
                onSwitched = {
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                    isAudioOnlyStream = true
                    consecutivePlayerErrorCount = 0
                    updateWatchSourceLabel("Audio-only (Music)")
                },
                onFallback = {
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId || !isNativePlaybackActive) return@switchQualitySeamless
                    fallbackWarmAndSwap(
                        seq, targetVideoId, audioOnlyUrl, null, curAudio,
                        currentTitle, null, "audio-only", fromSmartAuto = false,
                        audioOnly = true,
                    ) {
                        if (seq == qualitySwitchSeq && lastResolvedVideoId == targetVideoId) {
                            updateWatchSourceLabel("Audio-only (Music)")
                        }
                    }
                },
                onFailed = { code ->
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                    dev.sparkynox.sparkytube.logs.LogRecorder.w("MusicMode", "audio-only swap refused (code=$code), keeping video track disabled")
                },
            )
            return true
        } else {
            if (!isAudioOnlyStream) {
                qualitySwitchSeq++
                dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
                return false
            }
            val targetVideo = musicModeTargetVideoQuality() ?: return false
            val preferredTrackUrl = currentAudioTracks.firstOrNull {
                currentAudioTrackLabel.isNotBlank() && it.label == currentAudioTrackLabel && it.url.isNotBlank()
            }?.url
            val targetAudio = if (targetVideo.audioUrl != null) (preferredTrackUrl ?: targetVideo.audioUrl) else null
            val displayLabel = StreamExtractor.formatQualityLabel(targetVideo.label, targetVideo.resolutionValue)
            val streamKind = if (targetAudio != null) "Adaptive (video+audio)" else "Progressive (muxed)"
            val seq = ++qualitySwitchSeq
            if (!isActivelyPlaying) {
                currentQualityLabel = targetVideo.label
                playOnController(
                    streamUrl = targetVideo.url,
                    title = currentTitle,
                    isHls = false,
                    startPositionMs = bestPosition(),
                    audioUrl = targetAudio,
                    videoId = targetVideoId,
                    audioOnly = false,
                )
                updateWatchSourceLabel(streamKind)
                armMusicRevealFallback()
                return true
            }
            val nextItem = buildMediaItem(targetVideo.url, currentTitle, isHls = false, audioUrl = targetAudio, videoId = targetVideoId)
            dev.sparkynox.sparkytube.player.PlaybackService.switchQualitySeamless(
                mediaItem = nextItem,
                allowRestartFallback = true,
                onSwitched = {
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                    isAudioOnlyStream = false
                    currentQualityLabel = targetVideo.label
                    consecutivePlayerErrorCount = 0
                    updateWatchSourceLabel(streamKind)
                    armMusicRevealFallback()
                },
                onFallback = {
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId || !isNativePlaybackActive) return@switchQualitySeamless
                    fallbackWarmAndSwap(
                        seq, targetVideoId, targetVideo.url, targetAudio, curAudio,
                        currentTitle, targetVideo.label, displayLabel, fromSmartAuto = false,
                        audioOnly = false,
                    ) {
                        if (seq == qualitySwitchSeq && lastResolvedVideoId == targetVideoId) {
                            updateWatchSourceLabel(streamKind)
                            armMusicRevealFallback()
                        }
                    }
                },
                onFailed = {
                    if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                    android.widget.Toast.makeText(this, "Couldn't switch to $displayLabel (keeping audio-only)", android.widget.Toast.LENGTH_SHORT).show()
                },
            )
            return true
        }
    }

    private fun toggleMusicMode() {
        isMusicModeActive = !isMusicModeActive
        if (isMusicModeActive) dev.sparkynox.sparkytube.telemetry.Telemetry.count(this, "music_mode")
        // Global setting -- persists across videos and app restarts
        // until the user explicitly turns it off again, not a
        // per-video/per-session flag.
        dev.sparkynox.sparkytube.settings.SettingsPrefs.setMusicModeActive(this, isMusicModeActive)
        val c = mediaController
        val id = controllerVideoId
        val posBefore = if (c != null && c.duration > 0 && c.currentPosition > 0) c.currentPosition
            else if (lastGoodPosId == id) lastGoodPos else 0L
        dev.sparkynox.sparkytube.logs.LogRecorder.d("MusicMode", "toggle -> music=$isMusicModeActive id=$id pos=${posBefore}ms")
        val willSwapToVideo = !isMusicModeActive && isAudioOnlyStream && !isLiveStream &&
            isNativePlaybackActive && musicModeTargetVideoQuality() != null
        applyMusicModeVisual(deferVideoRevealSeek = willSwapToVideo)
        val swapped = syncStreamForMusicMode()
        // flipping the video track can make a stale / slow stream reload, make sure it comes back to the same spot
        if (!swapped && c != null && id != null && posBefore > 5_000) {
            for (delay in longArrayOf(1500L, 4000L, 8000L)) {
                pollHandler.postDelayed({
                    val cc = mediaController ?: return@postDelayed
                    if (controllerVideoId == id && !isResolving && cc.currentPosition < posBefore - 5_000) {
                        cc.seekTo(posBefore)
                    }
                }, delay)
            }
        }
    }

    // music mode picture: transparent player + a copy inside the mini player, see ui/MusicModeArt.kt
    private val lyricsUi = dev.sparkynox.sparkytube.lunokit.lyrics.LyricsUiState()

    private fun setupLyricsLayer() {
        binding.musicLyricsCompose.setContent {
            dev.sparkynox.sparkytube.lunokit.lyrics.LyricsLayer(
                ui = lyricsUi,
                controller = { mediaController },
                videoId = { lastResolvedVideoId },
                title = { mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle },
                channel = { nav.watchInfo?.channelName },
            )
        }
    }

    private val musicArt by lazy {
        setupLyricsLayer()
        dev.sparkynox.sparkytube.ui.MusicModeArt(
            big = binding.musicModeThumbnail,
            mini = binding.miniPlayerContainer,
            player = playerView,
            musicOn = { isMusicModeActive },
            miniOn = { isMiniPlayerActive },
            nativeActive = { isNativePlaybackActive },
            videoId = { lastResolvedVideoId },
            lyrics = binding.musicLyricsCompose,
            lyricsUi = lyricsUi,
        )
    }

    private var musicVisualWasOn = false

    private fun armMusicRevealFallback() {
        val contentFrame = playerView.findViewById<View>(
            androidx.media3.ui.R.id.exo_content_frame
        )
        musicRevealFallbackRunnable?.let { pollHandler.removeCallbacks(it) }
        val fb = Runnable {
            if (!isMusicModeActive && isNativePlaybackActive) {
                contentFrame?.visibility = View.VISIBLE
                binding.musicModeThumbnail.visibility = View.GONE
            }
        }
        musicRevealFallbackRunnable = fb
        pollHandler.postDelayed(fb, 1200L)
    }

    private fun applyMusicModeVisual(deferVideoRevealSeek: Boolean = false) {
        val controller = mediaController

        if (isMusicModeActive) {
            musicVisualWasOn = true
            musicRevealFallbackRunnable?.let { pollHandler.removeCallbacks(it) }
            musicRevealFallbackRunnable = null
            // Actually disable the video track rather than just hiding
            // the surface -- setTrackTypeDisabled(TRACK_TYPE_VIDEO, true)
            // tells ExoPlayer to stop decoding/rendering video frames
            // entirely, not merely stop drawing them. This is what
            // removes the wasted CPU/battery/bandwidth cost of decoding
            // video the user can't even see; the old approach (just
            // hiding the surface) left the video decoder running the
            // whole time.
            controller?.trackSelectionParameters = controller?.trackSelectionParameters
                ?.buildUpon()
                ?.setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                ?.build() ?: androidx.media3.common.TrackSelectionParameters.DEFAULT

            // exoPlayerView itself stays VISIBLE (not hidden) -- only its
            // inner video surface (exo_content_frame) goes invisible, so
            // the thumbnail behind it shows through. Bug fix: this used
            // to hide the whole PlayerView and put the thumbnail as a
            // clickable overlay on top of it, which meant taps never
            // reached the actual play/pause/seek/music-mode controls
            // underneath -- there was no way to control playback at all
            // while in music mode. Keeping the real PlayerView on top and
            // touchable fixes that with no extra tap-forwarding needed.
            playerView.visibility = View.VISIBLE
            val contentFrame = playerView.findViewById<View>(
                androidx.media3.ui.R.id.exo_content_frame
            )
            contentFrame?.visibility = View.INVISIBLE
            binding.musicModeThumbnail.visibility = View.VISIBLE

            // Fallback background (moonlit night scene) instead of a flat
            // black placeholder/error state -- shown immediately while
            // the real thumbnail loads, and stays up if the thumbnail
            // request ever fails, so music mode never shows a plain
            // black screen.
            dev.sparkynox.sparkytube.ui.ThumbLoader.load(binding.musicModeThumbnail, lastResolvedVideoId, R.drawable.music_mode_bg)
        } else {
            val contentFrame = playerView.findViewById<View>(
                androidx.media3.ui.R.id.exo_content_frame
            )
            controller?.trackSelectionParameters = controller?.trackSelectionParameters
                ?.buildUpon()
                ?.setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                ?.build() ?: androidx.media3.common.TrackSelectionParameters.DEFAULT
            playerView.visibility = if (isNativePlaybackActive) View.VISIBLE else View.GONE
            if (musicVisualWasOn && isNativePlaybackActive) {
                // Keep album art visible until ExoPlayer paints the decoded keyframe (zero black flash).
                musicRevealFallbackRunnable?.let { pollHandler.removeCallbacks(it) }
                musicRevealFallbackRunnable = null
                if (!deferVideoRevealSeek) {
                    armMusicRevealFallback()
                    playerView.post {
                        val c = mediaController ?: return@post
                        val pos = c.currentPosition
                        if (pos >= 4_000L && c.playbackState == Player.STATE_READY) {
                            c.seekTo(pos)
                        }
                    }
                }
            } else {
                contentFrame?.visibility = View.VISIBLE
                binding.musicModeThumbnail.visibility = View.GONE
            }
            musicVisualWasOn = false
        }

        musicArt.sync()

        val musicModeBtn = playerView.findViewById<android.widget.ImageButton>(R.id.exo_music_mode_btn)
        musicModeBtn?.setColorFilter(
            if (isMusicModeActive) resources.getColor(R.color.accent, theme) else android.graphics.Color.WHITE
        )
    }

    // Cycles through these on tap rather than opening a picker dialog --
    // playback speed is changed often enough mid-video that a one-tap
    // cycle (matching how the button already shows the current value) is
    // faster than a dialog for the common case; the fixed step order
    // also makes the button's next value predictable without looking.
    private val PLAYBACK_SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    private var currentPlaybackSpeed = 1f
    private var isPlayerLocked by androidx.compose.runtime.mutableStateOf(false)
    // ad-block deltas are tracked inside StatsStore.syncAdsBlocked()

    private fun formatSpeedLabel(speed: Float): String {
        // "1x" not "1.0x" for the common case -- 0.5x/1.5x still show
        // their decimal since dropping it there would be ambiguous.
        return if (speed == speed.toInt().toFloat()) "${speed.toInt()}x" else "${speed}x"
    }

    private fun maybeHaptic(view: View = playerView, kind: Int = android.view.HapticFeedbackConstants.CLOCK_TICK) {
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isHapticsEnabled(this)) {
            runCatching { view.performHapticFeedback(kind) }
        }
    }

    private fun applyChosenSpeed(f: Float) {
        currentPlaybackSpeed = f
        mediaController?.setPlaybackSpeed(f)
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isRememberSpeedEnabled(this)) {
            dev.sparkynox.sparkytube.settings.SettingsPrefs.setDefaultSpeed(this, f)
        }
    }

    private fun copyTimestampLink() {
        val vid = lastResolvedVideoId ?: controllerVideoId
        if (vid.isNullOrBlank()) {
            android.widget.Toast.makeText(this, "No video playing", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val sec = (bestPosition() / 1000L).coerceAtLeast(0L)
        val link = if (sec > 0L) "https://youtu.be/$vid?t=$sec" else "https://youtu.be/$vid"
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("YouTube link", link))
        android.widget.Toast.makeText(this, "Copied link at ${formatChapterTime(sec * 1000L)}", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun captureVideoFrame() {
        val surface = playerView.videoSurfaceView
        dev.sparkynox.sparkytube.ui.FrameCapture.captureVideoFrame(
            context = this,
            surface = surface,
            videoId = lastResolvedVideoId,
            handler = pollHandler,
            runIo = { block, onDone ->
                lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                    val ok = block()
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onDone(ok) }
                }
            },
            onToast = { msg -> android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show() },
        )
    }

    private fun updateFullscreenLetterbox(tintColor: Int? = null) {
        if (!isPlayerFullscreen || !dev.sparkynox.sparkytube.settings.SettingsPrefs.isAmbientLetterboxEnabled(this)) {
            playerView.setBackgroundColor(android.graphics.Color.BLACK)
            return
        }
        if (tintColor != null) {
            playerView.background = dev.sparkynox.sparkytube.ui.FrameCapture.buildAmbientLetterbox(tintColor)
            return
        }
        val vid = lastResolvedVideoId ?: return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val color = dev.sparkynox.sparkytube.ui.FrameCapture.sampleThumbnailColor(vid)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (isPlayerFullscreen && lastResolvedVideoId == vid &&
                    dev.sparkynox.sparkytube.settings.SettingsPrefs.isAmbientLetterboxEnabled(this@MainActivity)
                ) {
                    updateFullscreenLetterbox(color)
                }
            }
        }
    }

    // Compose controls on top of the player, see ui/PlayerControls.kt
    private var playerControlsAttached = false
    private fun attachPlayerControls() {
        if (playerControlsAttached) return
        playerControlsAttached = true
        val speedLabelHolder = android.widget.TextView(this)
        dev.sparkynox.sparkytube.ui.PlayerBridge.positionMs = { bestPosition() }
        dev.sparkynox.sparkytube.ui.PlayerBridge.seekTo = { ms -> mediaController?.seekTo(ms) }
        dev.sparkynox.sparkytube.captions.Captions.attach(playerView) { mediaController }
        dev.sparkynox.sparkytube.ui.attachComposePlayerControls(
            playerView,
            dev.sparkynox.sparkytube.ui.PlayerControlsHost(
                controller = { mediaController },
                enabled = { playerView.useController },
                loading = { isResolving && (!isNativePlaybackActive || lastResolvedVideoId != controllerVideoId) },
                title = {
                    mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
                },
                speedLabel = { formatSpeedLabel(currentPlaybackSpeed) },
                musicOn = { isMusicModeActive },
                downloadEnabled = { dev.sparkynox.sparkytube.settings.SettingsPrefs.isDownloadEnabled(this) },
                audioTracks = { currentAudioTracks.size },
                onMinimize = { minimizePlayer() },
                onFullscreen = { toggleFullscreenPlayer() },
                onDownload = { showDownloadQualityPicker() },
                onDownloadsList = { startActivity(Intent(this, dev.sparkynox.sparkytube.download.DownloadsActivity::class.java)) },
                onQuality = { showQualityPicker() },
                onAudio = { showAudioTrackPicker() },
                onMusic = { toggleMusicMode() },
                onSpeed = { showSpeedPicker() },
                qualityLabel = {
                    if (currentQualities.isNotEmpty() || hlsTrackOptions().isEmpty()) {
                        StreamExtractor.formatQualityLabel(currentQualityLabel.ifBlank { "Auto" })
                    } else {
                        currentHlsQualityLabel()
                    }
                },
                qualities = {
                    if (currentQualities.isNotEmpty()) {
                        currentQualities.map { StreamExtractor.formatQualityLabel(it.label, it.resolutionValue) }
                    } else {
                        hlsTrackOptions().map { it.first }
                    }
                },
                onPickQuality = { idx ->
                    if (currentQualities.isNotEmpty()) {
                        applyQuality(idx)
                    } else {
                        hlsTrackOptions().getOrNull(idx)?.let { applyHlsHeight(it.second) }
                    }
                },
                speed = { currentPlaybackSpeed },
                speeds = PLAYBACK_SPEEDS.toList(),
                setSpeed = { f ->
                    speedLabelHolder.text = formatSpeedLabel(f)
                    applyChosenSpeed(f)
                },
                sleepPause = {
                    userInitiatedPause = true
                    mediaController?.pause()
                },
                onAudioFx = { startActivity(Intent(this, dev.sparkynox.sparkytube.fx.AudioFxActivity::class.java)) },
                isLive = { isLiveStream },
                fullscreenResizeMode = { dev.sparkynox.sparkytube.settings.SettingsPrefs.getFullscreenResizeMode(this) },
                setFullscreenResizeMode = { mode ->
                    dev.sparkynox.sparkytube.settings.SettingsPrefs.setFullscreenResizeMode(this, mode)
                    if (isPlayerFullscreen) applyFullscreenResizeMode(mode)
                },
                fallbackDurationMs = { currentDurationMs },
                chapters = { currentChapters },
                onOpenChapters = { showChapterList() },
                onCopyTimestamp = { copyTimestampLink() },
                onScreenshot = { captureVideoFrame() },
                thumbnailUrl = { lastResolvedVideoId?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" } },
                isFullscreen = { isPlayerFullscreen },
                isLocked = { isPlayerLocked },
                onToggleLock = {
                    isPlayerLocked = !isPlayerLocked
                    if (isPlayerLocked) dev.sparkynox.sparkytube.ui.PlayerControlsVisibility.poke()
                },
                onPlayPause = {
                    mediaController?.let { c ->
                        userInitiatedPause = c.isPlaying
                        if (c.isPlaying) c.pause() else c.play()
                    }
                },
                onPrevious = { skipPrevious() },
                onNext = { advanceToNextVideo(force = true) },
                hasPrevious = { bestPosition() > 5_000L || nav.hasPreviousVideo() },
                hasNext = { nav.userQueue.isNotEmpty() || nav.queue.isNotEmpty() || nav.related.isNotEmpty() || !lastResolvedVideoId.isNullOrBlank() },
            )
        )
    }

    // same kind of list as the quality picker
    private fun showSpeedPicker() {
        dev.sparkynox.sparkytube.player.PlayerDialogs.showSpeedPicker(
            this, PLAYBACK_SPEEDS, currentPlaybackSpeed, ::formatSpeedLabel,
        ) { applyChosenSpeed(it) }
    }

    private fun cyclePlaybackSpeed(speedBtn: android.widget.TextView) {
        val currentIndex = PLAYBACK_SPEEDS.indexOfFirst { it == currentPlaybackSpeed }.coerceAtLeast(0)
        val nextIndex = (currentIndex + 1) % PLAYBACK_SPEEDS.size
        val nextSpeed = PLAYBACK_SPEEDS[nextIndex]
        speedBtn.text = formatSpeedLabel(nextSpeed)
        applyChosenSpeed(nextSpeed)
    }

    /**
     * Pinch-to-zoom on the video surface. Scales/pans the PlayerView itself
     * (clipped by its parent FrameLayout) rather than anything inside
     * ExoPlayer's own rendering — this is purely a view-transform, so it
     * works the same regardless of resize mode or video aspect ratio.
     * Double-tap resets back to the normal 1x view.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupPlayerZoomGesture() {
        val scaleDetector = android.view.ScaleGestureDetector(
            this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    videoScale = (videoScale * detector.scaleFactor).coerceIn(1f, 4f)
                    clampVideoTranslation()
                    applyVideoTransform()
                    return true
                }
            }
        )

        val gestureDetector = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: android.view.MotionEvent): Boolean {
                    miniSwipeDy = 0f
                    // Reset so a fresh swipe seeds from the system's
                    // actual current volume, not a stale value left over
                    // from the last swipe (which could be off if the
                    // user changed volume via the hardware buttons or
                    // notification slider in between).
                    volumeFraction = -1f
                    return false
                }

                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
                    dev.sparkynox.sparkytube.ui.PlayerControlsVisibility.toggle()
                    hideSystemBarsInFullscreen()
                    return false
                }

                override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                    if (isPlayerLocked) return true
                    if (videoScale > 1f) {
                        // Already zoomed in — double-tap resets back to normal
                        // instead of seeking, since a zoomed view makes the
                        // left/right-half seek gesture ambiguous to aim.
                        videoScale = 1f
                        videoTranslationX = 0f
                        videoTranslationY = 0f
                        applyVideoTransform()
                        return true
                    }

                    val controller = mediaController ?: return true
                    val viewWidth = playerView.width
                    if (viewWidth <= 0) return true

                    val seekMs = 10_000L
                    maybeHaptic()
                    if (e.x < viewWidth / 2f) {
                        controller.seekTo((controller.currentPosition - seekMs).coerceAtLeast(0))
                        showSeekFeedback(isForward = false)
                    } else {
                        val target = (controller.currentPosition + seekMs).coerceAtMost(controller.duration.coerceAtLeast(0))
                        controller.seekTo(target)
                        showSeekFeedback(isForward = true)
                    }
                    return true
                }

                override fun onScroll(
                    e1: android.view.MotionEvent?,
                    e2: android.view.MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (isPlayerLocked) return false
                    if (videoScale > 1f) {
                        videoTranslationX -= distanceX
                        videoTranslationY -= distanceY
                        clampVideoTranslation()
                        applyVideoTransform()
                        return true
                    }

                    // normal (not fullscreen) screen: swiping the video down shrinks it to the mini player
                    if (!isPlayerFullscreen) {
                        val sy = e1?.y ?: return false
                        val dy = e2.y - sy
                        val dx = e2.x - (e1?.x ?: e2.x)
                        if (!isMiniPlayerActive && kotlin.math.abs(dy) > kotlin.math.abs(dx) && dy > 0f) {
                            if (miniAnimator?.isRunning == true) return true
                            if (!prepareMiniGeometry()) return false
                            miniSwipeDy = dy
                            // 1:1 with the finger: g[1] is how far down the bar is
                            applyMiniProgress((dy / miniGeo!![1]).coerceIn(0f, 1f))
                            return true
                        }
                        return false
                    }

                    if (!dev.sparkynox.sparkytube.settings.SettingsPrefs.isSwipeControlsEnabled(this@MainActivity)) {
                        return false
                    }

                    val startX = e1?.x ?: return false
                    val viewWidth = playerView.width
                    if (viewWidth <= 0) return false

                    // Horizontal swipe in fullscreen -> smooth seek preview committed on finger release
                    if (!isLiveStream && kotlin.math.abs(distanceX) > kotlin.math.abs(distanceY) * 1.3f) {
                        val c = mediaController ?: return false
                        val dur = c.duration.takeIf { it > 0L } ?: currentDurationMs
                        if (dur > 0L) {
                            if (swipeSeekTargetMs < 0L) {
                                swipeSeekOriginMs = c.currentPosition.coerceAtLeast(0L)
                                swipeSeekTargetMs = swipeSeekOriginMs
                            }
                            val totalDx = e2.x - startX
                            val deltaMs = (totalDx / viewWidth * 90_000f).toLong()
                            swipeSeekTargetMs = (swipeSeekOriginMs + deltaMs).coerceIn(0L, dur)
                            val diffSec = (swipeSeekTargetMs - swipeSeekOriginMs) / 1000L
                            val sign = if (diffSec >= 0) "+" else ""
                            showGestureText(
                                "${formatChapterTime(swipeSeekTargetMs)}  (${sign}${diffSec}s)",
                                if (diffSec >= 0) R.drawable.ic_skip_next else R.drawable.ic_skip_previous,
                                hold = true,
                            )
                            return true
                        }
                    }

                    if (swipeSeekTargetMs >= 0L) return true
                    if (kotlin.math.abs(distanceY) <= kotlin.math.abs(distanceX)) return false

                    if (startX < viewWidth / 2f) {
                        adjustBrightness(distanceY)
                    } else {
                        adjustVolume(distanceY)
                    }
                    return true
                }
            }
        ).apply { setIsLongpressEnabled(false) } // the 2x hold has its own snappy 500ms timer

        val slop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        var tapX = 0f
        var tapY = 0f
        playerView.setOnTouchListener { _, event ->
            if (isMiniPlayerActive) {
                // in the bar the picture is just a button, tap or swipe up opens the player. no gestures, no hold speed
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { tapX = event.rawX; tapY = event.rawY }
                    android.view.MotionEvent.ACTION_UP -> {
                        val moved = kotlin.math.hypot(event.rawX - tapX, event.rawY - tapY)
                        val up = tapY - event.rawY
                        if (moved < slop || up > 24 * resources.displayMetrics.density) binding.miniPlayerContainer.performClick()
                    }
                }
                return@setOnTouchListener true
            }
            if (isPlayerLocked) {
                gestureDetector.onTouchEvent(event)
                return@setOnTouchListener true
            }
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    cancelHoldTimer()
                    tapX = event.x
                    tapY = event.y
                    if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isHold2xEnabled(this)) {
                        holdRunnable = Runnable { startHoldSpeed() }.also { pollHandler.postDelayed(it, 500L) }
                    }
                }
                android.view.MotionEvent.ACTION_MOVE ->
                    if (holdBackSpeed == 0f && kotlin.math.hypot(event.x - tapX, event.y - tapY) > slop) cancelHoldTimer()
                android.view.MotionEvent.ACTION_POINTER_DOWN -> cancelHoldTimer()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> cancelHoldTimer()
            }
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            if ((event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) && holdBackSpeed > 0f) {
                mediaController?.setPlaybackSpeed(holdBackSpeed)
                holdBackSpeed = 0f
                hideGestureOverlayNow()
            }
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                if (swipeSeekTargetMs >= 0L) {
                    if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                        mediaController?.seekTo(swipeSeekTargetMs)
                        maybeHaptic()
                    }
                    swipeSeekTargetMs = -1L
                    swipeSeekOriginMs = -1L
                    hideGestureOverlayNow()
                }
            }
            // velocity of the drag, for the flick-to-minimize decision
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
                miniVelocity?.recycle()
                miniVelocity = android.view.VelocityTracker.obtain()
            }
            miniVelocity?.addMovement(event)
            // finger lifted after dragging the video down: finish the move into the bar, or slide back
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                if (miniGeo != null && miniSwipeDy > 0f && !isPlayerFullscreen && !isMiniPlayerActive) {
                    miniVelocity?.computeCurrentVelocity(1000)
                    val vy = miniVelocity?.yVelocity ?: 0f
                    val commit = event.actionMasked == android.view.MotionEvent.ACTION_UP && (miniProgress > 0.28f || vy > 1400f)
                    miniSwipeDy = 0f
                    settleMini(commit)
                }
                miniVelocity?.recycle()
                miniVelocity = null
            }
            // Let PlayerView's own controls (play/pause/seek tap) still
            // receive the event too — we're only adding zoom/pan/double-tap-
            // seek on top, not replacing normal tap-to-show-controls behavior.
            false
        }
    }

    /**
     * Brief Toast feedback for double-tap seek, since there's no dedicated
     * "+10s" overlay animation wired up — this at least confirms the tap
     * registered and which direction it seeked.
     */
    private fun showSeekFeedback(isForward: Boolean) {
        showGestureText(
            if (isForward) "+10 seconds" else "-10 seconds",
            if (isForward) R.drawable.ic_skip_next else R.drawable.ic_skip_previous,
        )
    }

    // speed before a hold-to-2x, 0 = no hold going on
    private var holdBackSpeed = 0f
    private var holdRunnable: Runnable? = null
    private var swipeSeekOriginMs = -1L
    private var swipeSeekTargetMs = -1L

    private fun cancelHoldTimer() {
        holdRunnable?.let { pollHandler.removeCallbacks(it) }
        holdRunnable = null
    }

    // finger stayed down for 500ms on the video: play at 2x until it lifts
    private fun startHoldSpeed() {
        holdRunnable = null
        val c = mediaController ?: return
        if (isPlayerLocked || videoScale > 1f || isMiniPlayerActive || isLiveStream || !c.isPlaying || holdBackSpeed > 0f) return
        holdBackSpeed = currentPlaybackSpeed
        c.setPlaybackSpeed(2f)
        maybeHaptic(kind = android.view.HapticFeedbackConstants.LONG_PRESS)
        showGestureText("2x >>", R.drawable.ic_skip_next, hold = true)
    }

    private fun hideGestureOverlayNow() {
        gestureOverlayHideRunnable?.let { pollHandler.removeCallbacks(it) }
        binding.gestureOverlay.animate().alpha(0f).setDuration(150).withEndAction {
            binding.gestureOverlay.visibility = View.GONE
        }.start()
    }

    /** The volume / brightness overlay with a line of text instead of the level bar: "+10 seconds", "2x speed". */
    private fun showGestureText(text: String, iconRes: Int, hold: Boolean = false) {
        val overlay = binding.gestureOverlay
        binding.gestureOverlayIcon.setImageResource(iconRes)
        binding.gestureOverlayMascot.setImageResource(R.drawable.mascot_happy)
        binding.gestureOverlayBar.visibility = View.GONE
        binding.gestureOverlayPercent.text = text
        overlay.visibility = View.VISIBLE
        overlay.alpha = 1f
        gestureOverlayHideRunnable?.let { pollHandler.removeCallbacks(it) }
        if (hold) return // stays until the finger lifts
        val r = Runnable {
            overlay.animate().alpha(0f).setDuration(200).withEndAction { overlay.visibility = View.GONE }.start()
        }
        gestureOverlayHideRunnable = r
        pollHandler.postDelayed(r, 650)
    }

    // Total swipe distance (px) needed to go from 0% to 100% -- tuned so a
    // full top-to-bottom swipe across a typical phone screen roughly covers
    // the whole range, not so sensitive that a small scrub jumps volume/
    // brightness drastically.
    private val gestureSwipeRangePx = 600f

    // System STREAM_MUSIC only has ~15 discrete steps on most phones, so
    // naively converting a swipe delta straight to an int volume every
    // single onScroll call means each call rounds independently -- small
    // swipes either do nothing (rounds back to the same int) or jump by
    // a whole step at once (6-7% on a 15-step range), which is what was
    // reading as "jumps 5-7% randomly" instead of smooth. Fix: track the
    // real position as a float across calls, only push it to the system
    // once it's crossed into a new int step.
    private var volumeFraction: Float = -1f

    private fun adjustVolume(distanceY: Float) {
        val audioManager = getSystemService(AUDIO_SERVICE) as? android.media.AudioManager ?: return
        val maxVolume = audioManager.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)

        if (volumeFraction < 0f) {
            // first call of a new swipe (or first call ever) -- seed from
            // whatever the system actually has right now
            volumeFraction = audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat()
        }

        val delta = (distanceY / gestureSwipeRangePx) * maxVolume
        volumeFraction = (volumeFraction + delta).coerceIn(0f, maxVolume.toFloat())

        val newVolume = volumeFraction.toInt()
        if (newVolume != audioManager.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)) {
            audioManager.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, newVolume, 0)
            maybeHaptic()
        }
        // percent uses the smooth fractional value, not the stepped int,
        // so the on-screen number/bar itself feels continuous too
        val percent = (volumeFraction * 100f / maxVolume).toInt()
        showGestureFeedback("Volume", percent)
    }

    private fun adjustBrightness(distanceY: Float) {
        val window = this.window
        val currentBrightness = window.attributes.screenBrightness.let {
            if (it < 0f) 0.5f else it // -1 (system default) has no meaningful "current" value to nudge from
        }
        val delta = distanceY / gestureSwipeRangePx
        val newBrightness = (currentBrightness + delta).coerceIn(0.01f, 1f)

        val layoutParams = window.attributes
        layoutParams.screenBrightness = newBrightness
        window.attributes = layoutParams

        showGestureFeedback("Brightness", (newBrightness * 100).toInt())
    }

    /**
     * VidMate-style centered overlay: icon (speaker/brightness) + progress
     * bar + percent text + a mascot image, shown while actively swiping
     * and auto-hidden shortly after the gesture stops. Replaces the old
     * bottom Toast, which was easy to miss and didn't show a visual level.
     */
    private var gestureOverlayHideRunnable: Runnable? = null

    private fun showGestureFeedback(label: String, percent: Int) {
        val overlay = binding.gestureOverlay
        val icon = binding.gestureOverlayIcon
        val bar = binding.gestureOverlayBar
        val percentText = binding.gestureOverlayPercent
        val mascot = binding.gestureOverlayMascot

        val isVolume = label == "Volume"
        icon.setImageResource(
            if (isVolume) {
                if (percent <= 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
            } else {
                R.drawable.ic_brightness
            }
        )
        // Two cute mascot expressions -- the happier/excited one once the
        // level gets reasonably high, a shyer one otherwise. Purely a fun
        // touch, doesn't affect functionality either way.
        mascot.setImageResource(if (percent >= 50) R.drawable.mascot_happy else R.drawable.mascot_shy)

        bar.visibility = View.VISIBLE
        bar.progress = percent.coerceIn(0, 100)
        percentText.text = "$label $percent%"

        overlay.visibility = View.VISIBLE
        overlay.alpha = 1f

        // Restart the auto-hide timer on every update so the overlay
        // stays visible for the whole swipe, only counting down once the
        // finger actually stops moving.
        gestureOverlayHideRunnable?.let { pollHandler.removeCallbacks(it) }
        val hideRunnable = Runnable {
            overlay.animate().alpha(0f).setDuration(200).withEndAction {
                overlay.visibility = View.GONE
            }.start()
        }
        gestureOverlayHideRunnable = hideRunnable
        pollHandler.postDelayed(hideRunnable, 700)
    }

    /**
     * Keeps videoTranslationX/Y within what the current zoom level
     * actually allows -- without this, panning (or zooming back out after
     * panning) could drag the video well past its own edges, leaving
     * black space or the video sitting outside the visible frame
     * entirely. Max pan offset in each direction is exactly how much
     * extra size the zoom added beyond the frame (half on each side,
     * since scaling happens from center).
     */
    private fun clampVideoTranslation() {
        val contentFrame = playerView.findViewById<View>(
            androidx.media3.ui.R.id.exo_content_frame
        ) ?: playerView
        val width = contentFrame.width.toFloat()
        val height = contentFrame.height.toFloat()
        if (width <= 0f || height <= 0f) return

        val maxX = (width * (videoScale - 1f)) / 2f
        val maxY = (height * (videoScale - 1f)) / 2f
        videoTranslationX = videoTranslationX.coerceIn(-maxX, maxX)
        videoTranslationY = videoTranslationY.coerceIn(-maxY, maxY)
    }

    private fun applyVideoTransform() {
        // Scale only the video surface (PlayerView's internal content
        // frame, id exo_content_frame) instead of the whole PlayerView --
        // scaling exoPlayerView itself was also scaling the controller
        // overlay (seek bar, buttons, title text) along with the video,
        // which is the "player itself zooms, not just the video" bug.
        val contentFrame = playerView.findViewById<View>(
            androidx.media3.ui.R.id.exo_content_frame
        ) ?: playerView
        contentFrame.scaleX = videoScale
        contentFrame.scaleY = videoScale
        contentFrame.translationX = videoTranslationX
        contentFrame.translationY = videoTranslationY
    }

    private fun setupCustomPlayerControls(attempt: Int = 0) {
        val qualityGear = playerView.findViewById<View>(R.id.exo_quality_gear)
        val fullscreenBtn = playerView.findViewById<View>(R.id.exo_fullscreen_toggle)
        val downloadBtn = playerView.findViewById<View>(R.id.exo_download_btn)
        val audioTrackBtnInPlayer = playerView.findViewById<View>(R.id.exo_audio_track_btn)
        val prevBtn = playerView.findViewById<View>(R.id.exo_prev)
        val playPauseBtn = playerView.findViewById<android.widget.ImageButton>(R.id.exo_play_pause)
        val nextBtn = playerView.findViewById<View>(R.id.exo_next)
        val minimizeBtn = playerView.findViewById<View>(R.id.exo_minimize_btn)
        val suggestionsBtn = playerView.findViewById<View>(R.id.exo_suggestions_btn)

        if (qualityGear == null || fullscreenBtn == null || playPauseBtn == null || downloadBtn == null) {
            // Controller layout hasn't inflated yet (PlayerView inflates it
            // lazily, the first time controls need to show) — retry rather
            // than silently leaving these buttons unwired.
            if (attempt < 5) {
                pollHandler.postDelayed({ setupCustomPlayerControls(attempt + 1) }, 200)
            }
            return
        }

        qualityGear.setOnClickListener { showQualityPicker() }
        fullscreenBtn.setOnClickListener { toggleFullscreenPlayer() }
        downloadBtn.setOnClickListener { showDownloadQualityPicker() }
        // Long-press opens the VidMate-style downloads/task manager
        // screen (progress, size, speed, per-download status) without
        // touching the existing tap-to-download behavior above.
        downloadBtn.setOnLongClickListener {
            startActivity(android.content.Intent(this, dev.sparkynox.sparkytube.download.DownloadsActivity::class.java))
            true
        }
        downloadBtn.visibility = if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isDownloadEnabled(this)) View.VISIBLE else View.GONE
        audioTrackBtnInPlayer?.setOnClickListener { showAudioTrackPicker() }
        audioTrackBtnInPlayer?.visibility = if (currentAudioTracks.size > 1) View.VISIBLE else View.GONE
        minimizeBtn?.setOnClickListener { minimizePlayer() }
        suggestionsBtn?.setOnClickListener { showSuggestionsPanel() }
        val musicModeBtn = playerView.findViewById<View>(R.id.exo_music_mode_btn)
        musicModeBtn?.setOnClickListener { toggleMusicMode() }
        applyMusicModeVisual()

        val speedBtn = playerView.findViewById<android.widget.TextView>(R.id.exo_speed_btn)
        speedBtn?.setOnClickListener { cyclePlaybackSpeed(speedBtn) }
        speedBtn?.text = formatSpeedLabel(currentPlaybackSpeed)

        // "Previous" and "Next" don't have a real queue behind them
        // (single-video playback, same limitation as the notification's
        // prev/next buttons) — hide rather than show buttons that do nothing.
        prevBtn?.visibility = View.GONE
        nextBtn?.visibility = View.GONE

        playPauseBtn.setOnClickListener {
            val controller = mediaController ?: return@setOnClickListener
            if (controller.isPlaying) {
                userInitiatedPause = true
                controller.pause()
            } else {
                userInitiatedPause = false
                controller.play()
            }
        }
        mediaController?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            }
        })
        playPauseBtn.setImageResource(
            if (mediaController?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play
        )

        mediaController?.let { setPlayerTitle(it.mediaMetadata.title?.toString() ?: "") }
    }

    /**
     * Download is effectively paused as of Aug 2026 — YouTube's SABR
     * enforcement has removed progressive (audio+video combined) streams
     * for most/all videos, and this affects every extractor (NewPipe,
     * yt-dlp, etc.), not just SparkyTube. NewPipeExtractor's own
     * "coordinating efforts on SABR implementation" issue has been open
     * since May 2025 with no full fix yet. Downloads only ever use a
     * progressive stream (see the note on VideoDownloader for why:
     * DownloadManager can't mux a separate video+audio pair), so when
     * NewPipe can't find one, there is currently nothing safe to
     * download — the picker isn't shown at all rather than offering
     * qualities that will just fail with the same explanation.
     */
    private fun showDownloadQualityPicker() {
        val vid = lastResolvedVideoId
        val title = mediaController?.mediaMetadata?.title?.toString() ?: "video"
        val useNpOverride = vid != null && downloadForVideoId == vid && downloadQualitiesOverride.isNotEmpty()
        if (currentFromLazyAria && vid != null && !useNpOverride) {
            if (bgDownloadExtractJob?.isActive == true) {
                downloadOpenWhenReady = true
                android.widget.Toast.makeText(this, "Preparing download links via NewPipe…", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            if (dev.sparkynox.sparkytube.plugins.api.PluginHooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)) {
                android.widget.Toast.makeText(this, "Fetching download links via NewPipe…", android.widget.Toast.LENGTH_SHORT).show()
                startBackgroundNewPipeForDownload(vid, openWhenDone = true)
                return
            }
        }
        val qualities = if (useNpOverride) downloadQualitiesOverride else currentQualities
        val audios = if (useNpOverride && downloadAudiosOverride.isNotEmpty()) downloadAudiosOverride else currentDownloadAudios
        dev.sparkynox.sparkytube.player.PlayerDialogs.showDownloadQualityPicker(
            this, qualities, audios, title, vid,
        ) { showAudioDownloadPicker(title, vid, audios) }
    }

    private fun startBackgroundNewPipeForDownload(videoId: String, openWhenDone: Boolean = false) {
        if (!dev.sparkynox.sparkytube.plugins.api.PluginHooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)) return
        if (downloadForVideoId == videoId && downloadQualitiesOverride.isNotEmpty()) {
            if (openWhenDone) showDownloadQualityPicker()
            return
        }
        if (bgDownloadExtractJob?.isActive == true && downloadForVideoId == videoId) {
            if (openWhenDone) downloadOpenWhenReady = true
            return
        }
        bgDownloadExtractJob?.cancel()
        downloadForVideoId = videoId
        downloadQualitiesOverride = emptyList()
        downloadAudiosOverride = emptyList()
        downloadOpenWhenReady = openWhenDone
        dev.sparkynox.sparkytube.logs.LogRecorder.i("Download", "LazyAria video: starting background NewPipe extraction for downloads ($videoId)")
        bgDownloadExtractJob = lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val np = try {
                StreamExtractor.resolveNewPipeOnly(videoId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (lastResolvedVideoId != videoId || !isNativePlaybackActive) return@withContext
                val shouldOpen = downloadOpenWhenReady
                downloadOpenWhenReady = false
                if (np != null && np.availableQualities.isNotEmpty()) {
                    downloadForVideoId = videoId
                    downloadQualitiesOverride = np.availableQualities
                    downloadAudiosOverride = np.downloadAudios
                    StreamExtractor.cacheResolved(videoId, np)
                    dev.sparkynox.sparkytube.logs.LogRecorder.i(
                        "Download", "background NewPipe ready for $videoId (${np.availableQualities.size} qualities, ${np.downloadAudios.size} audios)"
                    )
                    if (shouldOpen) showDownloadQualityPicker()
                } else if (shouldOpen) {
                    // Fallback to whatever qualities are currently on the player if NewPipe couldn't extract.
                    val title = mediaController?.mediaMetadata?.title?.toString() ?: "video"
                    val audios = currentDownloadAudios
                    dev.sparkynox.sparkytube.player.PlayerDialogs.showDownloadQualityPicker(
                        this@MainActivity, currentQualities, audios, title, videoId,
                    ) { showAudioDownloadPicker(title, videoId, audios) }
                }
            }
        }
    }

    // ---- plugin events + the snapshot plugins read through video.info() ----
    @Volatile private var pluginVideoSnapshot = "{}"

    private val pluginHost = object : dev.sparkynox.sparkytube.plugins.PluginBridge.Host {
        override fun toast(message: String) {
            runOnUiThread { android.widget.Toast.makeText(this@MainActivity, message, android.widget.Toast.LENGTH_SHORT).show() }
        }
        override fun videoInfoJson(): String = pluginVideoSnapshot
        override fun downloadCurrent() {
            runOnUiThread { showDownloadQualityPicker() }
        }
        override fun openUrl(url: String) {
            runOnUiThread { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
        }
        override fun activity(): android.app.Activity = this@MainActivity
        override fun webView(): WebView = ensureWebView()
        override fun controller(): androidx.media3.session.MediaController? = mediaController
    }

    private fun emitPluginEvent(name: String, dataJson: String) {
        val finalJson = dev.sparkynox.sparkytube.plugins.api.PluginHooks.interceptEvent(name, dataJson) ?: return
        dev.sparkynox.sparkytube.plugins.NativePlugins.emit(name, finalJson)
        if (::webView.isInitialized) {
            webView.post {
                webView.evaluateJavascript(
                    "window.__sparkyPlugins&&window.__sparkyPlugins.emit(${org.json.JSONObject.quote(name)},$finalJson)", null
                )
            }
        }
    }

    // refreshed from the poll loop (main thread), the bridge only reads the string
    private fun updatePluginSnapshot() {
        val c = mediaController
        val j = org.json.JSONObject()
            .put("videoId", lastResolvedVideoId ?: (if (::webView.isInitialized) extractVideoId(webView.url ?: "") else null) ?: "")
            .put("title", c?.mediaMetadata?.title?.toString() ?: "")
            .put("position", if (c != null) c.currentPosition / 1000.0 else 0.0)
            .put("duration", if (c != null && c.duration > 0) c.duration / 1000.0 else 0.0)
            .put("playing", c?.isPlaying ?: false)
            .put("native", isNativePlaybackActive)
        pluginVideoSnapshot = j.toString()
    }

    private var lastDownloadCardCheck = 0L

    // little card under the player showing the download that's running now
    private fun updateDownloadCard() {
        val card = binding.downloadStatusCard
        val playerOpen = playerView.visibility == View.VISIBLE &&
            !isPlayerFullscreen && !isMiniPlayerActive && !isInPictureInPictureMode
        if (!playerOpen) {
            if (card.visibility != View.GONE) card.visibility = View.GONE
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastDownloadCardCheck < 1200) return
        lastDownloadCardCheck = now

        val info = dev.sparkynox.sparkytube.download.ActiveDownloads.current(this)
        if (info == null) {
            card.visibility = View.GONE
            return
        }
        binding.downloadCardTitle.text = info.title
        binding.downloadCardInfo.text = info.detail
        binding.downloadCardCount.text = when {
            info.queuedCount > 0 -> "${info.activeCount} active • ${info.queuedCount} queued"
            info.activeCount > 1 -> "${info.activeCount} active"
            else -> ""
        }
        binding.downloadCardBar.isIndeterminate = info.percent < 0
        if (info.percent >= 0) binding.downloadCardBar.progress = info.percent
        card.setOnClickListener {
            startActivity(Intent(this, dev.sparkynox.sparkytube.download.DownloadsActivity::class.java))
        }
        card.visibility = View.VISIBLE
    }

    // Ignore camera notches/cutouts in fullscreen so video renders across the entire physical display.
    private fun applyDisplayCutoutMode(fullscreen: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            val lp = window.attributes
            val desired = when {
                fullscreen && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R ->
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fullscreen ->
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else ->
                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            if (lp.layoutInDisplayCutoutMode != desired) {
                lp.layoutInDisplayCutoutMode = desired
                window.attributes = lp
            }
        }
    }

    // status bar (time) and navigation buttons stay hidden while the player is fullscreen
    private fun hideSystemBarsInFullscreen() {
        if (!isPlayerFullscreen) return
        applyDisplayCutoutMode(true)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
    }

    // The player changes place (mini bar, watch page, fullscreen): it goes back to normal size and normal speed. A zoom (2x double
    // tap / pinch) or a hold-to-2x that was still on used to travel along into the next place.
    private fun normalizePlayer() {
        if (videoScale != 1f || videoTranslationX != 0f || videoTranslationY != 0f) {
            videoScale = 1f
            videoTranslationX = 0f
            videoTranslationY = 0f
            applyVideoTransform()
        }
        endHoldSpeed()
        val c = mediaController ?: return
        if (holdBackSpeed == 0f && c.playbackParameters.speed != currentPlaybackSpeed) c.setPlaybackSpeed(currentPlaybackSpeed)
    }

    private fun endHoldSpeed() {
        cancelHoldTimer()
        if (holdBackSpeed > 0f) {
            mediaController?.setPlaybackSpeed(holdBackSpeed)
            holdBackSpeed = 0f
            hideGestureOverlayNow()
        }
    }

    private fun applyFullscreenResizeMode(
        mode: dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode =
            dev.sparkynox.sparkytube.settings.SettingsPrefs.getFullscreenResizeMode(this),
    ) {
        val resize = when (mode) {
            dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.FIT ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.ZOOM ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.STRETCH ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.FILL ->
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
        }
        playerView.resizeMode = resize
        // reset pinch zoom/pan so the selected mode renders cleanly edge-to-edge
        videoScale = 1f
        videoTranslationX = 0f
        videoTranslationY = 0f
        applyVideoTransform()
    }

    private fun toggleFullscreenPlayer() {
        endHoldSpeed()
        isPlayerFullscreen = !isPlayerFullscreen
        val params = playerView.layoutParams

        val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)

        if (isPlayerFullscreen) {
            params.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            params.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            applyDisplayCutoutMode(true)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            insetsController.systemBarsBehavior =
                androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            binding.topBar.visibility = View.GONE
            binding.bottomNav.visibility = View.GONE
            applyFullscreenResizeMode()
            updateFullscreenLetterbox()
        } else {
            isPlayerLocked = false
            params.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            params.height = (220 * resources.displayMetrics.density).toInt()
            applyDisplayCutoutMode(false)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            insetsController.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            binding.topBar.visibility = View.VISIBLE
            binding.bottomNav.visibility = View.VISIBLE
            playerView.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            updateFullscreenLetterbox()

            // Bug fix: pinch-zoom/pan while in fullscreen was carrying
            // over into the normal (mini/portrait) player view on exit --
            // whatever scale/position the user left it at in fullscreen
            // stuck around and could show a cropped/off-center video, or
            // let the video be dragged outside the normal player's frame
            // entirely. Exiting fullscreen should always return to a
            // clean 1x centered state, same as the real YouTube app.
            videoScale = 1f
            videoTranslationX = 0f
            videoTranslationY = 0f
            applyVideoTransform()
        }
        playerView.layoutParams = params

        // music picture and lyrics follow the player size, lyrics switch to the wide layout
        listOf<View>(binding.musicModeThumbnail, binding.musicLyricsCompose).forEach {
            val lp = it.layoutParams
            lp.height = params.height
            it.layoutParams = lp
        }
        lyricsUi.fullscreen = isPlayerFullscreen
    }

    /**
     * Collapses the full player into the small floating box (bottom-right
     * by default, draggable) and lets the WebView feed behind it become
     * visible/scrollable again — same idea as the real YouTube app's
     * down-chevron. This REPARENTS the actual exoPlayerView (and therefore
     * its live ExoPlayer SurfaceView) from webViewContainer into
     * miniPlayerContainer rather than creating a second PlayerView, so
     * playback isn't interrupted or re-buffered by the transition — moving
     * a View to a new parent within the same Activity/Window doesn't tear
     * down its Surface.
     */
    private fun closeMiniPlayer() {
        miniAnimator?.cancel()
        miniAnimator = null
        resetMiniTransforms()
        exitMiniPlayerMode(animate = false)
        binding.miniPlayerContainer.animate().cancel()
        binding.miniPlayerContainer.visibility = View.GONE
        binding.miniPlayerContainer.alpha = 1f
        binding.miniPlayerContainer.translationY = 0f
        stopNativePlayback()
        nav.closeWatch()
    }

    /** Reconciles view hierarchy and visibility if slow-network retries, PiP, or animations left player/mini-bar out of sync. */
    private fun ensurePlayerContainerMatchesState() {
        if (!composeNav() || isPlayerFullscreen || isInPictureInPictureMode || minimizing) return
        if (nav.shortsViewerOpen) {
            if (binding.miniPlayerContainer.visibility != View.GONE) {
                binding.miniPlayerContainer.animate().cancel()
                binding.miniPlayerContainer.visibility = View.GONE
            }
            playerView.visibility = View.GONE
            return
        }
        if (!isNativePlaybackActive) {
            if (isMiniPlayerActive || binding.miniPlayerContainer.visibility != View.GONE ||
                playerView.parent === binding.miniPlayerContainer
            ) {
                exitMiniPlayerMode(animate = false)
                binding.miniPlayerContainer.visibility = View.GONE
            }
            playerView.visibility = View.GONE
            return
        }
        if (isMiniPlayerActive) {
            if (playerView.parent !== binding.miniPlayerContainer) {
                (playerView.parent as? ViewGroup)?.removeView(playerView)
                val d = resources.displayMetrics.density
                binding.miniPlayerContainer.addView(
                    playerView,
                    1,
                    android.widget.FrameLayout.LayoutParams((96 * d).toInt(), (54 * d).toInt()).apply {
                        gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                        marginStart = (6 * d).toInt()
                    },
                )
                playerView.useController = false
            }
            binding.miniPlayerContainer.visibility = View.VISIBLE
            binding.miniPlayerContainer.alpha = 1f
            binding.miniPlayerContainer.translationY = 0f
            nav.watchVisible = false
        } else {
            if (binding.miniPlayerContainer.visibility != View.GONE) {
                binding.miniPlayerContainer.animate().cancel()
                binding.miniPlayerContainer.visibility = View.GONE
            }
            if (playerView.parent !== binding.webViewContainer) {
                (playerView.parent as? ViewGroup)?.removeView(playerView)
                val restoredParams = originalPlayerLayoutParams
                    ?: android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        (220 * resources.displayMetrics.density).toInt(),
                    )
                binding.webViewContainer.addView(playerView, restoredParams)
                playerView.useController = true
                playerView.clipToOutline = false
                playerView.alpha = 1f
                playerView.translationY = 0f
            }
            if (!nav.shortsViewerOpen && nav.watchId != null && !nav.watchVisible) {
                nav.watchVisible = true
            }
        }
    }

    private fun enterMiniPlayerMode() {
        dev.sparkynox.sparkytube.telemetry.Telemetry.count(this, "mini_player")
        if (isPlayerFullscreen || nav.shortsViewerOpen) return
        if (!isNativePlaybackActive) return
        if (isMiniPlayerActive && playerView.parent === binding.miniPlayerContainer) {
            binding.miniPlayerContainer.visibility = View.VISIBLE
            binding.miniPlayerContainer.setOnClickListener {
                exitMiniPlayerMode()
                syncWatchPage()
                if (composeNav() && nav.watchId != null) nav.watchVisible = true
            }
            binding.miniPlayerCloseBtn.setOnClickListener { closeMiniPlayer() }
            return
        }

        miniAnimator?.cancel()
        miniAnimator = null
        normalizePlayer()
        isMiniPlayerActive = true
        playerView.animate().cancel()
        playerView.alpha = 1f
        playerView.translationY = 0f
        playerView.translationX = 0f
        playerView.scaleX = 1f
        playerView.scaleY = 1f

        if (originalPlayerLayoutParams == null) {
            originalPlayerLayoutParams = playerView.layoutParams as android.widget.FrameLayout.LayoutParams
        }

        // Moving the video view to the bar destroys its TextureView surface and ExoPlayer needs a few frames for the new one:
        // that was the flicker. A still of the current frame is kept over the bar until the new surface shows a frame.
        val stillFrame = try {
            (playerView.videoSurfaceView as? android.view.TextureView)?.getBitmap(192, 108)
        } catch (_: Exception) { null }
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        binding.miniPlayerContainer.addView(
            playerView,
            1, // index 1: above the blurred backdrop, still BEHIND the buttons
            android.widget.FrameLayout.LayoutParams((96 * resources.displayMetrics.density).toInt(), (54 * resources.displayMetrics.density).toInt()).apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                marginStart = (6 * resources.displayMetrics.density).toInt()
            }
        )
        // rounded video corners to match the glass bar
        playerView.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: View, o: android.graphics.Outline) {
                o.setRoundRect(0, 0, v.width, v.height, 12 * resources.displayMetrics.density)
            }
        }
        playerView.clipToOutline = playerView.videoSurfaceView !is android.view.SurfaceView
        stillFrame?.let { holdStillFrame(it) }
        binding.miniPlayerContainer.clipToOutline = true // rounds the blurred backdrop
        if (miniFromSwipe) {
            // the swipe already faded the bar in
            binding.miniPlayerContainer.animate().cancel()
            binding.miniPlayerContainer.alpha = 1f
            binding.miniPlayerContainer.translationY = 0f
        } else {
            binding.miniPlayerContainer.alpha = 0f
            binding.miniPlayerContainer.translationY = 24 * resources.displayMetrics.density
            binding.miniPlayerContainer.animate().alpha(1f).translationY(0f).setDuration(200).start()
        }
        bindMiniBar()
        // Controller UI (seek bar, quality gear, etc.) doesn't fit a
        // 160x90dp box — tapping the mini-player re-expands it instead.
        playerView.useController = false
        binding.miniPlayerContainer.visibility = View.VISIBLE
        setupMiniPlayerDragging()

        binding.miniPlayerContainer.setOnClickListener {
            exitMiniPlayerMode()
            syncWatchPage()
            if (composeNav() && nav.watchId != null) nav.watchVisible = true
        }
        binding.miniPlayerCloseBtn.setOnClickListener { closeMiniPlayer() }
        musicArt.sync()
    }

    /**
     * Restores the player to its normal full-width spot above the WebView
     * feed and turns its controller back on. Called either by tapping the
     * mini-player box itself, or by navigating back to a URL that resolves
     * to the same video (handled elsewhere).
     */
    private fun exitMiniPlayerMode(animate: Boolean = true) {
        val desynced = playerView.parent === binding.miniPlayerContainer ||
            binding.miniPlayerContainer.visibility != View.GONE
        if (!isMiniPlayerActive && !desynced) return
        miniAnimator?.cancel()
        miniAnimator = null
        resetMiniTransforms()
        isMiniPlayerActive = false
        normalizePlayer()
        playerView.animate().cancel()
        playerView.scaleX = 1f
        playerView.scaleY = 1f
        playerView.translationX = 0f
        playerView.translationY = 0f
        playerView.alpha = 1f

        binding.miniPlayerContainer.setOnClickListener(null)
        unbindMiniBar()
        playerView.clipToOutline = false
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        binding.miniPlayerContainer.animate().cancel()
        binding.miniPlayerContainer.visibility = View.GONE
        binding.miniPlayerContainer.alpha = 1f
        binding.miniPlayerContainer.translationY = 0f

        val restoredParams = originalPlayerLayoutParams
            ?: android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                (220 * resources.displayMetrics.density).toInt()
            )
        binding.webViewContainer.addView(playerView, restoredParams) // appended at the end -- exact index doesn't matter here, just needs to sit above webView (index 0) to stay visible
        playerView.useController = true
        if (animate) {
            // rises into place from the bar
            playerView.alpha = 0f
            playerView.translationY = 120 * resources.displayMetrics.density
            playerView.animate().alpha(1f).translationY(0f).setDuration(240)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }
        musicArt.sync()
    }

    // the still sits over the video in the bar (below the buttons) and fades out once the video renders again
    private fun holdStillFrame(frame: android.graphics.Bitmap) {
        val d = resources.displayMetrics.density
        val still = android.widget.ImageView(this).apply {
            setImageBitmap(frame)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, 12 * d) }
            }
            clipToOutline = true
        }
        binding.miniPlayerContainer.addView(
            still, 2,
            android.widget.FrameLayout.LayoutParams((96 * d).toInt(), (54 * d).toInt()).apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                marginStart = (6 * d).toInt()
            }
        )
        var dropped = false
        val player = playerView.player
        lateinit var listener: androidx.media3.common.Player.Listener
        fun drop() {
            if (dropped) return
            dropped = true
            player?.removeListener(listener)
            still.animate().alpha(0f).setDuration(140).withEndAction { binding.miniPlayerContainer.removeView(still) }.start()
        }
        listener = object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() { drop() }
        }
        player?.addListener(listener)
        still.postDelayed({ drop() }, 800) // a paused video may not render again, never keep the still for long
    }

    private var miniListener: androidx.media3.common.Player.Listener? = null
    private var miniProgressBg: View? = null
    private var miniProgressFill: View? = null
    private var miniTintOverlay: View? = null
    private var miniProgressRunnable: Runnable? = null

    // title + play/pause + thumbnail tint + thin live progress bar on the glass bar
    private fun bindMiniBar() {
        val player = playerView.player
        val d = resources.displayMetrics.density
        if (miniTintOverlay == null) {
            miniTintOverlay = View(this).apply {
                isClickable = false
                isFocusable = false
            }
            binding.miniPlayerContainer.addView(
                miniTintOverlay,
                1,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        if (miniProgressBg == null) {
            val h = (2.5f * d).toInt().coerceAtLeast(2)
            miniProgressBg = View(this).apply { setBackgroundColor(0x44FFFFFF) }
            miniProgressFill = View(this).apply { setBackgroundColor(0xFFFF3B3B.toInt()) }
            binding.miniPlayerContainer.addView(
                miniProgressBg,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT, h,
                    android.view.Gravity.BOTTOM
                )
            )
            binding.miniPlayerContainer.addView(
                miniProgressFill,
                android.widget.FrameLayout.LayoutParams(0, h, android.view.Gravity.BOTTOM or android.view.Gravity.START)
            )
        }
        fun applyMiniTint() {
            val vid = lastResolvedVideoId ?: return
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                val c = dev.sparkynox.sparkytube.ui.FrameCapture.sampleThumbnailColor(vid) ?: return@launch
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (lastResolvedVideoId == vid) {
                        val r = android.graphics.Color.red(c)
                        val g = android.graphics.Color.green(c)
                        val b = android.graphics.Color.blue(c)
                        val startCol = android.graphics.Color.argb(115, r, g, b)
                        val endCol = android.graphics.Color.argb(70, (r * 0.4f).toInt(), (g * 0.4f).toInt(), (b * 0.4f).toInt())
                        miniTintOverlay?.background = android.graphics.drawable.GradientDrawable(
                            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                            intArrayOf(startCol, endCol)
                        )
                        val bright = android.graphics.Color.rgb(
                            (r + 80).coerceAtMost(255),
                            (g + 80).coerceAtMost(255),
                            (b + 80).coerceAtMost(255),
                        )
                        miniProgressFill?.setBackgroundColor(bright)
                    }
                }
            }
        }
        fun updateProgress() {
            val bg = miniProgressBg ?: return
            val fill = miniProgressFill ?: return
            val w = bg.width
            if (w <= 0) return
            val c = mediaController ?: player ?: return
            val curPos = c.currentPosition.coerceAtLeast(0L)
            val dur = c.duration.takeIf { it > 0L && it != androidx.media3.common.C.TIME_UNSET } ?: currentDurationMs
            if (dur > 0L) {
                val frac = (curPos.coerceAtLeast(0L).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
                val lp = fill.layoutParams
                lp.width = (w * frac).toInt()
                fill.layoutParams = lp
            }
        }
        fun title() {
            val t = player?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
            binding.miniPlayerTitle.text = t
        }
        fun icon() {
            val playingNow = player?.isPlaying == true
            binding.miniPlayerPlayPause.setImageResource(if (playingNow) R.drawable.ic_pause else R.drawable.ic_play)
        }
        title(); icon(); applyMiniTint(); updateProgress()
        dev.sparkynox.sparkytube.lunokit.blur.GlassBackdrop.load(binding.miniPlayerBackdrop, lastResolvedVideoId)
        binding.miniPlayerPlayPause.setOnClickListener {
            val c = mediaController ?: return@setOnClickListener
            if (c.isPlaying) { userInitiatedPause = true; c.pause() } else { userInitiatedPause = false; c.play() }
        }
        val l = object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) = icon()
            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) {
                title()
                applyMiniTint()
                dev.sparkynox.sparkytube.lunokit.blur.GlassBackdrop.load(binding.miniPlayerBackdrop, lastResolvedVideoId)
            }
        }
        miniListener = l
        player?.addListener(l)
        miniProgressRunnable?.let { pollHandler.removeCallbacks(it) }
        val pr = object : Runnable {
            override fun run() {
                if (binding.miniPlayerContainer.visibility == View.VISIBLE) {
                    updateProgress()
                    pollHandler.postDelayed(this, 500L)
                }
            }
        }
        miniProgressRunnable = pr
        pollHandler.post(pr)
    }

    private fun unbindMiniBar() {
        miniProgressRunnable?.let { pollHandler.removeCallbacks(it) }
        miniProgressRunnable = null
        miniListener?.let { playerView.player?.removeListener(it) }
        miniListener = null
        binding.miniPlayerPlayPause.setOnClickListener(null)
    }

    /**
     * The mini player is a bar docked above the bottom navigation. Tap it, or swipe it up, and
     * the full player comes back. Anything else falls through to the normal click handling.
     */
    private fun setupMiniPlayerDragging() {
        binding.miniPlayerContainer.setOnTouchListener { view, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    miniPlayerTouchDownX = event.rawX
                    miniPlayerTouchDownY = event.rawY
                    false
                }
                android.view.MotionEvent.ACTION_UP -> {
                    val up = miniPlayerTouchDownY - event.rawY
                    if (up > 24 * resources.displayMetrics.density) {
                        view.performClick()
                        true
                    } else false
                }
                else -> false
            }
        }
    }

    /**
     * Fast path for the suggestions panel: reads the related-videos list
     * straight out of the WebView's own DOM via __sparkyGetRelatedVideosJson
     * (see injected.js) -- YouTube already rendered this data to show its
     * own related-videos UI, so this avoids the second network round-trip
     * NewPipeExtractor's getRelatedItems() needs. Only works while the
     * WebView is actually on this video's watch page with the list
     * rendered; returns an empty list otherwise (e.g. mini-player mode
     * with WebView elsewhere, or the list hasn't loaded yet), and the
     * caller falls back to StreamExtractor.fetchRelatedVideos in that case.
     */
    private suspend fun fetchRelatedVideosViaJs(): List<StreamExtractor.RelatedVideo> =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            if (!::webView.isInitialized) {
                if (continuation.isActive) continuation.resume(emptyList()) { _, _, _ -> }
                return@suspendCancellableCoroutine
            }
            webView.evaluateJavascript(
                "(function(){return window.__sparkyGetRelatedVideosJson ? window.__sparkyGetRelatedVideosJson() : '[]';})();"
            ) { rawResult ->
                val parsed = try {
                    // evaluateJavascript double-JSON-encodes string results
                    // (the JSON string itself comes back JSON-quoted), so
                    // this needs one org.json decode to unwrap the outer
                    // quoting before the actual array can be parsed.
                    val unwrapped = org.json.JSONTokener(rawResult ?: "\"[]\"").nextValue() as? String ?: "[]"
                    val array = org.json.JSONArray(unwrapped)
                    (0 until array.length()).mapNotNull { i ->
                        val obj = array.optJSONObject(i) ?: return@mapNotNull null
                        val videoId = obj.optString("videoId").takeIf { it.length == 11 } ?: return@mapNotNull null
                        StreamExtractor.RelatedVideo(
                            videoId = videoId,
                            title = obj.optString("title"),
                            uploaderName = obj.optString("uploaderName"),
                            durationSeconds = parseDurationText(obj.optString("durationText")),
                            thumbnailUrl = obj.optString("thumbnailUrl").takeIf { it.isNotBlank() }
                        )
                    }
                } catch (e: Exception) {
                    emptyList()
                }
                if (continuation.isActive) continuation.resume(parsed) { _, _, _ -> }
            }
        }

    /**
     * "12:34" -> 754, "1:02:03" -> 3723. Returns 0 for anything
     * unparseable (live badges like "LIVE", empty strings, etc.) rather
     * than throwing -- a missing duration badge just means the row shows
     * no duration text, same as a video NewPipeExtractor couldn't get a
     * duration for either.
     */
    private fun parseDurationText(text: String): Long {
        val parts = text.trim().split(":").mapNotNull { it.trim().toIntOrNull() }
        if (parts.isEmpty()) return 0L
        return when (parts.size) {
            1 -> parts[0].toLong()
            2 -> (parts[0] * 60L + parts[1])
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2])
            else -> 0L
        }
    }

    private fun screenWidthPx() = resources.displayMetrics.widthPixels
    private fun screenHeightPx() = resources.displayMetrics.heightPixels

    // --- Suggestions/up-next panel ------------------------------------------------------

    private var suggestionsAdapter: dev.sparkynox.sparkytube.suggestions.SuggestionsAdapter? = null
    private var suggestionsFetchJob: kotlinx.coroutines.Job? = null

    /**
     * Native suggestions/related-videos panel — a Kotlin-built list, not
     * the WebView's own related-videos UI, so it works the same whether
     * playing full-screen, minimized, or from a shared-link download.
     * Fetches on demand (see StreamExtractor.fetchRelatedVideos) rather
     * than as part of the normal playback resolve, since that extra
     * getRelatedItems() call is exactly the network/parse overhead the
     * speed optimization earlier deliberately skips for every video —
     * this only pays that cost when the user actually opens the panel.
     */
    private fun showSuggestionsPanel() {
        val videoId = lastResolvedVideoId
        if (videoId == null) {
            android.widget.Toast.makeText(this, "No video playing yet", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val panelRoot = binding.suggestionsPanelInclude.root
        val recyclerView = panelRoot.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.suggestionsPanelList)
        val loadingView = panelRoot.findViewById<View>(R.id.suggestionsPanelLoading)
        val emptyView = panelRoot.findViewById<View>(R.id.suggestionsPanelEmpty)
        val closeBtn = panelRoot.findViewById<View>(R.id.suggestionsPanelCloseBtn)

        if (suggestionsAdapter == null) {
            suggestionsAdapter = dev.sparkynox.sparkytube.suggestions.SuggestionsAdapter { tappedVideoId ->
                hideSuggestionsPanel()
                lastResolvedVideoId = null
                resolveAndPlayNative(tappedVideoId, fallbackTitle = "")
            }
            recyclerView.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
            recyclerView.adapter = suggestionsAdapter
        }

        closeBtn.setOnClickListener { hideSuggestionsPanel() }
        panelRoot.visibility = View.VISIBLE
        loadingView.visibility = View.VISIBLE
        emptyView.visibility = View.GONE
        recyclerView.visibility = View.GONE

        suggestionsFetchJob?.cancel()
        suggestionsFetchJob = lifecycleScope.launch {
            val fetcherChoice = dev.sparkynox.sparkytube.settings.SettingsPrefs.getRelatedVideosFetcher(this@MainActivity)
            val related = when (fetcherChoice) {
                dev.sparkynox.sparkytube.settings.SettingsPrefs.RelatedVideosFetcher.JAVASCRIPT ->
                    fetchRelatedVideosViaJs()
                dev.sparkynox.sparkytube.settings.SettingsPrefs.RelatedVideosFetcher.NEWPIPE ->
                    dev.sparkynox.sparkytube.extractor.StreamExtractor.fetchRelatedVideos(videoId)
                dev.sparkynox.sparkytube.settings.SettingsPrefs.RelatedVideosFetcher.AUTO -> {
                    // Try the fast JS path first (reads what's already on
                    // screen); only pay for the NewPipeExtractor network
                    // round-trip if that came back empty (mini-player mode
                    // with WebView elsewhere, list not rendered yet, etc.)
                    val jsResult = fetchRelatedVideosViaJs()
                    if (jsResult.isNotEmpty()) jsResult
                    else dev.sparkynox.sparkytube.extractor.StreamExtractor.fetchRelatedVideos(videoId)
                }
            }
            loadingView.visibility = View.GONE
            if (related.isEmpty()) {
                emptyView.visibility = View.VISIBLE
            } else {
                recyclerView.visibility = View.VISIBLE
                suggestionsAdapter?.submitList(related)
            }
        }
    }

    private fun hideSuggestionsPanel() {
        suggestionsFetchJob?.cancel()
        binding.suggestionsPanelInclude.root.visibility = View.GONE
    }

    // plays the next video after one ended. if the watch page wasn't open (mini player, PiP,
    // background, audio mode) it stays closed, only the video changes
    private fun playNextFromEnd(next: dev.sparkynox.sparkytube.homefeed.HomeFeedItem) {
        val id = next.videoId ?: return
        advancePendingAt = android.os.SystemClock.elapsedRealtime()
        autoStartedAt = advancePendingAt
        dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
        dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
        dev.sparkynox.sparkytube.player.PlaybackService.isWaitingForNextResolve = true
        dev.sparkynox.sparkytube.player.LoadingNotification.show(this, next.title, videoId = id, isNext = true)
        // Pause (not clearMediaItems) so PlaybackService never drops foreground state or hides the notification.
        mediaController?.let {
            userInitiatedPause = false
            it.pause()
        }
        val wasVisible = nav.watchVisible
        openVideo(id, next.title, next.playlistId, auto = true)
        if (!wasVisible) nav.watchVisible = false
    }

    // set when autoplay picks a video, so a second "ended" for the old one can't override that pick
    private var advancePendingAt = 0L
    private var autoStartedAt = 0L
    private var playStartedAt = 0L

    private var lastStatsAt = 0L

    // notification / lock screen Previous: restart the video, or go back to the one before it
    private fun skipPrevious() {
        val curPos = bestPosition()
        if (curPos > 5_000L) {
            mediaController?.seekTo(0L)
            return
        }
        val prev = nav.previousVideo()
        if (prev == null) {
            mediaController?.seekTo(0L)
            return
        }
        val wasVisible = nav.watchVisible
        openVideo(prev.id, prev.title, prev.playlistId, auto = true, back = true)
        if (!wasVisible) nav.watchVisible = false
    }

    // "ended" far from the end of the file means the stream died, not that the video finished.
    // that used to skip a video after a second, now it is reloaded once instead
    private var bogusEndRetryFor: String? = null

    private fun handledBogusEnd(): Boolean {
        val id = lastResolvedVideoId
        val c = mediaController ?: return false
        val pos = c.currentPosition
        val dur = c.duration
        val live = c.isCurrentMediaItemLive
        dev.sparkynox.sparkytube.logs.LogRecorder.d("Queue", "ended: video=$id pos=$pos dur=$dur")
        if (id == null || dur <= 0 || pos >= dur - 5_000 || live) return false
        if (bogusEndRetryFor == id) return false // already tried once, move on
        bogusEndRetryFor = id
        dev.sparkynox.sparkytube.logs.LogRecorder.w("Queue", "ended $pos ms into a $dur ms video, reloading it instead of skipping")
        rememberSpot(id)
        dev.sparkynox.sparkytube.extractor.StreamExtractor.invalidate(id)
        lastResolvedVideoId = null
        resolveAndPlayNative(id, fallbackTitle = "")
        lastResolvedVideoId = id
        return true
    }

    /**
     * Called when ExoPlayer finishes the current video. Just unmuting the
     * WebView's own <video> (the old stopNativePlayback behavior) doesn't
     * advance to a new video — that element's playback already ended too,
     * so it just sits there or replays the same clip. This explicitly
     * clicks YouTube's own "up next" autoplay card / first related video
     * inside the WebView, which triggers a real navigation the URL poller
     * then picks up as a fresh video ID.
     */
    private fun advanceToNextVideo(attempt: Int = 0, force: Boolean = false) {
        if (composeNav() && browseMode == BrowseMode.YOUTUBE) {
            if (!force && android.os.SystemClock.elapsedRealtime() - advancePendingAt < 15_000) {
                dev.sparkynox.sparkytube.logs.LogRecorder.d("Queue", "advance ignored, the next video is already loading")
                return
            }
            // Compose UI: queue first, then playlist, then the first related video
            val next = nav.nextVideo()
            dev.sparkynox.sparkytube.logs.LogRecorder.d(
                "Queue",
                "advance: queued=${nav.userQueue.size} playlist=${nav.queue.size} next=${next?.videoId ?: next?.playlistId}"
            )
            if (next?.videoId != null) {
                playNextFromEnd(next)
                return
            }
            // a playlist or mix in the queue: start it from its first video
            if (next?.playlistId != null) {
                advancePendingAt = android.os.SystemClock.elapsedRealtime()
                dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
                dev.sparkynox.sparkytube.player.LoadingNotification.show(this, next.title, isNext = true)
                nav.userQueue.remove(next)
                lifecycleScope.launch {
                    val first = dev.sparkynox.sparkytube.homefeed.InnerTubeClient.fetchPlaylistStart(next.playlistId)
                    if (first != null) {
                        playNextFromEnd(first)
                    } else {
                        advancePendingAt = 0L
                        advanceToNextVideo(force = true)
                    }
                }
                return
            }
            // related list wasn't loaded (or failed): ask YouTube again before giving up
            val id = nav.watchId ?: lastResolvedVideoId
            if (id == null) {
                stopNativePlayback()
                nav.closeWatch()
                return
            }
            val playlistId = nav.watchPlaylistId
            dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
            dev.sparkynox.sparkytube.player.LoadingNotification.show(
                this,
                mediaController?.mediaMetadata?.title?.toString().orEmpty().ifBlank { "Finding next video…" },
                videoId = id,
                isNext = true,
            )
            lifecycleScope.launch {
                val info = dev.sparkynox.sparkytube.homefeed.InnerTubeClient.fetchWatch(id, playlistId)
                val n = info.related.firstOrNull { it.videoId != null && it.videoId != id }
                if (n != null) {
                    playNextFromEnd(n)
                } else {
                    stopNativePlayback()
                    nav.closeWatch()
                }
            }
            return
        }
        if (attempt == 0) stopNativePlayback()
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "(function(){return window.__sparkyPlayNext ? window.__sparkyPlayNext() : false;})();"
        ) { rawResult ->
            val succeeded = rawResult?.trim() == "true"
            if (!succeeded && attempt < 4) {
                // The related-videos list may not have been ready yet (e.g.
                // right after coming back from a throttled background JS
                // context) — back off and try again rather than silently
                // giving up, which is what caused the "same video loops
                // forever" bug in the background/lock-screen case.
                pollHandler.postDelayed({ advanceToNextVideo(attempt + 1) }, 800L * (attempt + 1))
            }
        }
    }

    // the panic wipe is about to start: sound off, nothing keeps running
    fun stopForPanic() {
        userInitiatedPause = true
        runCatching { mediaController?.pause() }
        runCatching { stopNativePlayback() }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* granting triggers the next play-state notification automatically */ }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Needed by the extraction fallback chain (Piped/yt-dlp toggles
        // live in SettingsPrefs, which needs a Context) -- must happen
        // before any resolvePlayableUrl() call, so it's first thing here.
        dev.sparkynox.sparkytube.extractor.StreamExtractor.attachContext(this)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        playerView = if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isHardwareSurfaceViewEnabled(this)) {
            val container = binding.webViewContainer
            val idx = container.indexOfChild(binding.exoPlayerView)
            val lp = binding.exoPlayerView.layoutParams
            val sv = layoutInflater.inflate(
                R.layout.view_exo_player_surface,
                container,
                false,
            ) as androidx.media3.ui.PlayerView
            if (idx >= 0) {
                container.removeViewAt(idx)
                container.addView(sv, idx, lp)
            }
            dev.sparkynox.sparkytube.logs.LogRecorder.i("Player", "video surface: hardware SurfaceView")
            sv
        } else {
            binding.exoPlayerView
        }

        // feeds the live ambient glow with tiny frames of the playing video
        lifecycleScope.launch {
            repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
                dev.sparkynox.sparkytube.lunokit.ambient.AmbientSampler.run(
                    texture = {
                        playerView.videoSurfaceView as? android.view.TextureView
                    },
                    shouldSample = {
                        val playingNow = mediaController?.isPlaying == true
                        isNativePlaybackActive && !isMiniPlayerActive && !isPlayerFullscreen && !isInPictureInPictureMode &&
                            nav.watchVisible && playingNow
                    },
                )
            }
        }

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        nav.attachContext(applicationContext)
        dev.sparkynox.sparkytube.homefeed.HiddenVideos.init(this)
        dev.sparkynox.sparkytube.player.PlaybackService.onSkipNext = { runOnUiThread { advanceToNextVideo(force = true) } }
        dev.sparkynox.sparkytube.player.PlaybackService.onSkipPrevious = { runOnUiThread { skipPrevious() } }
        dev.sparkynox.sparkytube.player.PlaybackService.onPlayerSwapped = {
            runOnUiThread {
                bindVideoSurface(forceRebind = true)
                if (!isMusicModeActive && !isAudioOnlyStream && isNativePlaybackActive) {
                    val vid = lastResolvedVideoId
                    val seq = playSeq
                    firstFrameSeen = false
                    if (!vid.isNullOrBlank()) {
                        pollHandler.postDelayed({ checkFirstFrame(vid, 0, seq) }, 2_000L)
                    }
                }
            }
        }

        // Always-on native ad/tracker engine — loaded once, lives for the
        // whole app session. No toggle: active from the very first request.
        adBlockEngine = AdBlockEngine.getInstance(this)

        cssPayload = assets.open("injected.css").bufferedReader().use { it.readText() }
        jsPayload = assets.open("injected.js").bufferedReader().use { it.readText() }

        // Native Kotlin plugins work even while WebView stays lazily uninitialized in Compose mode.
        dev.sparkynox.sparkytube.plugins.api.PluginHooks.initChannelDirectory(this)
        dev.sparkynox.sparkytube.plugins.NativePlugins.installBundledDefaults(this)
        dev.sparkynox.sparkytube.plugins.NativePlugins.start(this, pluginHost)
        if (!composeNav()) ensureWebView()

        setupConnectionErrorRetry()
        setupBottomNav()
        if (composeNav()) showComposeHost()
        setupTopBar()
        setupPlayerZoomGesture()
        binding.miniPlayerCloseBtn.setOnClickListener { closeMiniPlayer() }

        requestNotificationPermissionIfNeeded()
        connectMediaController()

        // Restore last active video + MusicMode + position + Up Next + Mix/Playlist after update/force-stop/close (opt-in, default off).
        if (composeNav() &&
            dev.sparkynox.sparkytube.settings.SettingsPrefs.isRestoreLastSessionEnabled(this) &&
            nav.watchId == null &&
            intent?.action != Intent.ACTION_VIEW
        ) {
            nav.loadLastSession()?.let { saved ->
                isMusicModeActive = saved.musicMode
                dev.sparkynox.sparkytube.settings.SettingsPrefs.setMusicModeActive(this, saved.musicMode)
                nav.restoreSessionState(saved)
                lastResolvedVideoId = saved.videoId
                resumeAtMs = saved.positionMs
                resumeForId = saved.videoId
                pendingRestoreMini = saved.isMini
                keepMiniOnce = saved.isMini
                resolveAndPlayNative(saved.videoId, fallbackTitle = saved.title)
            }
        }

        checkForUpdatesOnce()
        showFirstLaunchDialogIfNeeded()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (fullscreenVideoView != null) {
                    if (::webView.isInitialized) webView.webChromeClient?.onHideCustomView()
                    return
                }
                if (isPlayerFullscreen) {
                    // Exit fullscreen back to the normal portrait layout
                    // instead of falling through to webView.goBack()/closing
                    // the app while still stuck in landscape -- that's the
                    // "back button leaves the app in landscape" bug.
                    toggleFullscreenPlayer()
                    return
                }
                if (binding.suggestionsPanelInclude.root.visibility == View.VISIBLE) {
                    hideSuggestionsPanel()
                    return
                }
                if (composeNav() && browseMode == BrowseMode.YOUTUBE) {
                    when {
                        nav.shortsViewerOpen -> {
                            nav.closeShorts()
                            ensurePlayerContainerMatchesState()
                        }
                        loginInProgress -> {
                            cancelWebViewLogin()
                            showComposeHost()
                        }
                        // the WebView is showing (YouTube settings): back goes to the app, not WebView history
                        binding.nativeHomeFeedCompose.visibility != View.VISIBLE -> {
                            if (nav.tab == dev.sparkynox.sparkytube.ui.NavViewModel.Tab.SHORTS) {
                                nav.tab = dev.sparkynox.sparkytube.ui.NavViewModel.Tab.HOME
                            }
                            showComposeHost()
                        }
                        nav.watchVisible -> leaveWatch()
                        nav.searchVisible -> nav.searchVisible = false
                        nav.popChannel() -> Unit
                        nav.pop() -> Unit
                        nav.tab != dev.sparkynox.sparkytube.ui.NavViewModel.Tab.HOME ->
                            nav.tab = dev.sparkynox.sparkytube.ui.NavViewModel.Tab.HOME
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                            isEnabled = true
                        }
                    }
                    return
                }
                if (isNativePlaybackActive) {
                    stopNativePlayback()
                }
                if (::webView.isInitialized && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        dev.sparkynox.sparkytube.settings.YouTubeTheme.apply(this)
        if (!composeNav()) {
            ensureWebView().loadUrl(HOME_URL)
        }
        pollHandler.post(urlPollRunnable)

        handleSendIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSendIntent(intent)
    }

    /**
     * Handles being launched from the Android share sheet — someone
     * shared a YouTube link from another app (official YouTube app,
     * browser, WhatsApp, etc.) and picked SparkyTube. Opens and plays
     * the video directly inside SparkyTube (including youtu.be and /shorts/ links).
     */
    private fun handleSendIntent(intent: Intent?) {
        if (intent == null) return
        val notifVideoId = intent.getStringExtra(dev.sparkynox.sparkytube.notifications.YtNotifications.EXTRA_VIDEO_ID)
        if (!notifVideoId.isNullOrBlank()) {
            val notifTitle = intent.getStringExtra(dev.sparkynox.sparkytube.notifications.YtNotifications.EXTRA_TITLE).orEmpty()
            intent.removeExtra(dev.sparkynox.sparkytube.notifications.YtNotifications.EXTRA_VIDEO_ID)
            binding.root.post { openVideo(notifVideoId, notifTitle) }
            return
        }
        if (intent.getBooleanExtra(dev.sparkynox.sparkytube.notifications.YtNotifications.EXTRA_OPEN_INBOX, false)) {
            intent.removeExtra(dev.sparkynox.sparkytube.notifications.YtNotifications.EXTRA_OPEN_INBOX)
            showNotificationsSheet = true
            return
        }
        if (intent.action != Intent.ACTION_SEND) return
        val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val urlMatch = Regex("""https?://\S+""").find(sharedText)
        val extractedUrl = urlMatch?.value ?: sharedText
        val videoId = extractVideoId(extractedUrl)
            ?: Regex("""/shorts/([a-zA-Z0-9_-]{11})""").find(extractedUrl)?.groupValues?.get(1)
        if (videoId == null) {
            android.widget.Toast.makeText(this, "That doesn't look like a YouTube video link", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        playSharedVideoById(videoId)
    }

    private fun playSharedVideoById(videoId: String) {
        val item = dev.sparkynox.sparkytube.homefeed.HomeFeedItem(
            videoId = videoId,
            playlistId = null,
            title = "",
            channelName = "",
            thumbnailUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            channelAvatarUrl = null,
            durationText = "",
            viewCountText = "",
        )
        binding.root.post {
            if (composeNav()) {
                openFeedItem(item)
            } else {
                browseMode = BrowseMode.YOUTUBE
                ensureWebView().loadUrl("https://m.youtube.com/watch?v=$videoId")
                lastResolvedVideoId = null
                resolveAndPlayNative(videoId, fallbackTitle = "")
            }
        }
    }

    /**
     * Resolves and downloads a video by ID directly, independent of
     * whatever is currently playing/loaded in the WebView or player —
     * used by the share-sheet download flow, where the user never opened
     * the video in SparkyTube's own UI at all.
     */
    private fun downloadVideoById(videoId: String) {
        android.widget.Toast.makeText(this, "Resolving video…", android.widget.Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val resolved = dev.sparkynox.sparkytube.extractor.StreamExtractor.resolvePlayableUrl(videoId)
            if (resolved == null) {
                android.widget.Toast.makeText(this@MainActivity, "Couldn't resolve this video", android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }

            // Prefer a progressive (audio-baked-in) stream when one is
            // available -- no muxing needed, fastest path. Falls back to
            // the best adaptive (video-only + separate audio-only) pair
            // now that VideoDownloader can mux them with FFmpeg -- this
            // used to be a hard refusal here (SABR mostly removed
            // progressive streams for anything above 360p), so this
            // fallback is what actually restores higher-quality downloads.
            val progressiveOption = resolved.availableQualities.firstOrNull { it.audioUrl == null }
            val chosenOption = progressiveOption
                ?: resolved.availableQualities.filter { it.audioUrl != null }
                    .maxByOrNull { it.resolutionValue }

            if (chosenOption == null) {
                android.widget.Toast.makeText(
                    this@MainActivity,
                    "No downloadable stream found for this video.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                return@launch
            }

            dev.sparkynox.sparkytube.download.VideoDownloader.downloadVideo(
                this@MainActivity, chosenOption.url, chosenOption.audioUrl,
                resolved.title.ifBlank { videoId }, chosenOption.label, videoId
            )
        }
    }

    private fun maybeWarnVpn() {
        if (dev.sparkynox.sparkytube.net.VpnCheck.warned) return
        if (!dev.sparkynox.sparkytube.net.VpnCheck.isActive(this)) return
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.arePopupsBlocked(this)) return
        if (prefs.getBoolean("vpn_warning_off", false)) return
        dev.sparkynox.sparkytube.net.VpnCheck.warned = true
        dev.sparkynox.sparkytube.ui.showMessagePopup(
            this,
            emote = dev.sparkynox.sparkytube.ui.Emote.VPN,
            title = "VPN Detected",
            message = "A VPN can affect SparkyTube's speed for a while.\nWe recommend not using a VPN.",
            confirmText = "OK",
            dismissText = "Don't remind me",
            onDismiss = { prefs.edit().putBoolean("vpn_warning_off", true).apply() },
        )
    }

    // --- First launch welcome + About dialog ------------------------------------------

    private fun showFirstLaunchDialogIfNeeded() {
        if (prefs.getBoolean(KEY_FIRST_LAUNCH_DONE, false)) return
        prefs.edit().putBoolean(KEY_FIRST_LAUNCH_DONE, true).apply()

        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.arePopupsBlocked(this)) {
            requestBatteryOptimizationExemption()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Welcome to SparkyTube")
            .setMessage(
                "Thanks so much for trying SparkyTube!\n\n" +
                "This app is an independent project — a custom YouTube client " +
                "with native background playback and ad blocking, built from scratch.\n\n" +
                "If you run into a bug or want to request something, please open " +
                "an issue on GitHub — that's the best way to reach the developer."
            )
            .setPositiveButton("Got it") { _, _ -> requestBatteryOptimizationExemption() }
            .setNeutralButton("Open GitHub Issues") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_ISSUES_URL)))
                requestBatteryOptimizationExemption()
            }
            .setCancelable(true)
            .setOnCancelListener { requestBatteryOptimizationExemption() }
            .show()
    }

    /**
     * Many OEMs (Xiaomi/MIUI, OnePlus/OxygenOS, Oppo/ColorOS, etc.) apply
     * aggressive battery optimization that kills background services even
     * when a foreground notification is showing — this is almost certainly
     * why background playback was stopping ~4/10 times. Asking the user to
     * exempt SparkyTube from battery optimization (standard system dialog,
     * not a custom permission) meaningfully improves that reliability.
     */
    private fun requestBatteryOptimizationExemption() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager ?: return
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return

        try {
            val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            // Some OEM ROMs block this intent entirely — fails silently,
            // background playback just stays subject to that OEM's own
            // battery management (nothing more we can do from here).
        }
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(this)
            .setTitle("About SparkyTube")
            .setMessage(
                "SparkyTube is an independent, open-source YouTube client built by " +
                "SparkyNox — a solo developer working entirely from a phone, no PC, " +
                "shipping through GitHub Actions CI/CD.\n\n" +
                "This project exists because building things that don't officially " +
                "\"fit\" the tools you have is still worth doing. Every mod, bot, and " +
                "app in this journey has been about pushing what's possible from a " +
                "phone-only workflow.\n\n" +
                "Found a bug, or want to request a feature? Open an issue on GitHub " +
                "— that's the best way to reach me."
            )
            .setPositiveButton("Close", null)
            .setNeutralButton("GitHub Issues") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_ISSUES_URL)))
            }
            .show()
    }

    // --- Top bar: search + quality + overflow (about) -----------------------------------

    private var topAudio by androidx.compose.runtime.mutableStateOf(false)
    private var topQuality by androidx.compose.runtime.mutableStateOf(false)
    private var overflowItems by androidx.compose.runtime.mutableStateOf<List<dev.sparkynox.sparkytube.ui.OverflowItem>?>(null)

    private var showNotificationsSheet by androidx.compose.runtime.mutableStateOf(false)
    private var showRegionPicker by androidx.compose.runtime.mutableStateOf(false)

    private fun applyRegionChange() {
        dev.sparkynox.sparkytube.settings.ContentRegion.dirty = false
        homeFeedVm.onRegionChanged()
        nav.onRegionChanged()
        val webActive = ::webView.isInitialized && (!composeNav() || webView.visibility == View.VISIBLE)
        if (!isNativePlaybackActive && webActive) webView.reload()
    }

    private fun setupTopBar() {
        dev.sparkynox.sparkytube.notifications.YtNotifications.ensureLoaded(this)
        binding.topBarCompose.setContent {
            dev.sparkynox.sparkytube.ui.SparkyTheme(fill = false) {
                dev.sparkynox.sparkytube.ui.TopBar(
                    showAudio = topAudio,
                    showQuality = topQuality,
                    onAudio = { showAudioTrackPicker() },
                    onQuality = { showQualityPicker() },
                    onSearch = { openSearch() },
                    onSettings = {
                        startActivity(Intent(this, dev.sparkynox.sparkytube.settings.SettingsComposeActivity::class.java))
                    },
                    onOverflow = { showOverflowMenu() },
                    showAvatar = homeFeedVm.loggedIn,
                    avatarUrl = homeFeedVm.accountPhoto,
                    avatarName = homeFeedVm.accountName,
                    onAvatar = { nav.showAccounts = true },
                )
                overflowItems?.let { dev.sparkynox.sparkytube.ui.OverflowSheet(it) { overflowItems = null } }
                if (showNotificationsSheet) {
                    dev.sparkynox.sparkytube.ui.NotificationsSheet(
                        onOpenVideo = { videoId, title -> openVideo(videoId, title) },
                        onRequestPermission = { requestNotificationPermissionIfNeeded() },
                        onDismiss = { showNotificationsSheet = false },
                    )
                }
                if (showRegionPicker) {
                    dev.sparkynox.sparkytube.ui.RegionPickerSheet(
                        selectedCode = dev.sparkynox.sparkytube.settings.ContentRegion.selected,
                        isolateFeed = dev.sparkynox.sparkytube.settings.ContentRegion.isolateFeed,
                        onToggleIsolate = { on ->
                            dev.sparkynox.sparkytube.settings.ContentRegion.setIsolateFeed(this@MainActivity, on)
                            if (dev.sparkynox.sparkytube.settings.ContentRegion.isCustom()) applyRegionChange()
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                if (on) "Region-only feed ON" else "Region-only feed OFF (account personalized)",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        },
                        onSelect = { code ->
                            dev.sparkynox.sparkytube.settings.ContentRegion.set(this@MainActivity, code)
                            applyRegionChange()
                            android.widget.Toast.makeText(
                                this@MainActivity,
                                "Region: ${dev.sparkynox.sparkytube.settings.ContentRegion.label(code)}",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                        },
                        onDismiss = { showRegionPicker = false },
                    )
                }
            }
        }
    }

    private class Shortcut(val label: String, val icon: Int, val active: Boolean = false, val run: () -> Unit)

    // quick-access grid instead of a plain popup, jumps straight into settings pages
    // so nobody has to dig through Settings. toggles (ad block etc) stay out on purpose
    private fun showOverflowMenu() {

        fun settingsAt(section: String) = {
            startActivity(Intent(this, dev.sparkynox.sparkytube.settings.SettingsComposeActivity::class.java)
                .putExtra(dev.sparkynox.sparkytube.settings.SettingsComposeActivity.EXTRA_OPEN_SECTION, section))
        }

        val items = mutableListOf<Shortcut>()
        items += Shortcut("Settings", android.R.drawable.ic_menu_manage) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.settings.SettingsComposeActivity::class.java))
        }
        val unread = dev.sparkynox.sparkytube.notifications.YtNotifications.unseenCount
        items += Shortcut(
            label = if (unread > 0) "Inbox ($unread)" else "Inbox",
            icon = android.R.drawable.ic_popup_reminder,
            active = unread > 0,
        ) {
            showNotificationsSheet = true
        }
        val alertsOn = dev.sparkynox.sparkytube.notifications.YtNotifications.isEnabled(this)
        items += Shortcut(
            label = if (alertsOn) "YT Alerts ON" else "YT Alerts",
            icon = android.R.drawable.ic_lock_idle_alarm,
            active = alertsOn,
        ) {
            val next = dev.sparkynox.sparkytube.notifications.YtNotifications.toggleAlerts(this)
            if (next) requestNotificationPermissionIfNeeded()
            android.widget.Toast.makeText(
                this,
                if (next) "YT Alerts ON (every ${dev.sparkynox.sparkytube.notifications.YtNotifications.intervalMinutes}m)" else "YT Alerts OFF",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
        val incognitoOn = dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        items += Shortcut(
            label = if (incognitoOn) "Incognito ON" else "Incognito",
            icon = android.R.drawable.ic_lock_lock,
            active = incognitoOn,
        ) {
            val next = dev.sparkynox.sparkytube.privacy.IncognitoMode.toggle()
            android.widget.Toast.makeText(
                this,
                if (next) "Incognito mode ON (auto-resets on restart)" else "Incognito mode OFF (session cleared)",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
        val customRegion = dev.sparkynox.sparkytube.settings.ContentRegion.isCustom()
        items += Shortcut(
            label = if (customRegion) "Region: ${dev.sparkynox.sparkytube.settings.ContentRegion.selected}" else "Region",
            icon = android.R.drawable.ic_menu_mapmode,
            active = customRegion,
        ) {
            showRegionPicker = true
        }
        items += Shortcut("Downloads", R.drawable.ic_download) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.download.DownloadsActivity::class.java))
        }
        items += Shortcut("Stats", android.R.drawable.ic_menu_recent_history) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.lunokit.stats.StatsActivity::class.java))
        }
        items += Shortcut("Offline", R.drawable.ic_library) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.download.OfflineLibraryActivity::class.java))
        }
        items += Shortcut("Appearance", android.R.drawable.ic_menu_gallery, run = settingsAt("appearance"))
        items += Shortcut("Player", R.drawable.ic_play, run = settingsAt("player"))
        items += Shortcut("Extraction", android.R.drawable.ic_menu_edit, run = settingsAt("extraction"))
        items += Shortcut("Update", android.R.drawable.stat_sys_download_done) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.update.UpdateActivity::class.java))
        }
        items += Shortcut("Plugins", android.R.drawable.ic_menu_add) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.plugins.PluginsActivity::class.java))
        }
        items += Shortcut("Logs", android.R.drawable.ic_menu_info_details) {
            startActivity(Intent(this, dev.sparkynox.sparkytube.logs.LogsActivity::class.java))
        }
        items += Shortcut("About", R.drawable.ic_about) { showAboutDialog() }

        overflowItems = items.map { dev.sparkynox.sparkytube.ui.OverflowItem(it.label, it.icon, it.run, it.active) }
    }


    /**
     * Long-press-on-feed-card download flow -- resolves the video in the
     * background (spinner dialog) without ever opening it in the player,
     * then asks Audio-or-Video first, then the actual quality/bitrate
     * list for whichever the user picked. Reuses StreamExtractor's normal
     * resolve path and VideoDownloader, same as the in-player download
     * button -- this is just a different entry point into the same flow.
     */
    private fun showFeedDownloadDialog(item: dev.sparkynox.sparkytube.homefeed.HomeFeedItem) {
        val videoId = item.videoId ?: return

        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Resolving…")
            .setMessage("Getting download options for \"${item.title}\"")
            .setCancelable(true)
            .create()
        progressDialog.show()

        lifecycleScope.launch {
            val resolved = resolveStream(videoId)
            progressDialog.dismiss()

            if (resolved == null || resolved.availableQualities.isEmpty()) {
                android.widget.Toast.makeText(this@MainActivity, "Couldn't get download options for this video", android.widget.Toast.LENGTH_SHORT).show()
                return@launch
            }

            val videoOptions = resolved.availableQualities
            // Audio-only entries: same video-only+bestAudio pairing every
            // resolver already builds, just surfaced as their own pickable
            // list here instead of always being muxed into a video quality.
            val audioOptions = videoOptions.mapNotNull { it.audioUrl }.distinct()

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Download")
                .setItems(arrayOf("Video", "Audio only", "Thumbnail (image)")) { _, which ->
                    if (which == 2) {
                        dev.sparkynox.sparkytube.download.ThumbnailDownloader.save(this@MainActivity, videoId, item.title)
                    } else if (which == 0) {
                        showFeedQualityPicker(videoId, item.title, videoOptions)
                    } else if (resolved.downloadAudios.isNotEmpty()) {
                        showAudioDownloadPicker(item.title, videoId, resolved.downloadAudios)
                    } else {
                        showFeedAudioPicker(videoId, item.title, audioOptions)
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showAudioDownloadPicker(title: String, videoId: String?, audios: List<StreamExtractor.DownloadAudioOption>) {
        if (audios.isEmpty()) return
        val best = audios.maxByOrNull { it.kbps } ?: audios.first()
        val choices = listOf(Triple("${best.kbps} kbps · MP3 (universal)", best, "mp3")) +
            audios.map { Triple(it.label, it, if (it.ext == "webm") "webm" else "m4a") }
        val labels = choices.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Audio quality")
            .setItems(labels) { _, which ->
                val (_, a, ext) = choices[which]
                dev.sparkynox.sparkytube.download.VideoDownloader.downloadVideo(
                    this, a.url, null, title, "${a.kbps}kbps", videoId, ext
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFeedQualityPicker(videoId: String, title: String, qualities: List<StreamExtractor.QualityOption>) {
        val labels = qualities.map { StreamExtractor.formatQualityLabel(it.label, it.resolutionValue) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Video quality")
            .setItems(labels) { _, which ->
                val chosen = qualities[which]
                dev.sparkynox.sparkytube.download.VideoDownloader.downloadVideo(
                    this, chosen.url, chosen.audioUrl, title, chosen.label, videoId
                )
                android.widget.Toast.makeText(this, "Downloading ${labels[which]}", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Audio-only download -- no video track, just the raw audio URL
     * downloaded directly (no muxing needed since it's already a single
     * stream). Label is a made-up "Audio" since individual bitrate isn't
     * tracked per-URL in QualityOption -- if only one audio URL exists
     * (the common case, since most resolvers only expose one "best"
     * audio track), this is just one tap with no picker needed.
     */
    private fun showFeedAudioPicker(videoId: String, title: String, audioUrls: List<String>) {
        if (audioUrls.isEmpty()) {
            android.widget.Toast.makeText(this, "No separate audio track found for this video", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (audioUrls.size == 1) {
            dev.sparkynox.sparkytube.download.VideoDownloader.downloadVideo(
                this, audioUrls[0], null, title, "Audio", videoId
            )
            android.widget.Toast.makeText(this, "Downloading audio", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val labels = audioUrls.mapIndexed { i, _ -> "Audio track ${i + 1}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Audio track")
            .setItems(labels) { _, which ->
                dev.sparkynox.sparkytube.download.VideoDownloader.downloadVideo(
                    this, audioUrls[which], null, title, labels[which], videoId
                )
                android.widget.Toast.makeText(this, "Downloading ${labels[which]}", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openSearch() {
        dev.sparkynox.sparkytube.telemetry.Telemetry.count(this, "search")
        nav.searchVisible = true
        leaveWatch()
        showComposeHost()
    }

    private fun showSearchDialog() {
        val input = EditText(this).apply {
            hint = "Search YouTube"
            setSingleLine(true)
        }
        val container = wrapWithDialogMargin(this, input)

        AlertDialog.Builder(this)
            .setTitle("Search")
            .setView(container)
            .setPositiveButton("Search") { _, _ ->
                val query = input.text?.toString()?.trim().orEmpty()
                if (query.isNotEmpty() && composeNav() && browseMode == BrowseMode.YOUTUBE) {
                    leaveWatch()
                    nav.push("Results for \"$query\"", dev.sparkynox.sparkytube.homefeed.FeedState.Source.Search(query))
                    showComposeHost()
                } else if (query.isNotEmpty()) {
                    val encoded = Uri.encode(query)
                    stopNativePlayback()
                    val searchUrl = "https://m.youtube.com/results?search_query=$encoded"
                    browseMode = BrowseMode.YOUTUBE
                    ensureWebView().loadUrl(searchUrl)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()

        input.requestFocus()
    }

    // shared by the old dialog and the player settings sheet
    // where the video really is. While it is still loading (or stalled) the player says 0:00 although it was told to start later
    private fun bestPosition(): Long {
        val cur = mediaController?.currentPosition ?: 0L
        return if (controllerVideoId != null && lastGoodPosId == controllerVideoId && cur < 2_000 && lastGoodPos > cur) lastGoodPos else cur
    }

    private fun buildMediaItem(
        streamUrl: String,
        title: String,
        isHls: Boolean,
        audioUrl: String?,
        videoId: String?,
    ): androidx.media3.common.MediaItem {
        val metadataBuilder = androidx.media3.common.MediaMetadata.Builder()
            .setTitle(title)
            .setDisplayTitle(title)
        if (!videoId.isNullOrBlank()) {
            metadataBuilder.setArtworkUri(android.net.Uri.parse("https://i.ytimg.com/vi/$videoId/hqdefault.jpg"))
        }

        val extras = android.os.Bundle()
        if (audioUrl != null) extras.putString(dev.sparkynox.sparkytube.player.PlaybackService.EXTRA_AUDIO_URL, audioUrl)

        val itemBuilder = androidx.media3.common.MediaItem.Builder()
            .setUri(streamUrl)
            .setMediaMetadata(metadataBuilder.build())
            .setRequestMetadata(
                androidx.media3.common.MediaItem.RequestMetadata.Builder()
                    .setExtras(extras)
                    .build()
            )

        if (isHls) {
            itemBuilder.setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
            // closer to the live edge than the manifest default, and only a hair of speed change to catch up
            itemBuilder.setLiveConfiguration(
                androidx.media3.common.MediaItem.LiveConfiguration.Builder()
                    .setTargetOffsetMs(6_000)
                    .setMinPlaybackSpeed(0.97f)
                    .setMaxPlaybackSpeed(1.03f)
                    .build()
            )
        }
        return itemBuilder.build()
    }

    private fun fallbackWarmAndSwap(
        seq: Int,
        targetVideoId: String?,
        streamUrl: String,
        audioUrl: String?,
        curAudio: String?,
        fallbackTitle: String,
        targetQualityLabel: String?,
        displayLabel: String,
        fromSmartAuto: Boolean,
        audioOnly: Boolean = false,
        onSwitchedCb: (() -> Unit)? = null,
    ) {
        val audioToWarm = audioUrl?.takeIf { it != curAudio }
        lifecycleScope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                dev.sparkynox.sparkytube.net.NetCache.warmForSwitch(streamUrl, audioToWarm)
            }
            if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId || !isNativePlaybackActive) return@launch
            if (!ok) {
                if (!fromSmartAuto) {
                    android.widget.Toast.makeText(this@MainActivity, "Couldn't switch to $displayLabel (kept current quality)", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    qualityAuto.noteSmartFailure(isUpgrade = false)
                }
                return@launch
            }
            if (targetQualityLabel != null) currentQualityLabel = targetQualityLabel
            val livePos = bestPosition()
            val liveTitle = mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: fallbackTitle
            playOnController(
                streamUrl = streamUrl,
                title = liveTitle,
                isHls = false,
                startPositionMs = livePos,
                audioUrl = audioUrl,
                videoId = targetVideoId,
                audioOnly = audioOnly,
            )
            if (fromSmartAuto && !audioOnly) {
                qualityAuto.noteSmartSuccess(isUpgrade = false)
                android.widget.Toast.makeText(this@MainActivity, "Switched to $displayLabel (slow network)", android.widget.Toast.LENGTH_SHORT).show()
            }
            onSwitchedCb?.invoke()
        }
    }

    private var qualitySwitchSeq = 0

    private fun applyQuality(which: Int, fromSmartAuto: Boolean = false, isAutoUpgrade: Boolean = false) {
        val chosen = currentQualities.getOrNull(which) ?: return
        val targetVideoId = lastResolvedVideoId
        val c = mediaController
        val curItem = c?.currentMediaItem
        val curUri = curItem?.localConfiguration?.uri?.toString()
        val curAudio = curItem?.requestMetadata?.extras?.getString(dev.sparkynox.sparkytube.player.PlaybackService.EXTRA_AUDIO_URL)

        // While Music Mode streams pure audio-only, remember the chosen resolution for video mode without loading video bytes.
        if (isMusicModeActive && isAudioOnlyStream) {
            if (fromSmartAuto) return
            currentQualityLabel = chosen.label
            userPickedQuality = true
            val displayLabel = StreamExtractor.formatQualityLabel(chosen.label, chosen.resolutionValue)
            android.widget.Toast.makeText(this, "Saved $displayLabel for video mode", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        // Already playing this exact stream/audio pair: no reset needed.
        if (curUri == chosen.url && curAudio == chosen.audioUrl) {
            currentQualityLabel = chosen.label
            if (!fromSmartAuto) userPickedQuality = true
            return
        }

        val currentTitle = c?.mediaMetadata?.title?.toString() ?: ""
        val displayLabel = StreamExtractor.formatQualityLabel(chosen.label, chosen.resolutionValue)
        val seq = ++qualitySwitchSeq

        // Clear any stale resolving indicator on a manual quality switch for the active video.
        if (!fromSmartAuto && targetVideoId != null && targetVideoId == controllerVideoId) {
            isResolving = false
            binding.loadingSpinner.visibility = View.GONE
        }

        val isActivelyPlaying = c != null &&
            isNativePlaybackActive &&
            !isLiveStream &&
            targetVideoId != null &&
            c.playbackState == Player.STATE_READY &&
            c.isPlaying

        if (!isActivelyPlaying) {
            if (!fromSmartAuto) {
                userPickedQuality = true
                consecutivePlayerErrorCount = 0
                muxedRescueTriedForId = null
            }
            currentQualityLabel = chosen.label
            playOnController(
                streamUrl = chosen.url,
                title = currentTitle,
                isHls = false,
                startPositionMs = bestPosition(),
                audioUrl = chosen.audioUrl,
                videoId = targetVideoId,
                audioOnly = false,
            )
            if (fromSmartAuto) {
                qualityAuto.noteSmartSuccess(isUpgrade = isAutoUpgrade)
                val msg = if (isAutoUpgrade) "Switched to $displayLabel" else "Switched to $displayLabel (slow network)"
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
            return
        }

        if (!fromSmartAuto) {
            userPickedQuality = true
            consecutivePlayerErrorCount = 0
            muxedRescueTriedForId = null
            android.widget.Toast.makeText(this, "Switching to $displayLabel…", android.widget.Toast.LENGTH_SHORT).show()
        }
        dev.sparkynox.sparkytube.logs.LogRecorder.d("Player", "quality switch -> $displayLabel (manual=${!fromSmartAuto}, autoUp=$isAutoUpgrade)")

        // Pre-buffer the new quality on a muted standby ExoPlayer while the current quality keeps playing uninterrupted.
        val nextItem = buildMediaItem(chosen.url, currentTitle, isHls = false, audioUrl = chosen.audioUrl, videoId = targetVideoId)
        dev.sparkynox.sparkytube.player.PlaybackService.switchQualitySeamless(
            mediaItem = nextItem,
            allowRestartFallback = !isAutoUpgrade,
            onSwitched = {
                if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                isAudioOnlyStream = false
                currentQualityLabel = chosen.label
                consecutivePlayerErrorCount = 0
                if (!fromSmartAuto) {
                    android.widget.Toast.makeText(this, "Now playing $displayLabel", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    qualityAuto.noteSmartSuccess(isUpgrade = isAutoUpgrade)
                    val msg = if (isAutoUpgrade) "Switched to $displayLabel" else "Switched to $displayLabel (slow network)"
                    android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            onFallback = {
                if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId || !isNativePlaybackActive) return@switchQualitySeamless
                fallbackWarmAndSwap(
                    seq, targetVideoId, chosen.url, chosen.audioUrl, curAudio,
                    currentTitle, chosen.label, displayLabel, fromSmartAuto,
                    audioOnly = false,
                )
            },
            onFailed = {
                if (seq != qualitySwitchSeq || lastResolvedVideoId != targetVideoId) return@switchQualitySeamless
                if (!fromSmartAuto) {
                    android.widget.Toast.makeText(this, "Couldn't switch to $displayLabel (kept current quality)", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    qualityAuto.noteSmartFailure(isUpgrade = isAutoUpgrade)
                }
            },
        )
    }

    /** Smart Auto: if buffering drags out or measured speed drops below what the current quality needs,
     *  automatically step down (480p -> 360p -> 240p -> 144p, or down from manually picked HD). */
    private fun maybeSmartDowngradeQuality() {
        if (isAudioOnlyStream) return
        qualityAuto.maybeDowngrade(
            this, mediaController, currentQualities, currentQualityLabel,
            userPickedQuality, isNativePlaybackActive, isLiveStream, isResolving, userInitiatedPause,
        ) { idx, fromAuto -> applyQuality(idx, fromAuto, isAutoUpgrade = false) }
    }

    private fun maybeSmartUpgradeQuality() {
        if (isAudioOnlyStream) return
        qualityAuto.maybeUpgrade(
            this, mediaController, currentQualities, currentQualityLabel,
            userPickedQuality, isNativePlaybackActive, isLiveStream, isResolving, userInitiatedPause,
        ) { idx, fromAuto -> applyQuality(idx, fromAuto, isAutoUpgrade = true) }
    }

    private fun hlsTrackOptions(): List<Pair<String, Int>> {
        val c = mediaController ?: return emptyList()
        val heights = linkedSetOf<Int>()
        for (group in c.currentTracks.groups) {
            if (group.type != androidx.media3.common.C.TRACK_TYPE_VIDEO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val h = group.getTrackFormat(i).height
                if (h > 0) heights.add(h)
            }
        }
        if (heights.isEmpty()) return emptyList()
        return listOf("Auto" to 0) + heights.sortedDescending().map { h ->
            StreamExtractor.formatQualityLabel("${h}p", h) to h
        }
    }

    private fun currentHlsQualityLabel(): String {
        val c = mediaController ?: return "Auto"
        val picked = currentQualityLabel
        if (picked.isNotBlank() && picked != "Auto" && userPickedQuality) {
            return StreamExtractor.formatQualityLabel(picked)
        }
        val activeH = c.videoSize.height.takeIf { it > 0 }
        return if (activeH != null) "Auto (${activeH}p)" else "Auto"
    }

    private fun applyHlsHeight(height: Int) {
        val c = mediaController ?: return
        val builder = c.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            .clearVideoSizeConstraints()
        if (height <= 0) {
            userPickedQuality = false
            currentQualityLabel = "Auto"
            c.trackSelectionParameters = builder.build()
            android.widget.Toast.makeText(this, "Quality: Auto", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        var matched = false
        for (group in c.currentTracks.groups) {
            if (group.type != androidx.media3.common.C.TRACK_TYPE_VIDEO) continue
            val indices = (0 until group.length).filter { i ->
                group.isTrackSupported(i) && group.getTrackFormat(i).height == height
            }
            if (indices.isNotEmpty()) {
                builder.addOverride(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, indices))
                matched = true
            }
        }
        if (!matched) {
            builder.setMaxVideoSize(Int.MAX_VALUE, height)
        }
        userPickedQuality = true
        currentQualityLabel = "${height}p"
        c.trackSelectionParameters = builder.build()
        val label = StreamExtractor.formatQualityLabel("${height}p", height)
        android.widget.Toast.makeText(this, "Quality: $label", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun showQualityPicker() {
        pendingUpgrade?.let { (uid, first) ->
            if (uid == lastResolvedVideoId && currentQualities.size <= 1) {
                pendingUpgrade = null
                android.widget.Toast.makeText(this, "Loading more qualities…", android.widget.Toast.LENGTH_SHORT).show()
                startQualityUpgrade(uid, first, force = true)
            }
        }
        if (currentQualities.isNotEmpty()) {
            dev.sparkynox.sparkytube.player.PlayerDialogs.showQualityPicker(
                this, currentQualities, currentQualityLabel,
            ) { applyQuality(it) }
        } else {
            dev.sparkynox.sparkytube.player.PlayerDialogs.showHlsQualityPicker(
                this, hlsTrackOptions(), currentHlsQualityLabel(),
            ) { applyHlsHeight(it) }
        }
    }

    private fun showAudioTrackPicker() {
        dev.sparkynox.sparkytube.player.PlayerDialogs.showAudioTrackPicker(
            this, currentAudioTracks, currentAudioTrackLabel,
        ) { chosen ->
            val currentQuality = currentQualities.firstOrNull { it.label == currentQualityLabel }
            val keepAudioOnly = isMusicModeActive && !isLiveStream
            if (!keepAudioOnly && currentQuality == null) return@showAudioTrackPicker
            val targetUrl = if (keepAudioOnly) chosen.url else currentQuality!!.url
            val targetAudio = if (keepAudioOnly) null else chosen.url
            val c = mediaController
            val targetVideoId = lastResolvedVideoId
            val currentTitle = c?.mediaMetadata?.title?.toString() ?: ""
            val curAudio = c?.currentMediaItem?.requestMetadata?.extras?.getString(dev.sparkynox.sparkytube.player.PlaybackService.EXTRA_AUDIO_URL)
            if (c != null && isNativePlaybackActive && !isLiveStream && targetVideoId != null &&
                c.playbackState == Player.STATE_READY && c.isPlaying
            ) {
                val seq = ++qualitySwitchSeq
                val nextItem = buildMediaItem(targetUrl, currentTitle, isHls = false, audioUrl = targetAudio, videoId = targetVideoId)
                dev.sparkynox.sparkytube.player.PlaybackService.switchQualitySeamless(
                    mediaItem = nextItem,
                    allowRestartFallback = true,
                    onSwitched = {
                        if (seq == qualitySwitchSeq) {
                            currentAudioTrackLabel = chosen.label
                            isAudioOnlyStream = keepAudioOnly
                        }
                    },
                    onFallback = {
                        if (seq == qualitySwitchSeq) {
                            currentAudioTrackLabel = chosen.label
                            fallbackWarmAndSwap(
                                seq, targetVideoId, targetUrl, targetAudio, curAudio,
                                currentTitle, null, chosen.label, fromSmartAuto = false,
                                audioOnly = keepAudioOnly,
                            )
                        }
                    },
                    onFailed = {
                        if (seq == qualitySwitchSeq) {
                            android.widget.Toast.makeText(this, "Couldn't switch audio track", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            } else {
                currentAudioTrackLabel = chosen.label
                playOnController(
                    streamUrl = targetUrl,
                    title = currentTitle,
                    isHls = false,
                    startPositionMs = bestPosition(),
                    audioUrl = targetAudio,
                    videoId = targetVideoId,
                    audioOnly = keepAudioOnly,
                )
            }
        }
    }

    // If a play is requested before the MediaController has finished
    // connecting (e.g. user taps a video right as the app launches), the
    // request used to be silently dropped — this is what caused roughly
    // 4/10 plays to just do nothing. Now it's queued and flushed as soon
    // as the controller connects.
    private data class PendingPlay(
        val streamUrl: String,
        val title: String,
        val isHls: Boolean,
        val startPositionMs: Long,
        val audioUrl: String?,
        val videoId: String? = null,
        val audioOnly: Boolean = false,
    )
    private var pendingPlay: PendingPlay? = null

    /**
     * Loads and plays a stream URL through the connected MediaController —
     * this is the standard Player API (setMediaItem/prepare/play), used
     * instead of a custom service method so playback goes through the same
     * MediaController that Media3 needs connected for notifications to work.
     */
    private fun playOnController(
        streamUrl: String,
        title: String,
        isHls: Boolean,
        startPositionMs: Long = 0L,
        audioUrl: String? = null,
        videoId: String? = null,
        audioOnly: Boolean = false,
    ) {
        playStartedAt = android.os.SystemClock.elapsedRealtime()
        isAudioOnlyStream = audioOnly
        dev.sparkynox.sparkytube.player.PlaybackService.setKeepAlive(true)
        dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
        dev.sparkynox.sparkytube.player.PlaybackService.isWaitingForNextResolve = false
        dev.sparkynox.sparkytube.player.LoadingNotification.clearPendingUpdate()
        if (videoId != null && videoId == controllerVideoId) {
            isResolving = false
            binding.loadingSpinner.visibility = View.GONE
        }
        val controller = mediaController
        if (controller == null) {
            // Not connected yet — queue it. connectMediaController's listener
            // flushes this the moment the controller becomes available.
            pendingPlay = PendingPlay(streamUrl, title, isHls, startPositionMs, audioUrl, videoId, audioOnly)
            return
        }

        val mediaItem = buildMediaItem(streamUrl, title, isHls, audioUrl, videoId)
        // a live master playlist lists every size up to 1080p+, starting at the top one is what made it slow:
        // cap it at the default quality from Settings. Normal videos have their own url per quality, no cap.
        controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon().apply {
            clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            if (isHls) setMaxVideoSize(Int.MAX_VALUE, maxOf(dev.sparkynox.sparkytube.extractor.StreamExtractor.preferredQualityTarget(), 240))
            else clearVideoSizeConstraints()
        }.build()

        if (startPositionMs > 0) {
            controller.setMediaItem(mediaItem, startPositionMs)
        } else {
            controller.setMediaItem(mediaItem)
        }
        if (videoId != controllerVideoId) qualitySwitchSeq++
        controllerVideoId = videoId
        dev.sparkynox.sparkytube.captions.Captions.onVideo(videoId)
        lastGoodPos = startPositionMs
        lastGoodPosId = videoId
        pendingSeekMs = if (!isHls && startPositionMs >= 3_000L) startPositionMs else 0L
        pendingSeekForId = if (pendingSeekMs > 0L) videoId else null
        prepareAtMs = android.os.SystemClock.elapsedRealtime()
        qualityAuto.notePreparing(prepareAtMs)
        prepareDesc = "${if (isHls) "hls" else if (audioUrl != null) "adaptive video+audio" else "muxed mp4"}, ${currentQualityLabel ?: "?"}"
        controller.prepare()
        // our own pause of the previous video counts as "user request" too, clear it or nothing resumes this one
        userInitiatedPause = false
        playStartedAt = android.os.SystemClock.elapsedRealtime()
        controller.play()
        val seq = ++playSeq
        if (!videoId.isNullOrBlank()) for (wait in longArrayOf(1500L, 4000L, 9000L)) {
            pollHandler.postDelayed({ kickIfStuckPaused(videoId, seq) }, wait)
        }
        firstFrameSeen = false
        endStuckTicks = 0
        if (!videoId.isNullOrBlank()) pollHandler.postDelayed({ checkFirstFrame(videoId, 0, seq) }, 3000L)

        // Fresh media item just got set -- reset the save-throttle counter
        // so the next periodic save happens ~5s into THIS video, not
        // whenever the old counter happened to hit 8. Without this, a
        // save could land right after a video switch while currentPosition
        // still briefly reflects the previous stream (setMediaItem/prepare
        // aren't instant), which was saving the wrong video's position
        // under the new video's id -- exactly the "new video resumes from
        // the old one's timestamp" bug.
        ticksSinceLastPositionSave = 0

        setPlayerTitle(title)
    }

    /**
     * PlayerView lazily inflates its controller_layout_id the first time
     * controls actually need to show — calling findViewById too early (e.g.
     * the moment playback starts, before the user has ever tapped to reveal
     * controls) can return null and silently drop the title. Retries a
     * short handful of times instead of giving up on the first miss, which
     * is what caused the title to sometimes just never appear.
     */
    private fun setPlayerTitle(title: String, attempt: Int = 0) {
        val titleText = playerView.findViewById<android.widget.TextView>(R.id.exo_title_text)
        if (titleText != null) {
            titleText.text = title
        } else if (attempt < 5) {
            pollHandler.postDelayed({ setPlayerTitle(title, attempt + 1) }, 200)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // checks the latest GitHub release when the app opens. A newer version opens the update screen
    // (with Later), a release marked [force] opens it without a way out
    private fun checkForUpdatesOnce() {
        lifecycleScope.launch {
            val m = dev.sparkynox.sparkytube.update.UpdateManager
            m.checkNow(this@MainActivity)
            val l = m.latest
            if (l == null || !m.hasUpdate(this@MainActivity) || isFinishing || isDestroyed) return@launch
            val optIn = dev.sparkynox.sparkytube.settings.SettingsPrefs.isUpdaterEnabled(this@MainActivity) &&
                !dev.sparkynox.sparkytube.settings.SettingsPrefs.arePopupsBlocked(this@MainActivity)
            if (!l.mandatory && !optIn) return@launch
            startActivity(
                Intent(this@MainActivity, dev.sparkynox.sparkytube.update.UpdateActivity::class.java)
                    .putExtra(dev.sparkynox.sparkytube.update.UpdateActivity.EXTRA_PROMPT, true)
            )
        }
    }

    // coming back from the update screen (or Home) with a mandatory update still pending: show it again
    private fun reopenForcedUpdate() {
        val m = dev.sparkynox.sparkytube.update.UpdateManager
        val l = m.latest ?: return
        if (l.mandatory && m.hasUpdate(this)) {
            startActivity(
                Intent(this, dev.sparkynox.sparkytube.update.UpdateActivity::class.java)
                    .putExtra(dev.sparkynox.sparkytube.update.UpdateActivity.EXTRA_PROMPT, true)
            )
        }
    }

    private fun formatReleaseDate(isoDate: String): String {
        if (isoDate.isBlank()) return "Unknown"
        return try {
            val parsed = java.time.Instant.parse(isoDate)
            val formatter = java.time.format.DateTimeFormatter
                .ofPattern("dd MMM yyyy, hh:mm a")
                .withZone(java.time.ZoneId.systemDefault())
            formatter.format(parsed)
        } catch (e: Exception) {
            isoDate
        }
    }

    /**
     * Shows the custom no-internet/connection-error screen (mascot + title
     * + reason + retry), replacing WebView's own default browser-style
     * error page. The reason text passed in is WebView's own error
     * description (e.g. "net::ERR_INTERNET_DISCONNECTED") — shown as-is
     * since it's genuinely useful for diagnosing which specific network
     * problem occurred, not because it's user-friendly wording.
     */
    // a validated connection, i.e. Android itself got through to the internet
    private fun isOnline(): Boolean {
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun showConnectionErrorScreen(reason: String?) {
        binding.connectionErrorInclude.root.visibility = View.VISIBLE
        binding.loadingSpinner.visibility = View.GONE
        val reasonView = binding.connectionErrorInclude.root
            .findViewById<android.widget.TextView>(R.id.connectionErrorReason)
        reasonView.text = if (!reason.isNullOrBlank()) {
            "Check your Wi-Fi or mobile data and try again.\n($reason)"
        } else {
            "Check your Wi-Fi or mobile data and try again."
        }
    }

    private fun hideConnectionErrorScreen() {
        binding.connectionErrorInclude.root.visibility = View.GONE
    }

    private fun setupConnectionErrorRetry() {
        val retryBtn = binding.connectionErrorInclude.root
            .findViewById<View>(R.id.connectionErrorRetryBtn)
        retryBtn.setOnClickListener {
            hideConnectionErrorScreen()
            if (::webView.isInitialized) webView.reload()
        }
    }

    private var lastWebViewRebuild = 0L

    private fun ensureWebView(): dev.sparkynox.sparkytube.webview.AlwaysVisibleWebView {
        if (!::webView.isInitialized) setupWebView()
        return webView
    }

    private fun rebuildWebView() {
        if (!::webView.isInitialized) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastWebViewRebuild < 5_000) return
        lastWebViewRebuild = now
        val wasVisible = webView.visibility == View.VISIBLE
        val url = webView.url?.takeIf { it.startsWith("http") }
        binding.webViewContainer.removeView(webView)
        webView.destroy()
        setupWebView()
        if (composeNav() && !wasVisible) {
            webView.visibility = View.INVISIBLE
            webView.onPause()
            webView.loadUrl("about:blank")
        } else {
            webView.loadUrl(url ?: "about:blank")
        }
        dev.sparkynox.sparkytube.logs.LogRecorder.i("WebView", "rebuilt after the renderer died")
    }

    private fun setupWebView() {
        webView = dev.sparkynox.sparkytube.webview.AlwaysVisibleWebView(this)
        binding.webViewContainer.addView(
            webView,
            0,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // keep the page's renderer process alive while the app is in the background, otherwise Android
        // can kill it and the hidden history player dies with it
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            val hidden = composeNav()
            webView.setRendererPriorityPolicy(
                if (hidden) WebView.RENDERER_PRIORITY_WAIVED else WebView.RENDERER_PRIORITY_IMPORTANT,
                hidden,
            )
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            userAgentString = userAgentString + " SparkyTube/1.0"
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            // Popup/new-window ads (window.open() calls from ad scripts)
            // are the main "popup ad" vector on ad-heavy sites like
            // Crunchyroll's free tier. Leaving multipleWindows off (the
            // default) already stops most of these, but WebChromeClient
            // below explicitly refuses any that still request one.
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            // Data Saver toggles this at runtime too (see
            // applyDataSaverWebViewSettings) -- set here as the initial
            // state so a cold app start already respects the saved
            // preference before the first page even loads.
            loadsImagesAutomatically = !dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this@MainActivity)
        }

        // Continuous JS <-> Kotlin channel.
        webView.addJavascriptInterface(JsBridge(this), "SparkyBridge")
        webView.addJavascriptInterface(
            dev.sparkynox.sparkytube.plugins.PluginBridge(this, pluginHost),
            "SparkyPlugins"
        )

        webView.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                // Refuse every popup/new-window request outright — this is
                // exactly the "popup ad" pattern (an ad script calling
                // window.open()) rather than a real link the user tapped,
                // since real navigation goes through the current WebView
                // instead of asking for a new window.
                return false
            }

            // WebView has no native fullscreen of its own — when a page's
            // own JS calls video.requestFullscreen() (Crunchyroll's
            // player), the WebView asks the app (via these two callbacks)
            // to supply a view to render into and to restore things when
            // fullscreen is exited. Without this pair, tapping fullscreen
            // on Crunchyroll's player did nothing because there was
            // nowhere for WebView to put the fullscreen content.
            override fun onShowCustomView(view: android.view.View, callback: CustomViewCallback) {
                if (fullscreenVideoView != null) {
                    callback.onCustomViewHidden()
                    return
                }

                fullscreenVideoView = view
                fullscreenVideoCallback = callback

                binding.fullscreenVideoContainer.addView(
                    view,
                    android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                binding.fullscreenVideoContainer.visibility = View.VISIBLE
                binding.topBar.visibility = View.GONE
                binding.bottomNav.visibility = View.GONE

                val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                applyDisplayCutoutMode(true)
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
                insetsController.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                insetsController.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }

            override fun onHideCustomView() {
                val view = fullscreenVideoView ?: return
                binding.fullscreenVideoContainer.removeView(view)
                binding.fullscreenVideoContainer.visibility = View.GONE
                binding.topBar.visibility = View.VISIBLE
                binding.bottomNav.visibility = View.VISIBLE

                val insetsController = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                applyDisplayCutoutMode(false)
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
                insetsController.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

                fullscreenVideoCallback?.onCustomViewHidden()
                fullscreenVideoView = null
                fullscreenVideoCallback = null
            }
        }

        webView.webViewClient = object : WebViewClient() {

            // the renderer was killed (memory, or the system). the WebView is useless after that,
            // so it gets rebuilt, otherwise the hidden history player never comes back
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                dev.sparkynox.sparkytube.logs.LogRecorder.w("WebView", "renderer gone, crashed=${detail.didCrash()}")
                if (view === webView) runOnUiThread { rebuildWebView() }
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val url = request.url.toString()

                // custom_feed.html + youtube_skin.css/js all load from
                // appassets.androidplatform.net (WebViewAssetLoader) instead
                // of file:// -- file:// URLs get treated as a different
                // origin than https://m.youtube.com by the WebView, which
                // breaks CORS/localStorage/cookie access these need.
                assetLoader.shouldInterceptRequest(request.url)?.let { return it }

                if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isAdBlockEnabled(this@MainActivity) &&
                    adBlockEngine.shouldBlockRequest(url, request.requestHeaders?.get("Referer") ?: "https://m.youtube.com/", request.requestHeaders?.get("Accept"), request.isForMainFrame)
                ) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this@MainActivity) &&
                    adBlockEngine.shouldBlockForDataSaver(url)
                ) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                super.onReceivedError(view, request, error)

                // Only care about the main page failing to load, not a
                // sub-resource (an ad domain we already block, a tracker
                // pixel timing out, etc.) — those fail constantly and
                // don't mean the user has no internet.
                if (!request.isForMainFrame) return

                // Only genuine connectivity-type failures show the custom
                // screen. Other WebView error codes (bad URL, unsupported
                // scheme, etc.) aren't "no internet" and showing this
                // screen for those would be misleading.
                val isConnectivityError = when (error.errorCode) {
                    android.webkit.WebViewClient.ERROR_HOST_LOOKUP,
                    android.webkit.WebViewClient.ERROR_CONNECT,
                    android.webkit.WebViewClient.ERROR_TIMEOUT,
                    android.webkit.WebViewClient.ERROR_IO,
                    android.webkit.WebViewClient.ERROR_UNKNOWN -> true
                    else -> false
                }
                if (!isConnectivityError) return

                val desc = error.description?.toString().orEmpty()
                // a page replaced by the next one (the hidden history player loads watch pages, redirects, quick
                // taps) reports net::ERR_ABORTED as ERROR_UNKNOWN. that is not a connection problem
                if (desc.contains("ERR_ABORTED") || desc.contains("ERR_BLOCKED")) return
                // the phone has a working connection: a failed load here is a one-off, YouTube's own
                // page and the retry will handle it, no scary screen
                if (error.errorCode == android.webkit.WebViewClient.ERROR_UNKNOWN && isOnline()) return
                // the page of a video that is already playing natively isn't what the person is looking at
                if (isNativePlaybackActive && extractVideoId(request.url.toString()) != null && isOnline()) {
                    dev.sparkynox.sparkytube.logs.LogRecorder.w("WebView", "history page failed ($desc), ignored")
                    return
                }

                dev.sparkynox.sparkytube.logs.LogRecorder.w("WebView", "main frame failed: ${error.errorCode} $desc")
                showConnectionErrorScreen(error.description?.toString())
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // the compose screens have their own loader
                binding.loadingSpinner.visibility = if (composeNav()) View.GONE else View.VISIBLE
                hideConnectionErrorScreen()

                // about:blank is the hidden history player being cleared, it must not stop the video that just started
                if (browseMode == BrowseMode.YOUTUBE && url != null && !url.startsWith("about:") && extractVideoId(url) == null && !isMiniPlayerActive) {
                    stopNativePlayback()
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                binding.loadingSpinner.visibility = View.GONE

                injectAlwaysOnLayer(view)
                if (isYoutubeSkinActive) injectYoutubeSkinAssets()
            }
        }
    }

    // current app palette as css variables, injected.css reads them (--st-*)
    private fun themeVars(): String {
        fun hex(id: Int) = String.format("#%06X", 0xFFFFFF and getColor(id))
        return ":root{--st-bg:${hex(R.color.bg_root)};--st-surface:${hex(R.color.bg_surface)};" +
            "--st-text:${hex(R.color.text_primary)};--st-text2:${hex(R.color.text_secondary)};}\n"
    }

    private fun injectAlwaysOnLayer(view: WebView) {
        val cssInjectJs = """
            (function() {
                var s = document.getElementById('sparkytube-native-style');
                if (!s) {
                    s = document.createElement('style');
                    s.id = 'sparkytube-native-style';
                    document.documentElement.appendChild(s);
                }
                s.textContent = ${org.json.JSONObject.quote(themeVars() + cssPayload)};
            })();
        """.trimIndent()

        view.evaluateJavascript(cssInjectJs, null)
        view.evaluateJavascript(jsPayload, null)

        // plugins: the runtime first, then each plugin on its own (only on youtube pages)
        if ((view.url ?: "").contains("youtube.com")) {
            dev.sparkynox.sparkytube.plugins.PluginStore.injectionScripts(this).forEach {
                view.evaluateJavascript(it, null)
            }
        }

        // User-supplied CSS from Settings, injected as its own <style> tag
        // AFTER SparkyTube's own so it wins on any selector clash — lets
        // someone override or add to the built-in styling without needing
        // a whole app rebuild for a cosmetic tweak.
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isCustomCssEnabled(this)) {
            val customCss = dev.sparkynox.sparkytube.settings.SettingsPrefs.getCustomCss(this)
            if (customCss.isNotBlank()) {
                val customCssInjectJs = """
                    (function() {
                        var s = document.getElementById('sparkytube-custom-style');
                        if (!s) {
                            s = document.createElement('style');
                            s.id = 'sparkytube-custom-style';
                            document.documentElement.appendChild(s);
                        }
                        s.textContent = ${org.json.JSONObject.quote(customCss)};
                    })();
                """.trimIndent()
                view.evaluateJavascript(customCssInjectJs, null)
            }
        }
    }

    private var barsController: dev.sparkynox.sparkytube.ui.BarsController? = null

    private fun setupBottomNav() {
        // top and bottom bar slide away while scrolling down and come back on the way up
        barsController = dev.sparkynox.sparkytube.ui.BarsController(binding.topBar, binding.bottomNav)
        dev.sparkynox.sparkytube.ui.BarsScroll.onDirection = { hide -> barsController?.setHidden(hide) }
        binding.bottomNav.setContent {
            dev.sparkynox.sparkytube.ui.SparkyTheme(fill = false) {
                dev.sparkynox.sparkytube.ui.AppNavBar(selected = nav.tab, onSelect = { onTabSelected(it) })
            }
        }
    }

    // bars back after a scroll hide, the watch page, the mini player or the Shorts viewer
    private fun restoreBars() {
        if (isPlayerFullscreen || nav.shortsViewerOpen || isInPictureInPictureMode) return
        binding.topBar.visibility = View.VISIBLE
        binding.bottomNav.visibility = View.VISIBLE
        barsController?.show()
    }

    private fun onTabSelected(tab: dev.sparkynox.sparkytube.ui.NavViewModel.Tab) {
        barsController?.show()
        if (!composeNav()) {
            // YouTube-skin / custom-HTML feed styles still browse the real site in the WebView
            nav.tab = tab
            navigateToSection(
                when (tab) {
                    dev.sparkynox.sparkytube.ui.NavViewModel.Tab.HOME -> HOME_URL
                    dev.sparkynox.sparkytube.ui.NavViewModel.Tab.SHORTS -> "https://m.youtube.com/shorts"
                    dev.sparkynox.sparkytube.ui.NavViewModel.Tab.SUBS -> "https://m.youtube.com/feed/subscriptions"
                    dev.sparkynox.sparkytube.ui.NavViewModel.Tab.LIBRARY -> "https://m.youtube.com/feed/library"
                }
            )
            return
        }
        cancelWebViewLogin()
        nav.searchVisible = false
        leaveWatch()
        nav.pages.clear()
        nav.channels.clear()
        nav.tab = tab
        showComposeHost()
        if (tab == dev.sparkynox.sparkytube.ui.NavViewModel.Tab.SHORTS) {
            // the Shorts tab opens the native player straight away (the grid is behind it)
            nav.loadShorts()
            lifecycleScope.launch {
                val list = kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    androidx.compose.runtime.snapshotFlow { nav.shorts }.first { it.isNotEmpty() }
                }
                if (list != null && nav.tab == dev.sparkynox.sparkytube.ui.NavViewModel.Tab.SHORTS && !nav.shortsViewerOpen) {
                    nav.openShorts(list, 0)
                    onShortsStarted()
                }
            }
        }
    }

    /** Legacy path (WebView-based feed styles) -- the Compose UI does not go through here. */
    private fun navigateToSection(targetUrl: String) {
        if (targetUrl == HOME_URL &&
            dev.sparkynox.sparkytube.settings.SettingsPrefs.isNativeHomeFeedEnabled(this)
        ) {
            when (dev.sparkynox.sparkytube.settings.SettingsPrefs.getFeedStyle(this)) {
                dev.sparkynox.sparkytube.settings.SettingsPrefs.FeedStyle.KOTLIN_NATIVE -> showComposeHost()
                dev.sparkynox.sparkytube.settings.SettingsPrefs.FeedStyle.YOUTUBE_SKIN -> showYoutubeSkinFeed()
            }
            return
        }
        hideNativeHomeFeed()
        isYoutubeSkinActive = false

        val alreadyThere = browseMode == BrowseMode.YOUTUBE &&
            webView.url?.trimEnd('/') == targetUrl.trimEnd('/')
        if (alreadyThere) return

        // the mini-player keeps playing across tab switches, only its X stops it
        if (!isMiniPlayerActive) stopNativePlayback()
        browseMode = BrowseMode.YOUTUBE
        webView.loadUrl(targetUrl)
    }

    private val assetLoader by lazy {
        androidx.webkit.WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", androidx.webkit.WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }
    private var isYoutubeSkinActive = false
    private val youtubeSkinJsCache: String? by lazy {
        try {
            assets.open("youtube_skin.js").bufferedReader().use { it.readText() }
        } catch (e: Exception) { null }
    }

    private val homeFeedVm: dev.sparkynox.sparkytube.homefeed.HomeFeedViewModel by viewModels()
    private val nav: dev.sparkynox.sparkytube.ui.NavViewModel by viewModels()
    private var composeHostReady = false

    // LoginActivity returns RESULT_OK once the session (cookie + visitor data) is stored
    private val loginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_OK) homeFeedVm.onLoggedIn()
    }

    /** True when the Compose UI owns navigation (the default "native" feed style). */
    private fun composeNav(): Boolean =
        dev.sparkynox.sparkytube.settings.SettingsPrefs.isNativeHomeFeedEnabled(this) &&
            dev.sparkynox.sparkytube.settings.SettingsPrefs.getFeedStyle(this) ==
            dev.sparkynox.sparkytube.settings.SettingsPrefs.FeedStyle.KOTLIN_NATIVE

    /**
     * Shows the Compose UI (ui/AppHost.kt) over the WebView, which keeps running invisibly: it still
     * holds the cookie jar and the ad blocker, and Crunchyroll mode / YouTube settings still use it.
     * Nothing the user taps in Compose goes through the WebView any more, so the 600ms URL poller is
     * switched off while this is the active UI (see checkCurrentUrlForVideo).
     */
    private fun ensureComposeHost() {
        if (composeHostReady) return
        composeHostReady = true
        lifecycleScope.launch {
            var first = true
            androidx.compose.runtime.snapshotFlow { nav.shortsViewerOpen }.collect { open ->
                if (first) { first = false; return@collect }
                if (open) {
                    binding.topBar.visibility = View.GONE
                    binding.bottomNav.visibility = View.GONE
                } else {
                    restoreBars()
                }
            }
        }
        binding.nativeHomeFeedCompose.setContent {
            dev.sparkynox.sparkytube.ui.SparkyTheme {
                dev.sparkynox.sparkytube.ui.AppHost(
                    nav = nav,
                    home = homeFeedVm,
                    onOpen = { openFeedItem(it) },
                    onDownload = { showFeedDownloadDialog(it) },
                    onLogin = { startWebViewLogin() },
                    onAddAccount = { startAddAccount() },
                    onChannel = { openChannel(it) },
                    onShortsOpened = { onShortsStarted() },
                    onShortsClosed = { ensurePlayerContainerMatchesState() },
                    onSeekTo = { ms -> mediaController?.seekTo(ms.coerceAtLeast(0L)) },
                    onOpenDownloads = {
                        startActivity(Intent(this, dev.sparkynox.sparkytube.download.OfflineLibraryActivity::class.java))
                    },
                )
            }
        }
    }

    private fun showComposeHost() {
        ensureComposeHost()
        if (::webView.isInitialized) {
            // a Short or channel page may still be playing in the WebView, stop it and free its page memory
            if (webView.visibility == View.VISIBLE) {
                webView.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
                if (composeNav() && !loginInProgress) {
                    webView.loadUrl("about:blank")
                }
            }
            webView.visibility = View.INVISIBLE
            webView.onPause()
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, true)
            }
        }
        binding.nativeHomeFeedCompose.visibility = View.VISIBLE
    }

    // Shorts and channel pages are YouTube's own mobile pages (real HTML5 player, subscribe, tabs).
    // Back or any tab goes back to the Compose screens.
    private fun openWebPage(url: String) {
        if (browseMode != BrowseMode.YOUTUBE) return
        cancelWebViewLogin()
        leaveWatch()
        hideNativeHomeFeed()
        webView.loadUrl(url)
    }

    private fun openChannel(channelId: String) {
        if (composeNav() && browseMode == BrowseMode.YOUTUBE) {
            nav.searchVisible = false
            leaveWatch()
            nav.openChannel(channelId)
            showComposeHost()
        } else {
            openWebPage("https://m.youtube.com/channel/$channelId")
        }
    }

    // the Shorts viewer takes over: the normal player pauses and the mini-player stays hidden
    private fun onShortsStarted() {
        userInitiatedPause = true
        mediaController?.pause()
        binding.miniPlayerContainer.animate().cancel()
        binding.miniPlayerContainer.visibility = View.GONE
        playerView.visibility = View.GONE
    }

    private fun openFeedItem(item: dev.sparkynox.sparkytube.homefeed.HomeFeedItem) {
        val videoId = item.videoId
        val playlistId = item.playlistId
        item.post?.let {
            openWebPage("https://m.youtube.com/post/${it.postId}")
            return
        }
        // a LIVE card: race the HLS clients right away
        if (videoId != null && (item.durationText.equals("LIVE", true) || item.viewCountText.contains("watching", true))) {
            dev.sparkynox.sparkytube.extractor.LazyLunoResolver.markLive(videoId)
        }
        // an 18+ card: skip anonymous race clients on the very first tap and start PO token minting right away
        if (videoId != null && item.ageRestricted) {
            dev.sparkynox.sparkytube.history.AgeRestrictedStore.mark(this, videoId)
            dev.sparkynox.sparkytube.extractor.LazyLunoResolver.prewarmAge(this, videoId)
        }
        if (videoId != null && item.isShort) {
            val pool = if (nav.shorts.any { it.videoId == videoId }) nav.shorts else listOf(item)
            nav.openShorts(pool, pool.indexOfFirst { it.videoId == videoId })
            onShortsStarted()
        } else if (videoId != null) {
            if (item.watchedPercent > 0) ytWatchedPercent[videoId] = item.watchedPercent else ytWatchedPercent.remove(videoId)
            openVideo(videoId, item.title, playlistId)
        } else if (playlistId != null) {
            // a playlist card that has no first video of its own: look it up and play it, the watch page lists the whole playlist.
            // (A page pushed from the search screen would open under the search overlay, that is why tapping did nothing.)
            dev.sparkynox.sparkytube.logs.LogRecorder.i("Open", "playlist $playlistId has no first video, looking it up")
            lifecycleScope.launch {
                val r = dev.sparkynox.sparkytube.homefeed.InnerTubeClient.fetchBrowse("VL$playlistId")
                val first = r.items.firstOrNull { it.videoId != null }
                if (first != null) {
                    openVideo(first.videoId!!, first.title.ifBlank { item.title }, playlistId)
                } else {
                    nav.searchVisible = false
                    nav.push(item.title.ifBlank { "Playlist" }, dev.sparkynox.sparkytube.homefeed.FeedState.Source.Browse("VL$playlistId"))
                }
            }
        } else {
            android.widget.Toast.makeText(this, "Couldn't open this item", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    // for the "ready N ms after prepare" log line, to see where start-up time goes
    private var prepareAtMs = 0L
    private var prepareDesc = ""

    // autoplay / Play next while the mini player is showing: the next video plays in the mini player, the watch page stays closed
    private var keepMiniOnce = false

    // true when the video running now was started by autoplay / next, not by a tap
    private var lastOpenAuto = false

    private fun openVideo(videoId: String, title: String, playlistId: String? = null, auto: Boolean = false, back: Boolean = false) {
        lastOpenAuto = auto
        restoreBars()
        val stayMini = auto && isMiniPlayerActive && videoId != lastResolvedVideoId
        // Play next while in picture-in-picture: the video keeps filling the PiP window, the watch page stays closed
        val stayPip = auto && isInPictureInPictureMode
        nav.openWatch(videoId, title, playlistId, auto, back)
        if (stayMini || stayPip) {
            nav.watchVisible = false
            if (stayMini) keepMiniOnce = true
        }
        if (videoId == lastResolvedVideoId && isNativePlaybackActive) {
            // already playing (e.g. from the mini-player), just bring it back up
            if (isMiniPlayerActive) exitMiniPlayerMode()
            return
        }
        lastResolvedVideoId = null
        resolveAndPlayNative(videoId, fallbackTitle = title)
        // the old url-watching flow set this; the compose flow never did, so history, saved positions and downloads saw no video
        lastResolvedVideoId = videoId
    }

    /** Back / tab switch / search while a video is open: collapse it to the mini-player, like the YouTube app. */
    private var minimizing = false

    private fun animateWatchDragTo(target: Float, ms: Long, onEnd: (() -> Unit)? = null) {
        val from = nav.watchDrag
        android.animation.ValueAnimator.ofFloat(from, target).apply {
            duration = ms
            addUpdateListener { nav.watchDrag = it.animatedValue as Float }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { onEnd?.invoke() }
            })
            start()
        }
    }

    // ---- swipe down to the mini player
    // One progress value p drives all of it: 0 = the watch page, 1 = the player sitting in the mini bar. The video follows
    // the finger 1:1 along its real path to the bar (the same transform the release animation continues with), the watch
    // page fades out ahead of it, the bar fades in behind it, and the video's corners round off on the way. At the end the
    // video is exactly where the bar puts it, so handing it over to the bar is not visible.
    private var miniProgress = 0f
    private var miniGeo: FloatArray? = null // dx, dy, scaleX, scaleY of the video at p = 1
    private var miniAnimator: android.animation.ValueAnimator? = null
    private var miniFromSwipe = false
    private var miniVelocity: android.view.VelocityTracker? = null

    private fun prepareMiniGeometry(): Boolean {
        if (miniGeo != null) return true
        val v = playerView
        if (v.width == 0 || v.height == 0 || !isNativePlaybackActive || isMiniPlayerActive) return false
        val d = resources.displayMetrics.density
        v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
        val vl = IntArray(2); v.getLocationOnScreen(vl)
        val rl = IntArray(2); binding.root.getLocationOnScreen(rl)
        // the bar: 10dp side margin, 72dp above the bottom, 64dp tall; the video sits 6dp in, 96x54dp, centred vertically
        val cx = rl[0] + (10 + 6 + 48) * d
        val cy = rl[1] + binding.root.height - 104 * d
        miniGeo = floatArrayOf(cx - (vl[0] + v.width / 2f), cy - (vl[1] + v.height / 2f), 96 * d / v.width, 54 * d / v.height)

        // the bar is put in place behind the video, invisible until the video gets close
        binding.miniPlayerTitle.text = mediaController?.mediaMetadata?.title?.toString()?.takeIf { it.isNotBlank() } ?: nav.watchTitle
        binding.miniPlayerPlayPause.setImageResource(if (mediaController?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play)
        dev.sparkynox.sparkytube.lunokit.blur.GlassBackdrop.load(binding.miniPlayerBackdrop, lastResolvedVideoId)
        val c = binding.miniPlayerContainer
        c.clipToOutline = true
        c.alpha = 0f
        c.translationY = 24 * d
        c.visibility = View.VISIBLE
        // the video is drawn above the bar (which has an elevation of 12dp)
        (v.parent as? View)?.translationZ = 20 * d
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, o: android.graphics.Outline) {
                o.setRoundRect(0, 0, view.width, view.height, 12 * d * miniProgress / maxOf(view.scaleX, 0.05f))
            }
        }
        return true
    }

    private fun applyMiniProgress(p: Float) {
        val g = miniGeo ?: return
        val v = playerView
        miniProgress = p
        v.translationX = g[0] * p
        v.translationY = g[1] * p
        v.scaleX = 1f + (g[2] - 1f) * p
        v.scaleY = 1f + (g[3] - 1f) * p
        v.invalidateOutline()
        nav.watchDrag = p
        val bar = ((p - 0.35f) / 0.65f).coerceIn(0f, 1f)
        binding.miniPlayerContainer.alpha = bar
        binding.miniPlayerContainer.translationY = (1f - bar) * 24 * resources.displayMetrics.density
    }

    private fun settleMini(commit: Boolean) {
        if (miniGeo == null) return
        miniAnimator?.cancel()
        val to = if (commit) 1f else 0f
        miniAnimator = android.animation.ValueAnimator.ofFloat(miniProgress, to).apply {
            duration = if (commit) 230 else 190
            interpolator = android.view.animation.DecelerateInterpolator(if (commit) 1.4f else 1.2f)
            addUpdateListener { applyMiniProgress(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    if (commit) completeMini() else cancelMini()
                }
            })
            start()
        }
    }

    private fun resetMiniTransforms() {
        val v = playerView
        (v.parent as? View)?.translationZ = 0f
        v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
        miniGeo = null
        miniProgress = 0f
        minimizing = false
    }

    // the video is in the bar's spot: hand it to the bar (same place, same size, bar already fully visible)
    // order matters: the video is moved into the bar first, only then are the drag transforms cleared. Clearing them
    // first made it jump back to full size for a frame before the bar took it over (the flicker)
    private fun completeMini() {
        val v = playerView
        val oldParent = v.parent as? View
        miniFromSwipe = true
        leaveWatch()
        miniFromSwipe = false
        oldParent?.translationZ = 0f
        v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f
        miniGeo = null
        miniProgress = 0f
        minimizing = false
    }

    // let go too early: back to the watch page
    private fun cancelMini() {
        val v = playerView
        resetMiniTransforms()
        v.clipToOutline = false
        v.outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        binding.miniPlayerContainer.visibility = View.GONE
        binding.miniPlayerContainer.alpha = 1f
        binding.miniPlayerContainer.translationY = 0f
        nav.watchDrag = 0f
    }

    // The minimize buttons used to call enterMiniPlayerMode() alone: the bar appeared but the watch page stayed open behind it,
    // and the video was moved without any animation. Now they take the same animated path as the swipe.
    private fun minimizePlayer() {
        when {
            isPlayerFullscreen -> toggleFullscreenPlayer()
            nav.watchVisible -> minimizeWithAnimation()
            else -> enterMiniPlayerMode()
        }
    }

    private fun minimizeWithAnimation() {
        if (minimizing) return
        if (!prepareMiniGeometry()) { nav.watchDrag = 0f; leaveWatch(); return }
        minimizing = true
        settleMini(true)
    }

    private fun syncWatchPage() {
        val id = controllerVideoId ?: return
        if (!composeNav() || !isNativePlaybackActive || isResolving) return
        nav.syncWatch(id, mediaController?.mediaMetadata?.title?.toString().orEmpty())
    }

    private fun leaveWatch() {
        if (!nav.watchVisible) return
        restoreBars()
        // watchDrag stays where it is, so the leaving page can't flash back. opening the page resets it
        nav.watchDrag = 1f
        nav.watchVisible = false
        // another video is still extracting while the old one sits paused in the player: that page is being closed
        val extractingOther = isResolving && lastResolvedVideoId != null && lastResolvedVideoId != controllerVideoId
        if (isNativePlaybackActive && !extractingOther) {
            enterMiniPlayerMode()
            if (!isMiniPlayerActive) {
                stopNativePlayback()
                nav.closeWatch()
            }
        } else {
            // still resolving the stream: drop it
            resolveGeneration++
            isResolving = false
            binding.loadingSpinner.visibility = View.GONE
            dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(false)
            dev.sparkynox.sparkytube.player.LoadingNotification.cancel(this)
            if (isNativePlaybackActive) stopNativePlayback()
            nav.closeWatch()
        }
    }

    // ---------- login: through the main WebView, exactly like the old (non-Compose) app
    //
    // A separate login screen kept getting stuck on Google's identifier page, while the main WebView
    // (the one the whole app browses with) signs in fine. So login simply shows that WebView on
    // YouTube's sign-in page, and a watcher waits for the YouTube cookies to appear in the shared
    // CookieManager. auth/Session reads that same jar, so nothing has to be copied around.
    private var loginInProgress = false
    private var loginTicks = 0
    private val loginHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // the signed-out Library page has YouTube's own Sign in button, that link starts a proper Google flow
    private val loginUrl = "https://m.youtube.com/feed/library"
    private val loginFallbackUrl =
        "https://accounts.google.com/ServiceLogin?service=youtube&uilel=3&passive=true&continue=" +
            "https%3A%2F%2Fm.youtube.com%2Ffeed%2Flibrary"
    private val clickSignInJs =
        "(function(){try{var a=document.querySelector('a[href*=\"accounts.google.com\"]');" +
            "if(a){location.href=a.href;return 'go';}return '';}catch(e){return '';}})()"
    private val loginConfigJs =
        "(function(){try{var g=function(k){try{return window.ytcfg.get(k)}catch(e){return null}};" +
            "return JSON.stringify({v:g('VISITOR_DATA')||'',d:g('DATASYNC_ID')||'',c:g('INNERTUBE_CLIENT_VERSION')||'',i:String(g('SESSION_INDEX')||'0')});}" +
            "catch(e){return '';}})()"

    private val loginWatcher = object : Runnable {
        override fun run() {
            if (!loginInProgress) return
            checkLoginDone()
            loginHandler.postDelayed(this, 800)
        }
    }

    private fun startWebViewLogin(url: String = loginUrl) {
        if (browseMode != BrowseMode.YOUTUBE) return
        leaveWatch()
        loginInProgress = true
        loginTicks = 0
        loginNavTries = 0
        hideNativeHomeFeed() // shows the WebView
        // the tabs mean nothing on the Google sign-in page, so the bottom bar steps aside until login is over
        barsController?.show()
        binding.bottomNav.visibility = View.GONE
        webView.loadUrl(url)
        dev.sparkynox.sparkytube.logs.LogRecorder.i("Login", "login started in the main WebView")
        android.widget.Toast.makeText(this, "Sign in to YouTube. You'll come back here automatically.", android.widget.Toast.LENGTH_LONG).show()
        loginHandler.removeCallbacks(loginWatcher)
        loginHandler.postDelayed(loginWatcher, 1000)
    }

    private fun cancelWebViewLogin() {
        val wasLoggingIn = loginInProgress
        loginInProgress = false
        loginHandler.removeCallbacks(loginWatcher)
        if (wasLoggingIn && browseMode == BrowseMode.YOUTUBE) binding.bottomNav.visibility = View.VISIBLE
        dev.sparkynox.sparkytube.auth.AccountStore.cancelAdd()
    }

    // Google's own account chooser: lists the accounts already on this phone, so adding one that
    // Google knows is a single tap, and "Use another account" handles the rest.
    private val accountChooserUrl =
        "https://accounts.google.com/AccountChooser?service=youtube&continue=https%3A%2F%2Fm.youtube.com%2F"

    /** Accounts sheet > Add account: the current account stays as it is, login starts at the chooser. */
    private fun startAddAccount() {
        if (browseMode != BrowseMode.YOUTUBE) return
        dev.sparkynox.sparkytube.auth.AccountStore.beginAdd()
        startWebViewLogin(accountChooserUrl)
    }

    private var loginNavTries = 0

    private fun checkLoginDone() {
        if (!::webView.isInitialized) return
        val cm = android.webkit.CookieManager.getInstance()
        val cookie = cm.getCookie(dev.sparkynox.sparkytube.auth.Session.ORIGIN)
        if (cookie == null || !cookie.contains("SAPISID=")) {
            // still on the signed-out Library page: press its Sign in link for the user
            val u = webView.url.orEmpty()
            if (u.startsWith("https://m.youtube.com/feed/library")) {
                loginNavTries++
                if (loginNavTries == 12) {
                    webView.loadUrl(loginFallbackUrl)
                } else if (loginNavTries < 12) {
                    webView.evaluateJavascript(clickSignInJs, null)
                }
            }
            return
        }
        // wait until Google has sent us back to YouTube so ytcfg (visitor data etc.) exists
        val url = webView.url ?: return

        if (!url.startsWith("https://m.youtube.com") && !url.startsWith("https://www.youtube.com")) return

        loginTicks++
        webView.evaluateJavascript(loginConfigJs) { raw ->
            if (!loginInProgress) return@evaluateJavascript
            val cfg = runCatching {
                org.json.JSONObject(org.json.JSONTokener(raw).nextValue() as String)
            }.getOrNull()
            val visitor = cfg?.optString("v").orEmpty()
            // ytcfg can lag a moment behind the page; after ~6s go on without it (it is optional)
            if (visitor.isEmpty() && loginTicks < 8) return@evaluateJavascript

            // picked the account that was already active: nothing to add
            val newSync = cfg?.optString("d").orEmpty().substringBefore("||")
            val oldSync = dev.sparkynox.sparkytube.auth.AccountStore.previousSync
            if (dev.sparkynox.sparkytube.auth.AccountStore.adding && newSync.isNotEmpty() && newSync == oldSync) {
                cancelWebViewLogin()
                android.widget.Toast.makeText(this, "That account is already active.", android.widget.Toast.LENGTH_SHORT).show()
                showComposeHost()
                return@evaluateJavascript
            }

            cancelWebViewLogin()
            val authIdx = cfg?.optString("i").orEmpty().ifBlank { "0" }
            dev.sparkynox.sparkytube.auth.Session.save(
                cookie = cm.getCookie(dev.sparkynox.sparkytube.auth.Session.ORIGIN) ?: cookie,
                visitor = visitor,
                sync = cfg?.optString("d").orEmpty().substringBefore("||"),
                clientVersion = cfg?.optString("c").orEmpty(),
                authUser = authIdx,
            )
            cm.flush()
            dev.sparkynox.sparkytube.auth.AccountStore.finishAdd()
            dev.sparkynox.sparkytube.logs.LogRecorder.i("Login", "signed in, session saved (visitor data: ${visitor.isNotEmpty()})")
            dev.sparkynox.sparkytube.extractor.PoTokenService.warm(this)
            nav.resetForAccountChange()
            homeFeedVm.onLoggedIn()
            showComposeHost()
        }
    }

    private var multiTouchGuard = false

    /**
     * Three-finger gestures (the system screenshot swipe) used to land on the video card under the
     * fingers and count as a tap. When a third finger goes down the children get a CANCEL and the
     * rest of that gesture is swallowed. Two-finger pinch-zoom on the player is unaffected.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> multiTouchGuard = false
            android.view.MotionEvent.ACTION_POINTER_DOWN -> if (ev.pointerCount >= 3 && !multiTouchGuard) {
                multiTouchGuard = true
                val cancel = android.view.MotionEvent.obtain(ev)
                cancel.action = android.view.MotionEvent.ACTION_CANCEL
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                return true
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> if (multiTouchGuard) {
                multiTouchGuard = false
                return true
            }
        }
        if (multiTouchGuard) return true
        return super.dispatchTouchEvent(ev)
    }

    /**
     * YOUTUBE_SKIN style -- just loads the real Home URL like the normal
     * WebView path always did, but flags isYoutubeSkinActive so
     * onPageFinished injects youtube_skin.css/js alongside the usual
     * injected.css/js. Real YouTube DOM, real data, restyled -- see
     * assets/youtube_skin.css for what actually changes visually.
     */
    private fun showYoutubeSkinFeed() {
        hideNativeHomeFeed()
        isYoutubeSkinActive = true
        browseMode = BrowseMode.YOUTUBE
        if (webView.url?.trimEnd('/') != HOME_URL.trimEnd('/')) {
            webView.loadUrl(HOME_URL)
        } else {
            // already on Home -- page won't re-fire onPageFinished, so inject now
            injectYoutubeSkinAssets()
        }
    }

    private fun injectYoutubeSkinAssets() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(youtubeSkinJsCache ?: return, null)
    }

    private fun hideNativeHomeFeed() {
        binding.nativeHomeFeedCompose.visibility = View.GONE
        val wv = ensureWebView()
        wv.visibility = View.VISIBLE
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }
        wv.onResume()
        wv.resumeTimers()
    }

    /**
     * Only matches regular /watch videos — Shorts (/shorts/...) are
     * deliberately excluded here. ExoPlayer's overlay is built around a
     * single video at a time with a fixed-height player area; Shorts'
     * rapid vertical-swipe-to-next-video UX doesn't fit that model, so
     * Shorts are left to play on YouTube's own in-page player instead of
     * being hijacked into native playback.
     */
    private fun extractVideoId(url: String): String? {
        return try {
            val uri = Uri.parse(url)
            when {
                uri.path?.startsWith("/watch") == true -> uri.getQueryParameter("v")
                // youtu.be/VIDEO_ID shortlinks -- what the official
                // YouTube app's own Share sheet usually hands out, so the
                // share-to-SparkyTube download flow needs this too, not
                // just the m.youtube.com/watch?v= form the in-app WebView
                // always uses.
                uri.host?.endsWith("youtu.be") == true ->
                    uri.pathSegments?.firstOrNull()?.takeIf { it.length == 11 }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    // --- JsBridge.VideoStateListener -------------------------------------------------
    // SECONDARY/backup trigger — URL polling (checkCurrentUrlForVideo) is primary.

    override fun onVideoState(
        streamUrl: String,
        title: String,
        isPaused: Boolean,
        adShowing: Boolean,
        currentTime: Double,
        duration: Double
    ) {
        if (adShowing || !::webView.isInitialized) return

        val currentUrl = webView.url ?: return
        val videoId = extractVideoId(currentUrl) ?: return

        if (videoId == lastResolvedVideoId && (isNativePlaybackActive || isResolving)) return
        lastResolvedVideoId = videoId
        fetchSponsorSegmentsForCurrentVideo(videoId)

        resolveAndPlayNative(videoId, title)
    }

    override fun onFeedVideoTapped(videoId: String) {
        runOnUiThread {
            browseMode = BrowseMode.YOUTUBE
            ensureWebView().loadUrl("https://m.youtube.com/watch?v=$videoId")
            lastResolvedVideoId = null
            resolveAndPlayNative(videoId, fallbackTitle = "")
        }
    }

    override fun onFeedPlaylistTapped(playlistId: String) {
        runOnUiThread {
            browseMode = BrowseMode.YOUTUBE
            ensureWebView().loadUrl("https://m.youtube.com/playlist?list=$playlistId")
        }
    }

    override fun onFeedNearBottom() {
        // Legacy CUSTOM_HTML feed removed; Compose HomeFeed handles pagination directly.
    }

    /**
     * Master resolve function — runs Kotlin plugin extractors first, then
     * Developer Options LazyAria overrides (if enabled), then the active
     * ExtractorMethod (LazyLuno -> LazyAria -> NewPipe by default).
     */
    private suspend fun resolveStream(videoId: String): StreamExtractor.ResolvedStream? {
        val hooks = dev.sparkynox.sparkytube.plugins.api.PluginHooks
        val method = dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this)

        // Native Kotlin plugins can register highest-priority extractors or replace built-in ones.
        hooks.resolveCustom(this@MainActivity, videoId)?.let { custom ->
            hooks.transformResolved(videoId, custom)?.let { return it }
        }

        if (hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_LAZYARIA)) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                dev.sparkynox.sparkytube.extractor.LazyAria.resolve(this@MainActivity, videoId)
            }?.let { res -> hooks.transformResolved(videoId, res)?.let { return it } }
        }
        if (hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_LAZYARIA_BACKUP)) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                dev.sparkynox.sparkytube.extractor.LazyAria.resolveBackup(this@MainActivity, videoId)
            }?.let { res -> hooks.transformResolved(videoId, res)?.let { return it } }
        }

        val found = try {
          when (method) {
            dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.NEWPIPE ->
                if (hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)) StreamExtractor.resolvePlayableUrl(videoId) else null
            dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.LAZYLUNO -> {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    dev.sparkynox.sparkytube.extractor.LazyLunoResolver.resolveWithFallback(this@MainActivity, videoId)
                }
            }
            dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.INNERTUBEX -> {
                // InnerTubeX first, the normal NewPipe chain takes over if it comes back empty
                val hit = StreamExtractor.cached(videoId)
                if (hit != null) {
                    hit
                } else {
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val viaItx = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.init(this@MainActivity)
                        dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.resolve(videoId)
                    }
                    val ms = android.os.SystemClock.elapsedRealtime() - t0
                    if (viaItx != null) {
                        StreamExtractor.cacheResolved(videoId, viaItx)
                        dev.sparkynox.sparkytube.logs.LogRecorder.i("Resolve", "InnerTubeX ok in $ms ms ($videoId)")
                        viaItx
                    } else if (hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)) {
                        val viaPipe = StreamExtractor.resolvePlayableUrl(videoId)
                        dev.sparkynox.sparkytube.logs.LogRecorder.i(
                            "Resolve", "InnerTubeX failed after $ms ms, NewPipe fallback got=${viaPipe != null} ($videoId)"
                        )
                        viaPipe
                    } else null
                }
            }
            dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.AUTO ->
                tryFastResolve(videoId) ?: if (hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)) StreamExtractor.resolvePlayableUrl(videoId) else null
        }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            dev.sparkynox.sparkytube.logs.LogRecorder.w("Resolve", "extractors threw ${e.javaClass.simpleName} ($videoId)")
            null
        }
        // LAZYLUNO mode already ran LazyLuno -> LazyAria -> NewPipe inside resolveWithFallback()
        if (found != null) return hooks.transformResolved(videoId, found)
        if (method == dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.LAZYLUNO) return null
        if (!hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_LAZYARIA)) return null
        // nothing on the phone worked for other modes: ask our servers
        val fallback = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            dev.sparkynox.sparkytube.extractor.LazyAria.fallback(videoId)
        }
        return hooks.transformResolved(videoId, fallback)
    }

    private suspend fun tryFastResolve(videoId: String): StreamExtractor.ResolvedStream? =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            if (!::webView.isInitialized) {
                if (continuation.isActive) continuation.resume(null) { _, _, _ -> }
                return@suspendCancellableCoroutine
            }
            webView.evaluateJavascript(
                "(function(){return window.__sparkyGetFastStreamData ? " +
                    "window.__sparkyGetFastStreamData(${org.json.JSONObject.quote(videoId)}) : null;})();"
            ) { rawResult ->
                val resolved = try {
                    val unwrapped = org.json.JSONTokener(rawResult ?: "null").nextValue() as? String
                    unwrapped?.let { StreamExtractor.parseFastStreamData(it) }
                        ?.also { StreamExtractor.cacheResolved(videoId, it) }
                } catch (e: Exception) {
                    null
                }
                if (continuation.isActive) continuation.resume(resolved) { _, _, _ -> }
            }
        }

    private fun resolveAndPlayNative(videoId: String, fallbackTitle: String) {
        // A tap on any video (from the feed, search, etc.) while the
        // mini-player is showing a DIFFERENT video should behave like the
        // real YouTube app: pull the player back to full view for the new
        // video rather than leaving the old mini-player box sitting there
        // while a second resolve happens underneath it.
        if (isMiniPlayerActive && videoId != lastResolvedVideoId && !keepMiniOnce) {
            exitMiniPlayerMode()
            if (composeNav() && !nav.shortsViewerOpen && nav.watchId != null) {
                nav.watchVisible = true
            }
        }
        keepMiniOnce = false

        // a different video is opening: stop and clear the old one completely so it can never replay
        // underneath the new video's title/description if extraction fails or stalls
        if (videoId != controllerVideoId) {
            pendingUpgrade = null
            waitingStableForVideoId = null
            dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
            mediaController?.let { c ->
                if (c.currentMediaItem != null) {
                    controllerVideoId?.let { id ->
                        if (c.duration > 0) dev.sparkynox.sparkytube.history.WatchHistoryStore.savePosition(this, id, c.currentPosition, c.duration)
                    }
                    c.stop()
                    c.clearMediaItems()
                }
            }
            controllerVideoId = null
            isNativePlaybackActive = false
            nav.playerReady = false
            playerView.visibility = View.GONE
        }
        // opened through the watch page (nav knows this video): closing that page cancels the extraction
        val viaNav = nav.watchId == videoId

        // every way of starting a video ends up here, so this is the one place that fetches the
        // SponsorBlock segments (they used to be fetched only from the old WebView bridge path,
        // which feed taps, autoplay and the Compose screens never go through)
        if (sponsorSegmentsFetchedForVideoId != videoId) fetchSponsorSegmentsForCurrentVideo(videoId)

        isResolving = true
        activeResolveVideoId = videoId
        val isAdvancing = advancePendingAt > 0L && android.os.SystemClock.elapsedRealtime() - advancePendingAt < 20_000L
        dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(true)
        dev.sparkynox.sparkytube.player.LoadingNotification.show(this, fallbackTitle, videoId = videoId, isNext = isAdvancing)
        binding.loadingSpinner.visibility = if (composeNav()) View.GONE else View.VISIBLE
        // Snapshot the generation for THIS call -- if resolveGeneration
        // has moved on by the time the async resolve below finishes
        // (meaning a newer resolveAndPlayNative call started since), this
        // call's result is stale and gets discarded.
        val myGeneration = ++resolveGeneration
        val resumeOverride = if (resumeForId == videoId) resumeAtMs else -1L
        resumeAtMs = -1L
        resumeForId = null
        // Music mode is a global toggle now (see toggleMusicMode) -- it
        // stays whatever the user last set it to, applying to every new
        // video, instead of resetting to off each time a video loads.
        isMusicModeActive = dev.sparkynox.sparkytube.settings.SettingsPrefs.isMusicModeActive(this)
        currentPlaybackSpeed = 1f
        userInitiatedPause = false
        playerView.findViewById<android.widget.TextView>(R.id.exo_speed_btn)?.text = formatSpeedLabel(1f)
        lifecycleScope.launch {
            val resolved = resolveStream(videoId)
            // a stale result must not touch the state of the newer call that is running
            if (myGeneration == resolveGeneration) {
                isResolving = false
                activeResolveVideoId = null
                binding.loadingSpinner.visibility = View.GONE
            }

            if (myGeneration == resolveGeneration && viaNav && nav.watchId != videoId) {
                // closed while it was extracting: close means close, nothing starts on screen afterwards
                dev.sparkynox.sparkytube.logs.LogRecorder.d("Player", "closed during extraction, dropping $videoId")
                if (!isNativePlaybackActive) {
                    dev.sparkynox.sparkytube.player.PlaybackService.stopSession()
                    dev.sparkynox.sparkytube.player.LoadingNotification.cancel(this@MainActivity)
                } else {
                    dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(false)
                }
                return@launch
            }

            if (myGeneration != resolveGeneration) {
                // A newer video started loading while this one was still
                // resolving -- drop this result on the floor, the newer
                // call's own coroutine will (or already did) handle
                // playback. Don't touch isNativePlaybackActive/player
                // state here, that belongs to whichever call is current.
                return@launch
            }

            if (resolved == null) {
                dev.sparkynox.sparkytube.player.PlaybackService.setResolvingNext(false)
                mediaController?.let { c ->
                    if (c.currentMediaItem != null) {
                        c.stop()
                        c.clearMediaItems()
                    }
                }
                controllerVideoId = null
                isNativePlaybackActive = false
                nav.playerReady = false
                playerView.visibility = View.GONE
                if (isMiniPlayerActive) exitMiniPlayerMode(animate = false)
                // Keep foreground notification pinned so slow networks / failed resolves don't kill Music Mode in the background.
                if (isMusicModeActive || isAdvancing || !networkUp()) {
                    dev.sparkynox.sparkytube.player.PlaybackService.setKeepAlive(true)
                    dev.sparkynox.sparkytube.player.LoadingNotification.show(
                        this@MainActivity,
                        fallbackTitle.ifBlank { "SparkyTube" },
                        videoId = videoId,
                        statusOverride = if (!networkUp()) "Connection lost · Waiting…" else "Couldn't load · Tap to retry",
                    )
                } else {
                    dev.sparkynox.sparkytube.player.LoadingNotification.cancel(this@MainActivity)
                }
                // Extraction failed. YouTube's own player is permanently
                // blocked from loading real stream data (googlevideo.com is
                // always blocked in AdBlockEngine), so there's no silent
                // fallback here — show the user what happened instead of a
                // broken black video area.
                // age-restricted and every native client came back empty: the signed in WebView can still play it on
                // YouTube's own page (googlevideo is let through there), so open that instead of an error
                if (dev.sparkynox.sparkytube.history.AgeRestrictedStore.has(this@MainActivity, videoId) &&
                    dev.sparkynox.sparkytube.auth.Session.loggedIn
                ) {
                    playInYouTubePage(videoId)
                    return@launch
                }
                retryVideoId = videoId
                showPlaybackErrorDialog()
                return@launch
            }

            isLiveStream = resolved.isLive && resolved.isHls
            nav.watchLive = isLiveStream
            if (resolved.isLive && !resolved.isHls) {
                // Live broadcasts without an HLS manifest skip native ExoPlayer entirely and stay on
                // YouTube's own WebView player, unmuted, with sound — the
                // muted-background-WebView + visible-ExoPlayer swap that
                // regular videos use doesn't fit a live stream (no fixed
                // duration/quality list to hand ExoPlayer, and reconnecting
                // ExoPlayer to a moving live edge on every resolve would be
                // far more fragile than just letting YouTube's own live
                // player, which is built for and tested against exactly
                // this, keep handling it).
                stopNativePlayback()
                topQuality = false
                topAudio = false
                currentQualities = emptyList()
                currentDownloadAudios = emptyList()
                currentAudioTracks = emptyList()
                return@launch
            }

            userPickedQuality = false
            qualityAuto.reset()
            pendingUpgrade = null
            bgDownloadExtractJob?.cancel()
            bgDownloadExtractJob = null
            currentFromLazyAria = resolved.fromLazyAria
            downloadForVideoId = null
            downloadQualitiesOverride = emptyList()
            downloadAudiosOverride = emptyList()
            downloadOpenWhenReady = false
            currentDurationMs = resolved.durationSeconds * 1000L
            currentQualities = resolved.availableQualities
            dev.sparkynox.sparkytube.telemetry.Telemetry.video(this@MainActivity, resolved.title, resolved.durationSeconds)
            currentDownloadAudios = resolved.downloadAudios
            val isDataSaverOn = dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this@MainActivity)
            // Smart Auto & Data Saver: pick a quality the current (or cold-start safe) speed can carry
            // instead of starting blindly at 1080p when lower resolutions (480/360/240/144p) are available.
            val chosenQuality = if (!resolved.isHls) {
                dev.sparkynox.sparkytube.extractor.StreamExtractor.pickSmartQuality(
                    resolved.availableQualities,
                    isDataSaverOn,
                )
            } else null

            currentQualityLabel = chosenQuality?.label
                ?: resolved.defaultQualityLabel ?: resolved.availableQualities.firstOrNull()?.label ?: ""
            topQuality = currentQualities.size > 1

            val preferOrig = dev.sparkynox.sparkytube.settings.SettingsPrefs.isPreferOriginalAudioEnabled(this@MainActivity)
            currentAudioTracks = resolved.availableAudioTracks
            currentAudioTrackLabel = (if (preferOrig) currentAudioTracks.firstOrNull { it.isOriginal }
                else currentAudioTracks.firstOrNull { !it.isOriginal })?.label
                ?: currentAudioTracks.firstOrNull()?.label ?: ""
            topAudio = currentAudioTracks.size > 1
            currentPlaybackSpeed = dev.sparkynox.sparkytube.settings.SettingsPrefs.getDefaultSpeed(this@MainActivity)
            mediaController?.setPlaybackSpeed(currentPlaybackSpeed)

            // web <video> stays muted and keeps playing so youtube counts a real
            // watch for history, it only stops by itself when it ends (see injected.js)
            if (::webView.isInitialized && (!composeNav() || webView.visibility == View.VISIBLE)) {
                webView.evaluateJavascript(
                    "(function(){var v=document.querySelector('video'); if(v){v.muted=true; if(v.paused){v.play().catch(function(){});}} document.body.classList.add('sparkytube-native-active');})();",
                    null
                )
            }

            // a saved spot too close to the end would just end the video again a second after it starts
            val durMs = resolved.durationSeconds * 1000
            // youtube's own red line (watched on normal yt / another device) counts too, the later spot wins
            val ytPct = ytWatchedPercent.remove(videoId) ?: 0
            val ytPos = if (durMs > 0 && ytPct in 2..94) durMs * ytPct / 100 else 0L
            val localPos = dev.sparkynox.sparkytube.history.WatchHistoryStore.getPosition(this@MainActivity, videoId) ?: 0L
            val savedPosition = if (isLiveStream) 0L
                else if (resumeOverride > 0L) resumeOverride
                else maxOf(localPos, ytPos).takeIf { durMs <= 0 || it < durMs - 15_000 } ?: 0L
            val musicAudio = if (isMusicModeActive && !resolved.isHls && !isLiveStream) {
                musicOnlyAudioUrl(
                    fallbackAudioUrl = chosenQuality?.audioUrl ?: resolved.defaultAudioUrl,
                    qualities = currentQualities,
                    audioTracks = currentAudioTracks,
                    preferredAudioLabel = currentAudioTrackLabel,
                    downloadAudios = currentDownloadAudios,
                )
            } else null
            val playStreamUrl = musicAudio ?: chosenQuality?.url ?: resolved.url
            val playAudioUrl = if (musicAudio != null) null else (chosenQuality?.audioUrl ?: resolved.defaultAudioUrl)
            val streamKind = when {
                resolved.isHls -> "HLS Live"
                musicAudio != null -> "Audio-only (Music)"
                playAudioUrl != null -> "Adaptive (video+audio)"
                else -> "Progressive (muxed)"
            }
            val extractorLabel = dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this@MainActivity).name
            nav.watchSourceLabel = listOf(extractorLabel, StreamExtractor.formatQualityLabel(currentQualityLabel), streamKind)
                .filter { it.isNotBlank() }.joinToString(" • ")
            playOnController(
                streamUrl = playStreamUrl,
                title = resolved.title.ifBlank { fallbackTitle },
                isHls = resolved.isHls,
                startPositionMs = savedPosition,
                audioUrl = playAudioUrl,
                videoId = videoId,
                audioOnly = musicAudio != null,
            )
            if (savedPosition >= 3_000L && resumeOverride <= 0L) {
                val totalSec = savedPosition / 1000
                val stamp = if (totalSec >= 3600) {
                    "%d:%02d:%02d".format(totalSec / 3600, (totalSec % 3600) / 60, totalSec % 60)
                } else {
                    "%d:%02d".format(totalSec / 60, totalSec % 60)
                }
                android.widget.Toast.makeText(this@MainActivity, "Resumed from $stamp", android.widget.Toast.LENGTH_SHORT).show()
            }
            applyChapters(resolved.description, resolved.durationSeconds * 1000)
            isNativePlaybackActive = true
            if (pendingRestoreMini) {
                pendingRestoreMini = false
                if (!isMiniPlayerActive) enterMiniPlayerMode()
            }
            nav.saveLastSession(savedPosition, durMs, isMusicModeActive, isMiniPlayerActive)
            ensurePlayerContainerMatchesState()
            playerView.visibility = View.VISIBLE
            if (resolved.fromLazyAria && !resolved.isLive) {
                startBackgroundNewPipeForDownload(videoId, openWhenDone = false)
            }
            // Defer background ladder/NewPipe upgrades until the first frame renders (or 4s fallback)
            // and wait for a stable network before extracting extra qualities on slow links.
            if (resolved.partial) {
                val upgradePair = videoId to resolved
                pendingUpgrade = upgradePair
                if (dev.sparkynox.sparkytube.extractor.LazyLunoResolver.isSlowNetwork(this@MainActivity)) {
                    dev.sparkynox.sparkytube.logs.LogRecorder.i(
                        "LazyLuno", "slow network: staying on single ${resolved.defaultQualityLabel}, waiting for stable network to fetch other qualities",
                    )
                    waitForStableNetworkAndUpgrade(videoId, resolved, attempt = 0)
                } else {
                    pollHandler.postDelayed({
                        if (pendingUpgrade === upgradePair && lastResolvedVideoId == videoId && isNativePlaybackActive) {
                            pendingUpgrade = null
                            startQualityUpgrade(videoId, resolved)
                        }
                    }, 4_000L)
                }
            }
            prefetchedForVideoId = null
            emitPluginEvent(
                "videostart",
                org.json.JSONObject().put("videoId", lastResolvedVideoId ?: "").put("title", resolved.title).toString()
            )
            applyMusicModeVisual()
            // a new video starts with the controls shown (they may have auto-hidden on the last one)
            dev.sparkynox.sparkytube.ui.PlayerControlsVisibility.poke()
        }
    }

    private var waitingStableForVideoId: String? = null

    private fun waitForStableNetworkAndUpgrade(
        videoId: String,
        first: StreamExtractor.ResolvedStream,
        attempt: Int,
        isContinuation: Boolean = false,
    ) {
        if (!isContinuation) {
            if (waitingStableForVideoId == videoId) return
            waitingStableForVideoId = videoId
        }
        if (attempt >= 24) {
            if (waitingStableForVideoId == videoId) waitingStableForVideoId = null
            return // stop polling after ~2 minutes
        }
        pollHandler.postDelayed({
            if (lastResolvedVideoId != videoId || !isNativePlaybackActive || waitingStableForVideoId != videoId) {
                if (waitingStableForVideoId == videoId) waitingStableForVideoId = null
                return@postDelayed
            }
            if (pendingUpgrade?.first != videoId && currentQualities.size > 1) {
                waitingStableForVideoId = null
                return@postDelayed
            }
            val c = mediaController
            val bufferedAhead = c?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L
            val stableNow = !dev.sparkynox.sparkytube.extractor.LazyLunoResolver.isSlowNetwork(this) &&
                c != null && c.playbackState == Player.STATE_READY && bufferedAhead >= 5_000L
            if (stableNow) {
                waitingStableForVideoId = null
                pendingUpgrade = null
                dev.sparkynox.sparkytube.logs.LogRecorder.i("LazyLuno", "network stabilized (buffer=${bufferedAhead}ms), extracting full quality list")
                startQualityUpgrade(videoId, first, force = true)
            } else {
                waitForStableNetworkAndUpgrade(videoId, first, attempt + 1, isContinuation = true)
            }
        }, 5_000L)
    }

    // LazyLuno gave a quick first answer (usually only 360p or 144p on slow net). Once network is stable,
    // ask direct clients (and NewPipe only if still <1080p) for the rest of the quality ladder.
    private fun startQualityUpgrade(videoId: String, first: StreamExtractor.ResolvedStream, force: Boolean = false) {
        if (!force && dev.sparkynox.sparkytube.extractor.LazyLunoResolver.isSlowNetwork(this)) {
            pendingUpgrade = videoId to first
            waitForStableNetworkAndUpgrade(videoId, first, attempt = 0)
            return
        }
        if (waitingStableForVideoId == videoId) waitingStableForVideoId = null
        val startLabel = currentQualityLabel
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val t0 = android.os.SystemClock.elapsedRealtime()
            var best = first.availableQualities.maxOfOrNull { it.resolutionValue } ?: 0
            val direct = dev.sparkynox.sparkytube.extractor.LazyLunoResolver.upgrade(this@MainActivity, videoId, first)
            if (direct != null) {
                best = direct.availableQualities.maxOfOrNull { it.resolutionValue } ?: best
                applyQualityUpgrade(videoId, first, direct, startLabel)
            }
            if (best < 1080 && (force || !dev.sparkynox.sparkytube.extractor.LazyLunoResolver.isSlowNetwork(this@MainActivity))) {
                val np = StreamExtractor.resolveFresh(videoId)
                val npBest = np?.availableQualities?.maxOfOrNull { it.resolutionValue } ?: 0
                dev.sparkynox.sparkytube.logs.LogRecorder.i(
                    "LazyLuno", "NewPipe upgrade in ${android.os.SystemClock.elapsedRealtime() - t0} ms: ${best}p -> ${npBest}p"
                )
                if (np != null && npBest > best) applyQualityUpgrade(videoId, first, np, startLabel)
            }
        }
    }

    private suspend fun applyQualityUpgrade(
        videoId: String, first: StreamExtractor.ResolvedStream, upgraded: StreamExtractor.ResolvedStream, startLabel: String?,
    ) {
        StreamExtractor.cacheResolved(videoId, upgraded)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            if (lastResolvedVideoId != videoId || !isNativePlaybackActive) return@withContext
            currentQualities = upgraded.availableQualities
            topQuality = currentQualities.size > 1
            if (upgraded.downloadAudios.isNotEmpty()) currentDownloadAudios = upgraded.downloadAudios
            // If Auto started on a higher quality and is still buffering when the upgrade reveals lower
            // options that fit the current target, switch down right away instead of staying stuck at 0:00.
            if (!userPickedQuality && !isLiveStream && !isAudioOnlyStream) {
                val c = mediaController
                val curIdx = currentQualities.indexOfFirst { it.label == currentQualityLabel }
                val curRes = if (curIdx >= 0) currentQualities[curIdx].resolutionValue else {
                    first.availableQualities.firstOrNull { it.label == currentQualityLabel }?.resolutionValue ?: 0
                }
                val smartTarget = dev.sparkynox.sparkytube.extractor.StreamExtractor.preferredQualityTarget()
                if (c != null && c.playbackState == Player.STATE_BUFFERING && curRes > smartTarget) {
                    val lower = currentQualities
                        .filter { it.resolutionValue in 1..smartTarget && it.resolutionValue < curRes }
                        .maxWithOrNull(compareBy<StreamExtractor.QualityOption> { it.resolutionValue }.thenBy { it.audioUrl == null })
                    if (lower != null) {
                        val lowerIdx = currentQualities.indexOf(lower)
                        if (lowerIdx >= 0) {
                            qualityAuto.noteUpgradeDowngrade()
                            dev.sparkynox.sparkytube.logs.LogRecorder.i(
                                "SmartAuto", "upgrade revealed lower ${lower.label} while buffering on ${curRes}p, switching",
                            )
                            applyQuality(lowerIdx, fromSmartAuto = true)
                        }
                    }
                }
            }
        }
    }

    private fun showPlaybackErrorDialog() {
        if (isFinishing || isDestroyed) return

        // no connection: say so, offer to try again, and carry on by itself when the connection is back
        if (!networkUp()) {
            waitForNetwork()
            AlertDialog.Builder(this)
                .setTitle("Connection lost")
                .setMessage("There's no internet right now. SparkyTube will carry on when it's back, or try again yourself.")
                .setPositiveButton("Try again") { _, _ -> retryCurrentVideo() }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        // If InnerTubeX is the explicitly-selected Extractor Method, show its actual
        // error instead of the generic message
        val method = dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this)
        if (method == dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.LAZYLUNO) {
            AlertDialog.Builder(this)
                .setTitle("Couldn't play this video")
                .setMessage(
                    dev.sparkynox.sparkytube.extractor.LazyLunoResolver.lastErrorMessage
                        ?: "Tried LazyLuno, LazyAria backups, and NewPipe, but none could load this video."
                )
                .setPositiveButton("Try again") { _, _ -> retryCurrentVideo() }
                .setNegativeButton("Close", null)
                .setNeutralButton("Check Logs") { _, _ ->
                    startActivity(Intent(this, dev.sparkynox.sparkytube.logs.LogsActivity::class.java))
                }
                .show()
            return
        }
        if (method == dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.INNERTUBEX) {
            val error = dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.lastErrorMessage
            AlertDialog.Builder(this)
                .setTitle("InnerTubeX couldn't play this video")
                .setMessage(error ?: "InnerTubeX failed with no specific error message.")
                .setPositiveButton("OK", null)
                .setNeutralButton("Check Logs") { _, _ ->
                    startActivity(Intent(this, dev.sparkynox.sparkytube.logs.LogsActivity::class.java))
                }
                .show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Couldn't play this video")
            .setMessage(
                "SparkyTube wasn't able to load a playable stream for this video. " +
                "This can happen with age-restricted, region-locked, or otherwise " +
                "unusual videos.\n\nIf this keeps happening, please open a GitHub issue."
            )
            .setPositiveButton("OK", null)
            .setNeutralButton("GitHub Issues") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_ISSUES_URL)))
            }
            .show()
    }

    private fun stopNativePlayback() {
        innerHistory.stop()
        isLiveStream = false
        nav.watchLive = false
        pendingUpgrade = null
        pendingSeekMs = 0L
        pendingSeekForId = null
        pendingRestoreMini = false
        playSeq++
        qualityAuto.reset()
        currentDurationMs = 0L
        userPickedQuality = false
        miniAnimator?.cancel()
        miniAnimator = null
        resetMiniTransforms()
        playerView.animate().cancel()
        binding.miniPlayerContainer.animate().cancel()
        if (isMiniPlayerActive || binding.miniPlayerContainer.visibility != View.GONE) {
            exitMiniPlayerMode(animate = false)
            binding.miniPlayerContainer.visibility = View.GONE
            binding.miniPlayerContainer.alpha = 1f
            binding.miniPlayerContainer.translationY = 0f
        }
        if (!isNativePlaybackActive) return
        // final save before the controller gets torn down, so leaving a
        // video mid-way always keeps the latest position, not just the
        // last 5s-throttled tick
        mediaController?.let { c ->
            controllerVideoId?.let { id ->
                val bestPos = bestPosition()
                if (c.duration > 0 && bestPos >= 3_000L) {
                    dev.sparkynox.sparkytube.history.WatchHistoryStore.savePosition(this, id, bestPos, c.duration)
                }
            }
        }
        dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
        dev.sparkynox.sparkytube.player.PlaybackService.stopSession()
        dev.sparkynox.sparkytube.player.LoadingNotification.cancel(this)
        musicRevealFallbackRunnable?.let { pollHandler.removeCallbacks(it) }
        musicRevealFallbackRunnable = null
        pendingPlay = null
        prefetchedForVideoId = null
        mediaController?.stop()
        mediaController?.clearMediaItems()
        playerView.visibility = View.GONE
        binding.musicModeThumbnail.visibility = View.GONE
        binding.musicLyricsCompose.visibility = View.GONE
        lyricsUi.active = false
        topQuality = false
        topAudio = false
        isAudioOnlyStream = false
        isNativePlaybackActive = false
        lastResolvedVideoId = null
        bgDownloadExtractJob?.cancel()
        bgDownloadExtractJob = null
        currentFromLazyAria = false
        downloadForVideoId = null
        downloadQualitiesOverride = emptyList()
        downloadAudiosOverride = emptyList()
        downloadOpenWhenReady = false
        currentQualities = emptyList()
        currentDownloadAudios = emptyList()
        currentAudioTracks = emptyList()
        currentChapters = emptyList()
        playerView.findViewById<android.widget.TextView>(R.id.exo_chapter_label)?.visibility = View.GONE
        if (::webView.isInitialized) {
            webView.evaluateJavascript(
                "(function(){document.body.classList.remove('sparkytube-native-active'); var v=document.querySelector('video'); if(v){v.muted=false;}})();",
                null
            )
        }
    }

    /**
     * PRIMARY trigger: called every 600ms regardless of what YouTube's page
     * JS is doing. Reads webView.url directly.
     */
    /**
     * Pre-caching: once native ExoPlayer is within the last ~20s of the
     * current video, predict which video autoplay would jump to next and
     * start resolving it in the background. This is what eliminates the
     * 1-3s "current video keeps playing while the next one loads" stall —
     * by the time the video actually ends, StreamExtractor already has the
     * next video's stream URL cached, so playOnController fires instantly.
     *
     * Deliberately reads mediaController's own position, not the WebView
     * <video>'s currentTime/duration — that element is paused/muted once
     * native playback takes over, so its time stops progressing and would
     * never trigger this.
     */
    /**
     * Fetches SponsorBlock segments once per video (called from
     * resolveAndPlayNative right after lastResolvedVideoId is set) rather
     * than on every poll tick -- a single network call per video is
     * plenty, segments don't change mid-playback.
     */
    private fun fetchSponsorSegmentsForCurrentVideo(videoId: String) {
        sponsorSegments = emptyList()
        dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.shown = emptyList()
        lastSkippedSegmentEnd = -1.0
        sponsorSegmentsFetchedForVideoId = videoId

        if (!dev.sparkynox.sparkytube.settings.SettingsPrefs.isSponsorBlockEnabled(this)) return

        val categories = dev.sparkynox.sparkytube.settings.SettingsPrefs.getSponsorBlockCategories(this)
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val segments = dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.fetchSegments(videoId, categories)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                // Guard against a slower fetch landing after the user's
                // already moved to a different video.
                if (sponsorSegmentsFetchedForVideoId == videoId) {
                    sponsorSegments = segments
                    dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.shown = segments
                }
            }
        }
    }

    /**
     * Checks the player's current position against fetched segments and
     * seeks past any segment the playhead is currently inside. Only
     * skips forward (never re-skips a segment the user manually
     * rewound back into on purpose -- lastSkippedSegmentEnd tracks the
     * most recent skip so scrubbing backward into an already-skipped
     * segment doesn't immediately yank forward again).
     */
    private fun maybeSkipSponsorSegment() {
        if (sponsorSegments.isEmpty()) return
        val controller = mediaController ?: return
        if (!controller.isPlaying) return

        val positionSeconds = controller.currentPosition / 1000.0
        val segment = sponsorSegments.firstOrNull { positionSeconds >= it.startSeconds && positionSeconds < it.endSeconds } ?: return

        if (segment.endSeconds <= lastSkippedSegmentEnd) return // already skipped this one

        controller.seekTo((segment.endSeconds * 1000).toLong())
        lastSkippedSegmentEnd = segment.endSeconds
        val savedMs = ((segment.endSeconds - positionSeconds).coerceAtLeast(0.0) * 1000.0).toLong()
        dev.sparkynox.sparkytube.lunokit.stats.StatsStore.addSponsorSkip(this, savedMs)
        maybeHaptic()
        android.widget.Toast.makeText(this, "Skipped ${segment.category.label}", android.widget.Toast.LENGTH_SHORT).show()
    }

    // warm the cache for the next video with InnerTubeX when that's the selected method,
    // the NewPipe prefetch wouldn't be used by resolveStream in that mode
    private fun prefetchViaInnerTubeX(videoId: String) {
        if (StreamExtractor.cached(videoId) != null) return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.init(this@MainActivity)
            dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.resolve(videoId)?.let {
                StreamExtractor.cacheResolved(videoId, it)
                dev.sparkynox.sparkytube.net.NetCache.prefetch(it)
            }
        }
    }

    private fun maybePrefetchNextVideo() {
        if (!isNativePlaybackActive) return
        val controller = mediaController ?: return
        val duration = controller.duration
        val position = controller.currentPosition
        if (duration <= 0) return

        val remaining = duration - position
        val bps = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
        val slowNet = bps in 1..200_000L
        if (controller.playbackState != androidx.media3.common.Player.STATE_READY) return
        // Avoid stealing bandwidth from the active video on slow links until it has a healthy cushion ahead
        if (slowNet && remaining > 30_000 && controller.bufferedPosition - position < 15_000) return
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this)) return
        // Only prefetch once the current video is nearly finished so browsing videos doesn't burn MBs.
        if (remaining > 25_000) return

        if (composeNav() && browseMode == BrowseMode.YOUTUBE) {
            val nextId = nav.nextVideo()?.videoId
            if (nextId != null && nextId != prefetchedForVideoId) {
                prefetchedForVideoId = nextId
                if (dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this) ==
                    dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.INNERTUBEX
                ) {
                    prefetchViaInnerTubeX(nextId)
                } else {
                    StreamExtractor.prefetch(nextId, lifecycleScope)
                }
            }
            return
        }
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            "(function(){return window.__sparkyPredictNextVideoId ? window.__sparkyPredictNextVideoId() : null;})();"
        ) { rawResult ->
            // evaluateJavascript returns a JSON-quoted string like "\"abc123\"" or "null"
            val predictedId = rawResult?.trim('"')?.takeIf { it.isNotBlank() && it != "null" }
            if (predictedId != null && predictedId != prefetchedForVideoId) {
                prefetchedForVideoId = predictedId
                if (dev.sparkynox.sparkytube.settings.SettingsPrefs.getExtractorMethod(this) ==
                    dev.sparkynox.sparkytube.settings.SettingsPrefs.ExtractorMethod.INNERTUBEX
                ) {
                    prefetchViaInnerTubeX(predictedId)
                } else {
                    StreamExtractor.prefetch(predictedId, lifecycleScope)
                }
            }
        }
    }

    // age-gated video that YouTube's own page is playing in the WebView: the poller must not hand it back to the native player
    private var webPlayId: String? = null

    private fun playInYouTubePage(videoId: String) {
        webPlayId = videoId
        android.widget.Toast.makeText(this, "Age-restricted: opening it in YouTube's own player", android.widget.Toast.LENGTH_LONG).show()
        openWebPage("https://m.youtube.com/watch?v=$videoId&sparky_web=1")
    }

    private fun checkCurrentUrlForVideo() {
        if (browseMode != BrowseMode.YOUTUBE) return
        // The Compose UI opens videos itself. The one exception is the WebView being shown (channel page):
        // a video tapped there is handed to the native player and the page steps back.
        if (composeNav()) {
            if (binding.nativeHomeFeedCompose.visibility != View.VISIBLE && !loginInProgress && ::webView.isInitialized) {
                val id = webView.url?.let { extractVideoId(it) }
                if (id != null && id == webPlayId) return
                if (id == null) webPlayId = null
                if (id != null) {
                    webView.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
                    if (webView.canGoBack()) webView.goBack()
                    showComposeHost()
                    openVideo(id, "")
                }
            }
            return
        }
        if (!::webView.isInitialized) return
        val currentUrl = webView.url ?: return
        val videoId = extractVideoId(currentUrl)

        if (videoId == null) {
            // Mini-player deliberately keeps the ExoPlayer instance alive
            // and playing even though the WebView has navigated away from
            // /watch (that's the whole point) — this poller runs every
            // 600ms regardless of tab, and without this check it would
            // call stopNativePlayback() the instant the URL stopped
            // looking like a watch page, killing mini-player playback
            // right after the user just collapsed it.
            if (isNativePlaybackActive && !isMiniPlayerActive) stopNativePlayback()
            return
        }

        if (videoId == lastResolvedVideoId && (isNativePlaybackActive || isResolving)) return
        lastResolvedVideoId = videoId
        resolveAndPlayNative(videoId, fallbackTitle = "")
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // onUserLeaveHint fires specifically for Home-button/recents-style
        // "leaving the app" gestures -- unlike onPause, which also fires
        // for things like a dialog or another Activity briefly taking
        // focus, where auto-entering PIP would be wrong. Only offer PIP
        // when a video is actually playing full-size right now; there's
        // nothing to show in a PIP window during Music Mode (no visible
        // video surface) or the mini-player (already a small window) or
        // when nothing is playing at all.
        if (isNativePlaybackActive && !isMiniPlayerActive && !isMusicModeActive) {
            enterPipMode()
        }
    }

    /**
     * Picture-in-Picture entry point -- called both from onUserLeaveHint
     * (automatic, Home button) and from a manual trigger if one is added
     * to the player controls later. Aspect ratio comes from the actual
     * video dimensions ExoPlayer reports so the PIP window isn't
     * letterboxed/pillarboxed for non-16:9 content (Shorts-shaped
     * uploads, etc.) -- falls back to 16:9 if the player hasn't reported
     * a size yet (e.g. still buffering the very first frame).
     */
    private fun enterPipMode() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return

        val videoSize = mediaController?.videoSize
        val aspectRatio = if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
            android.util.Rational(videoSize.width, videoSize.height)
        } else {
            android.util.Rational(16, 9)
        }

        val params = android.app.PictureInPictureParams.Builder()
            .setAspectRatio(aspectRatio)
            .build()

        try {
            enterPictureInPictureMode(params)
        } catch (e: Exception) {
            // Some OEM launchers/devices reject PIP entry in edge cases
            // (e.g. a device policy disabling it) -- fail silently rather
            // than crashing on what's meant to be a convenience feature.
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: android.content.res.Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // The player controls overlay (seek bar, buttons) has no purpose
        // in the tiny PIP window and just clutters it -- Android's own
        // PIP chrome supplies its own minimal play/pause control.
        playerView.useController = !isInPictureInPictureMode
        setPipLayout(isInPictureInPictureMode)
        // the window change can leave the picture on a dead surface: hand it back, and keep playing if the user didn't pause
        playerView.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            val p = playerView.player
            playerView.player = null
            playerView.player = p
            val c = mediaController
            if (c != null && !userInitiatedPause && c.currentMediaItem != null && !c.isPlaying &&
                c.playbackState == Player.STATE_READY
            ) c.play()
        }, 350L)
        if (isInPictureInPictureMode) {
            binding.topBar.visibility = View.GONE
            binding.bottomNav.visibility = View.GONE
        } else {
            if (!isPlayerFullscreen) {
                binding.topBar.visibility = View.VISIBLE
                binding.bottomNav.visibility = View.VISIBLE
            }
            // back from the PiP window: the video that is playing now gets its watch page again
            if (nav.watchId != null && isNativePlaybackActive && !isMiniPlayerActive && !nav.watchVisible) nav.watchVisible = true
        }
    }

    // the player normally sits in a fixed 220dp box at the top (or zoomed for fullscreen),
    // inside the tiny pip window that showed only a slice of it. in pip it has to fill
    // the whole window, uncropped, then go back to whatever it was on exit
    private fun setPipLayout(inPip: Boolean) {
        val view = playerView
        if (isMiniPlayerActive) return
        val lp = view.layoutParams
        val insets = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
        val bars = androidx.core.view.WindowInsetsCompat.Type.systemBars()

        if (inPip) {
            lp.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            view.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            insets.hide(bars)
            // a pinch zoom/pan from before would push the picture out of the small window
            videoScale = 1f
            videoTranslationX = 0f
            videoTranslationY = 0f
            applyVideoTransform()
            binding.downloadStatusCard.visibility = View.GONE
        } else if (isPlayerFullscreen) {
            lp.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            applyDisplayCutoutMode(true)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
            applyFullscreenResizeMode()
            insets.hide(bars)
        } else {
            lp.width = android.widget.FrameLayout.LayoutParams.MATCH_PARENT
            lp.height = (220 * resources.displayMetrics.density).toInt()
            view.resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            applyDisplayCutoutMode(false)
            androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, true)
            insets.show(bars)
        }
        view.layoutParams = lp
    }

    override fun onPause() {
        endHoldSpeed()
        val curAds = if (::adBlockEngine.isInitialized) adBlockEngine.blockedSoFar() else 0
        dev.sparkynox.sparkytube.lunokit.stats.StatsStore.syncAdsBlocked(this, curAds)
        if (isNativePlaybackActive && !isLiveStream) {
            val id = controllerVideoId ?: lastResolvedVideoId
            val dur = mediaController?.duration?.takeIf { it > 0L } ?: currentDurationMs
            val pos = bestPosition()
            if (id != null && dur > 0L && pos >= 3_000L && pendingSeekMs == 0L) {
                dev.sparkynox.sparkytube.history.WatchHistoryStore.savePosition(this, id, pos, dur)
            }
            if (id != null) nav.saveLastSession(pos, dur, isMusicModeActive, isMiniPlayerActive)
        }
        super.onPause()
        // YouTube rotates cookies, keep the saved copy of the active account fresh
        runCatching { dev.sparkynox.sparkytube.auth.AccountStore.syncActive() }

        // CRITICAL: do NOT let the WebView throttle/pause its JS timers here.
        // Android's default WebView behavior pauses JS execution when the
        // Activity backgrounds (like a browser tab losing focus) — that's
        // exactly what broke autoplay in the background/lock-screen: the
        // page's __sparkyPredictNextVideoId()/__sparkyPlayNext() functions
        // would return stale or empty results because the JS context was
        // frozen, so advanceToNextVideo() had nothing to act on and the
        // current video just looped. As long as native audio is still
        // playing, we deliberately keep resumeTimers() active.
        if (!isNativePlaybackActive) {
            if (::webView.isInitialized) {
                webView.onPause()
                webView.pauseTimers()
            }
        } else {
            // Safety net: some OEM audio-focus implementations can end up
            // pausing the VISIBLE ExoPlayer instead of the muted background
            // WebView video when both hold an audio track at once (even
            // though the background one is silenced) — this was showing up
            // as "ExoPlayer pauses itself when the app is minimized". If
            // playback was genuinely still going right before backgrounding,
            // force it to keep playing rather than trusting whatever
            // Android's focus system decided.
            val controller = mediaController
            if (controller != null && !userInitiatedPause &&
                controller.playbackState != Player.STATE_ENDED
            ) {
                controller.play()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        dev.sparkynox.sparkytube.telemetry.Telemetry.start(this)
        if (!dev.sparkynox.sparkytube.telemetry.Telemetry.chosen(this) || !dev.sparkynox.sparkytube.telemetry.Telemetry.thanked(this)) startActivity(Intent(this, dev.sparkynox.sparkytube.telemetry.ConsentActivity::class.java))
        else dev.sparkynox.sparkytube.telemetry.Telemetry.sendCrash(this)
        dev.sparkynox.sparkytube.privacy.Privacy.onMainStart(this)
        netWasUp = networkUp()
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val cb = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                runOnUiThread {
                    if (!netWasUp) reviveInnerTube()
                    netWasUp = true
                }
            }
            override fun onLost(network: android.net.Network) { netWasUp = false }
        }
        liveNetCb = cb
        try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) { liveNetCb = null }
    }

    override fun onStop() {
        dev.sparkynox.sparkytube.telemetry.Telemetry.stop(this)
        liveNetCb?.let { try { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(it) } catch (_: Exception) { } }
        liveNetCb = null
        super.onStop()
    }

    override fun onResume() {
        dev.sparkynox.sparkytube.logs.CrashNotice.showIfAny(this)
        reopenForcedUpdate()
        super.onResume()
        val webActive = ::webView.isInitialized && (!composeNav() || webView.visibility == View.VISIBLE)
        if (webActive) webView.onResume()
        // resumeTimers() is global across all WebViews (including BotGuard fallback); keep it running while active.
        if (::webView.isInitialized) webView.resumeTimers()
        syncWatchPage()
        // Reconcile player container parent, mini-bar visibility, and watch page if anything drifted.
        ensurePlayerContainerMatchesState()
        dev.sparkynox.sparkytube.net.RemoteConfig.refreshIfStale(this)
        if (dev.sparkynox.sparkytube.auth.Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            lifecycleScope.launch { dev.sparkynox.sparkytube.notifications.YtNotifications.refreshUnseenCount(this@MainActivity) }
        }
        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                dev.sparkynox.sparkytube.net.RemoteConfig.checkBan(this)
                maybeWarnVpn()
            }
        }, 1500)
        // a plugin was installed/toggled in the plugin screen, load the page again so it applies
        // (not while a video is playing natively, that would cut it)
        if (dev.sparkynox.sparkytube.plugins.PluginStore.dirty) {
            dev.sparkynox.sparkytube.plugins.PluginStore.dirty = false
            dev.sparkynox.sparkytube.plugins.NativePlugins.start(this, pluginHost)
            if (!isNativePlaybackActive && webActive) webView.reload()
        }
        if (dev.sparkynox.sparkytube.settings.ContentRegion.dirty) {
            applyRegionChange()
        }
        // Picks up a Data Saver toggle flipped on the Settings screen
        // while this Activity was paused (Settings is a separate
        // Activity, so it can't reach into this WebView instance
        // directly) -- same "refresh from prefs on resume" pattern
        // SettingsActivity itself uses for its Local Servers summary line.
        if (::webView.isInitialized) {
            webView.settings.loadsImagesAutomatically =
                !dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Reinforce AlwaysVisibleWebView's override at the window-focus
        // layer too — losing window focus (screen lock, notification
        // shade pulled down, etc.) is a separate signal from Activity
        // onPause and can independently nudge Chromium's internal
        // visibility state if not also caught here.
        if (!hasFocus && ::webView.isInitialized) {
            webView.forceVisible()
        }
        if (hasFocus) hideSystemBarsInFullscreen()
    }

    override fun onDestroy() {
        stopWaitingForNetwork()
        dev.sparkynox.sparkytube.fx.LunoVideoFx.surfaceHook = null
        pollHandler.removeCallbacksAndMessages(null)
        loginHandler.removeCallbacksAndMessages(null)
        // these singletons outlive the activity
        dev.sparkynox.sparkytube.player.PlaybackService.onSkipNext = null
        dev.sparkynox.sparkytube.player.PlaybackService.onSkipPrevious = null
        dev.sparkynox.sparkytube.player.PlaybackService.onPlayerSwapped = null
        dev.sparkynox.sparkytube.player.PlaybackService.cancelPendingSwitch()
        dev.sparkynox.sparkytube.ui.BarsScroll.onDirection = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        mediaController = null
        if (::webView.isInitialized) {
            binding.webViewContainer.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }
}

/** Small helper: wraps an EditText with dialog-appropriate margins. */
private fun wrapWithDialogMargin(context: Context, input: EditText): View {
    val padding = (16 * context.resources.displayMetrics.density).toInt()
    val frame = android.widget.FrameLayout(context)
    val params = android.widget.FrameLayout.LayoutParams(
        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT
    )
    params.setMargins(padding, padding / 2, padding, 0)
    input.layoutParams = params
    frame.addView(input)
    return frame
}
