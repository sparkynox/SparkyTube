package dev.sparkynox.sparkytube.player.luno

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Self-contained controller owning LunoPlayer's TextureView, Surface lifecycle, playback state,
 * and ExoPlayer fallback signaling so MainActivity stays lean and focused.
 */
class LunoPlayerHost(
    private val context: Context,
    private val playerViewProvider: () -> PlayerView,
    private val onReadyCb: () -> Unit,
    private val onFirstFrameCb: () -> Unit,
    private val onVideoResyncedCb: () -> Unit,
    private val onBufferingCb: (Boolean) -> Unit,
    private val onEndedCb: () -> Unit,
    private val onFallbackCb: (videoId: String?, url: String, title: String, audioUrl: String?, resumeMs: Long, reason: String) -> Unit,
) {

    @Volatile var active: Boolean = false
        private set
    @Volatile var currentUrl: String? = null
        private set
    @Volatile var currentAudioUrl: String? = null
        private set
    @Volatile var currentTitle: String = ""
        private set
    @Volatile var forceFallbackForId: String? = null

    var activeVideoId: String? = null
        private set
    var textureView: TextureView? = null
        private set

    private var engine: LunoPlayerEngine? = null
    private var surface: Surface? = null

    val playbackState: Int get() = engine?.playbackState ?: Player.STATE_IDLE
    val isPlaying: Boolean get() = engine?.isPlaying == true
    val positionMs: Long get() = engine?.currentPositionMs ?: 0L
    val durationMs: Long get() = engine?.durationMs ?: 0L

    fun isMuted(): Boolean = engine?.isMuted() == true
    fun isLooping(): Boolean = engine?.isLooping() == true
    fun badgeText(): String? = if (active) engine?.badgeText() else null

    fun pause() { engine?.pause() }
    fun resume() { engine?.resume() }
    fun togglePlayPause() { engine?.togglePlayPause() }
    fun seekTo(ms: Long) { engine?.seekTo(ms) }
    fun setSpeed(speed: Float) { engine?.setSpeed(speed) }
    fun setMuted(muted: Boolean) { engine?.setMuted(muted) }
    fun setLooping(loop: Boolean) { engine?.setLooping(loop) }
    fun setVideoEnabled(enabled: Boolean) { engine?.setVideoEnabled(enabled) }
    fun clearFallback() { forceFallbackForId = null }

    fun shouldUse(betaEnabled: Boolean, isHls: Boolean, isLive: Boolean, videoId: String?): Boolean =
        betaEnabled && !isHls && !isLive && (videoId == null || videoId != forceFallbackForId)

    fun start(
        streamUrl: String,
        title: String,
        audioUrl: String?,
        videoId: String?,
        startPositionMs: Long,
        speed: Float,
        videoOutputEnabled: Boolean,
    ): Boolean {
        val pv = playerViewProvider()
        val tv = ensureTextureView(pv) ?: return false
        val eng = ensureEngine()
        active = true
        activeVideoId = videoId
        currentUrl = streamUrl
        currentAudioUrl = audioUrl
        currentTitle = title
        updateSurfaceVisibility(pv, true)
        pv.visibility = View.VISIBLE
        if (tv.isAvailable && tv.surfaceTexture != null) {
            surface?.release()
            val s = Surface(tv.surfaceTexture)
            surface = s
            eng.setSurface(s)
        }
        eng.play(
            videoUrl = streamUrl,
            audioUrl = audioUrl,
            startPositionMs = startPositionMs,
            initialSpeed = speed,
            videoOutputEnabled = videoOutputEnabled,
        )
        return true
    }

    fun stop(restoreExoSurface: Boolean = true) {
        engine?.stop()
        active = false
        activeVideoId = null
        currentUrl = null
        currentAudioUrl = null
        currentTitle = ""
        if (restoreExoSurface) updateSurfaceVisibility(playerViewProvider(), false)
    }

    fun release() {
        engine?.release()
        engine = null
        surface?.release()
        surface = null
        active = false
    }

    private fun ensureTextureView(pv: PlayerView): TextureView? {
        textureView?.let { return it }
        val contentFrame = pv.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_content_frame) ?: return null
        val tv = TextureView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
            visibility = View.GONE
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                    surface?.release()
                    val s = Surface(st)
                    surface = s
                    engine?.setSurface(s)
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    engine?.setSurface(null)
                    surface?.release()
                    surface = null
                    return true
                }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        contentFrame.addView(tv)
        textureView = tv
        return tv
    }

    private fun updateSurfaceVisibility(pv: PlayerView, lunoActive: Boolean) {
        textureView?.visibility = if (lunoActive) View.VISIBLE else View.GONE
        pv.videoSurfaceView?.visibility = if (lunoActive) View.INVISIBLE else View.VISIBLE
    }

    private fun ensureEngine(): LunoPlayerEngine {
        engine?.let { return it }
        return LunoPlayerEngine(
            context = context,
            listener = object : LunoPlayerEngine.Listener {
                override fun onStateChanged(state: Int, isPlaying: Boolean) {
                    if (!active) return
                    onBufferingCb(state == Player.STATE_BUFFERING)
                    if (state == Player.STATE_READY) {
                        playerViewProvider().visibility = View.VISIBLE
                        onReadyCb()
                    }
                }
                override fun onFirstFrame(ttffMs: Long) {
                    if (active) onFirstFrameCb()
                }
                override fun onVideoResynced() {
                    if (active) onVideoResyncedCb()
                }
                override fun onVideoSizeChanged(width: Int, height: Int) {
                    if (!active || width <= 0 || height <= 0) return
                    val contentFrame = playerViewProvider().findViewById<AspectRatioFrameLayout>(
                        androidx.media3.ui.R.id.exo_content_frame
                    )
                    contentFrame?.setAspectRatio(width.toFloat() / height.toFloat())
                }
                override fun onEnded() {
                    if (active) onEndedCb()
                }
                override fun onError(reason: String) {
                    if (!active) return
                    val failedId = activeVideoId
                    val savedUrl = currentUrl
                    val savedAudio = currentAudioUrl
                    val savedTitle = currentTitle
                    val resumePos = positionMs
                    forceFallbackForId = failedId
                    stop(restoreExoSurface = true)
                    if (!savedUrl.isNullOrBlank()) {
                        onFallbackCb(failedId, savedUrl, savedTitle, savedAudio, resumePos, reason)
                    }
                }
            },
        ).also { engine = it }
    }
}
