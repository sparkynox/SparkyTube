package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.ui.PlayerView
import dev.sparkynox.sparkytube.R
import kotlinx.coroutines.delay

// Everything the controls need from the activity. State is read through lambdas so the
// activity keeps owning it; the controls re-read them a few times a second.
class PlayerControlsHost(
    val controller: () -> MediaController?,
    val enabled: () -> Boolean,           // false while mini player / picture in picture
    val loading: () -> Boolean,           // the stream is still being resolved
    val title: () -> String,
    val speedLabel: () -> String,
    val musicOn: () -> Boolean,
    val downloadEnabled: () -> Boolean,
    val audioTracks: () -> Int,
    val onMinimize: () -> Unit,
    val onFullscreen: () -> Unit,
    val onDownload: () -> Unit,
    val onDownloadsList: () -> Unit,
    val onQuality: () -> Unit,
    val onAudio: () -> Unit,
    val onMusic: () -> Unit,
    val onSpeed: () -> Unit,
    val onPlayPause: () -> Unit,
    // the settings sheet (gear on the player)
    val qualityLabel: () -> String,
    val qualities: () -> List<String>,
    val onPickQuality: (Int) -> Unit,
    val speed: () -> Float,
    val speeds: List<Float>,
    val setSpeed: (Float) -> Unit,
    val sleepPause: () -> Unit,
    val onAudioFx: () -> Unit,
    val isLive: () -> Boolean = { false },
    val fullscreenResizeMode: () -> dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode = {
        dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.ZOOM
    },
    val setFullscreenResizeMode: (dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode) -> Unit = {},
    val fallbackDurationMs: () -> Long = { 0L },
    val chapters: () -> List<dev.sparkynox.sparkytube.extractor.Chapter> = { emptyList() },
    val onOpenChapters: () -> Unit = {},
    val onCopyTimestamp: () -> Unit = {},
    val onScreenshot: () -> Unit = {},
    val thumbnailUrl: () -> String? = { null },
    val isFullscreen: () -> Boolean = { false },
    val isLocked: () -> Boolean = { false },
    val onToggleLock: () -> Unit = {},
    val onPrevious: () -> Unit = {},
    val onNext: () -> Unit = {},
    val hasPrevious: () -> Boolean = { true },
    val hasNext: () -> Boolean = { true },
    // Optional overrides used while LunoPlayer (C++ Beta) is active so the exact same controls work cleanly.
    val isLunoActive: () -> Boolean = { false },
    val stateOverride: () -> Int? = { null },
    val isPlayingOverride: () -> Boolean? = { null },
    val positionOverride: () -> Long? = { null },
    val durationOverride: () -> Long? = { null },
    val isMutedOverride: () -> Boolean? = { null },
    val isLoopingOverride: () -> Boolean? = { null },
    val onSeek: ((Long) -> Unit)? = null,
    val onSetMuted: ((Boolean) -> Unit)? = null,
    val onSetLooping: ((Boolean) -> Unit)? = null,
    val engineBadge: () -> String? = { null },
)

// The native controller stays in the PlayerView but is invisible (see exo_player_controls.xml),
// so the old wiring keeps working. These Compose controls sit on top, inside the PlayerView, which means
// they move into the mini player and into fullscreen together with it.
fun attachComposePlayerControls(playerView: PlayerView, host: PlayerControlsHost) {
    val overlay = playerView.overlayFrameLayout ?: return
    overlay.addView(
        androidx.compose.ui.platform.ComposeView(playerView.context).apply {
            setContent { SparkyTheme(fill = false, background = false) { PlayerControls(host) } }
        },
        android.view.ViewGroup.LayoutParams(-1, -1)
    )
}

private val ScrimTop = Brush.verticalGradient(listOf(Color(0xB3000000), Color.Transparent))
private val ScrimBottom = Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerControls(h: PlayerControlsHost) {
    // bumped by player events and a timer, makes the lambdas below get read again
    var tick by remember { mutableIntStateOf(0) }
    val c = h.controller()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val uiPrefs = dev.sparkynox.sparkytube.settings.UiPrefs

    fun tapHaptic() {
        if (uiPrefs.haptics) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
    }

    DisposableEffect(c) {
        val l = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { tick++ }
        }
        runCatching { c?.addListener(l) }
        onDispose { runCatching { c?.removeListener(l) } }
    }
    LaunchedEffect(Unit) { while (true) { delay(400); tick++ } }
    @Suppress("UNUSED_VARIABLE") val redraw = tick

    if (!h.enabled()) {
        // mini player / picture in picture: nothing to draw
        Box(Modifier.size(0.dp))
        return
    }

    val lunoOn = h.isLunoActive()
    val rawState = if (lunoOn) h.stateOverride() ?: Player.STATE_IDLE else c?.playbackState
    val playing = if (lunoOn) h.isPlayingOverride() == true else c?.isPlaying == true
    val rawDur = if (lunoOn) h.durationOverride() ?: 0L else c?.duration ?: 0L
    val duration = if (rawDur != C.TIME_UNSET && rawDur > 0) rawDur else h.fallbackDurationMs().coerceAtLeast(0L)
    val position = (if (lunoOn) h.positionOverride() ?: 0L else c?.currentPosition ?: 0L).coerceAtLeast(0L)
    val chapterList = h.chapters()

    // Track actual forward position motion so slow-network quality switches never leave the center
    // spinner stuck visible while video frames are actively advancing.
    var lastObservedPos by remember { mutableStateOf(0L) }
    var lastPosAdvanceAt by remember { mutableStateOf(0L) }
    val isResolvingNow = h.loading()
    LaunchedEffect(isResolvingNow) {
        if (isResolvingNow) lastPosAdvanceAt = 0L
    }
    val nowMs = android.os.SystemClock.elapsedRealtime()
    if (position > lastObservedPos + 120L) {
        lastObservedPos = position
        lastPosAdvanceAt = nowMs
    } else if (position + 500L < lastObservedPos) {
        lastObservedPos = position
    }
    val playIntent = if (lunoOn) playing else c?.playWhenReady == true
    val movingRecently = playIntent && lastPosAdvanceAt > 0L && (nowMs - lastPosAdvanceAt) < 1_100L
    val activelyPlaying = playing || movingRecently
    // Never cover an actively playing video with the blocking center spinner.
    val buffering = !activelyPlaying && (isResolvingNow || rawState == Player.STATE_BUFFERING)

    var showSettings by remember { mutableStateOf(false) }
    var showSleep by remember { mutableStateOf(false) }
    var showTranscript by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableStateOf(0f) }
    val shown = if (dragging) dragValue else position.toFloat()
    val live = h.isLive()
    val atEdge = live && !lunoOn && (c?.currentLiveOffset ?: Long.MAX_VALUE).let { it != C.TIME_UNSET && it < 10_000 }
    val locked = h.isLocked()
    val isMuted = if (lunoOn) h.isMutedOverride() == true else (c?.volume ?: 1f) <= 0.01f
    val isLooping = if (lunoOn) h.isLoopingOverride() == true else c?.repeatMode == Player.REPEAT_MODE_ONE
    val badge = h.engineBadge()

    // tap on the video shows / hides the controls, they hide on their own while playing
    val vis = PlayerControlsVisibility
    LaunchedEffect(vis.visible, vis.pokes, playing, dragging, locked) {
        if (vis.visible && (playing || locked) && !dragging) {
            delay(if (locked) 2500 else 3500)
            vis.visible = false
        }
    }
    fun poke(f: () -> Unit): () -> Unit = { vis.poke(); f() }

    val activeChapter = if (chapterList.isNotEmpty()) {
        chapterList.lastOrNull { it.startMs <= shown.toLong() } ?: chapterList.first()
    } else null

    Box(Modifier.fillMaxSize()) {
      if (locked) {
          if (vis.visible) {
              androidx.compose.material3.Surface(
                  onClick = { tapHaptic(); vis.poke(); h.onToggleLock() },
                  shape = CircleShape,
                  color = Color(0xBB000000),
                  modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
              ) {
                  Text(
                      "\uD83D\uDD12 Screen locked · Tap to unlock",
                      color = Color.White,
                      style = MaterialTheme.typography.labelLarge,
                      modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                  )
              }
          }
          return@Box
      }

      if (vis.visible) {
        Box(Modifier.fillMaxWidth().height(90.dp).align(Alignment.TopCenter).background(ScrimTop))
        Box(Modifier.fillMaxWidth().height(132.dp).align(Alignment.BottomCenter).background(ScrimBottom))

        // top row
        Row(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            RoundButton(onClick = poke(h.onMinimize)) { Icon(Icons.Filled.KeyboardArrowDown, "Minimize", tint = Color.White) }
            Text(
                h.title(), Modifier.weight(1f).padding(horizontal = 4.dp),
                color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (!badge.isNullOrBlank()) {
                Text(
                    badge,
                    color = Color.White.copy(alpha = 0.92f),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            if (h.downloadEnabled()) RoundButton(onClick = poke(h.onDownload), onLongClick = h.onDownloadsList) { ResIcon(R.drawable.ic_download, Color.White, 22.dp) }
            if (h.audioTracks() > 1) RoundButton(onClick = poke(h.onAudio)) { ResIcon(R.drawable.ic_audio_track, Color.White, 22.dp) }
            RoundButton(onClick = poke(h.onMusic), highlight = h.musicOn()) { ResIcon(R.drawable.ic_music_note, Color.White, 22.dp) }
            RoundButton(onClick = poke { showSettings = true }) { Icon(Icons.Filled.Settings, "Player settings", tint = Color.White) }
        }
      }

        // centre: spinner while loading/buffering; Previous | Play/Pause | Next when controls are shown
        Box(Modifier.align(Alignment.Center)) {
            if (vis.visible) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    val prevEnabled = h.hasPrevious()
                    RoundButton(
                        onClick = poke { tapHaptic(); h.onPrevious() },
                        size = 46.dp,
                    ) {
                        ResIcon(
                            R.drawable.ic_skip_previous,
                            Color.White.copy(alpha = if (prevEnabled) 1f else 0.45f),
                            26.dp,
                        )
                    }
                    if (buffering) {
                        Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                            LunoLoader(size = 54.dp, color = Color.White)
                        }
                    } else {
                        RoundButton(onClick = poke { tapHaptic(); h.onPlayPause() }, size = 64.dp, highlight = true) {
                            ResIcon(if (playing) R.drawable.ic_pause else R.drawable.ic_play, Color.White, 34.dp)
                        }
                    }
                    val nextEnabled = h.hasNext()
                    RoundButton(
                        onClick = poke { tapHaptic(); h.onNext() },
                        size = 46.dp,
                    ) {
                        ResIcon(
                            R.drawable.ic_skip_next,
                            Color.White.copy(alpha = if (nextEnabled) 1f else 0.45f),
                            26.dp,
                        )
                    }
                }
            } else if (buffering) {
                LunoLoader(size = 56.dp, color = Color.White)
            }
        }

        // scrub preview floating pill (thumbnail + timestamp + chapter name)
        if (dragging && !live && duration > 0) {
            val previewThumb = h.thumbnailUrl()
            androidx.compose.foundation.layout.Column(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (h.isFullscreen()) 112.dp else 76.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
                    .background(Color(0xDD111111))
                    .padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (!previewThumb.isNullOrBlank()) {
                    coil.compose.AsyncImage(
                        model = previewThumb,
                        contentDescription = null,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        modifier = Modifier.size(width = 112.dp, height = 63.dp)
                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                    )
                }
                Text(
                    clock(shown.toLong()) + (activeChapter?.let { " · ${it.title}" } ?: ""),
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 180.dp).padding(top = 4.dp, start = 4.dp, end = 4.dp),
                )
            }
        }

        // bottom controls: optional chapter label + custom fullscreen overlay pills + seek bar row
        if (vis.visible) androidx.compose.foundation.layout.Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            val showPills = h.isFullscreen() && (
                uiPrefs.overlayLoop || uiPrefs.overlayMute || uiPrefs.overlayLock ||
                    uiPrefs.overlayTimestamp || uiPrefs.overlayScreenshot
                )
            if (activeChapter != null || showPills) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (activeChapter != null) {
                        Text(
                            "${activeChapter.title} \u203A",
                            color = Color.White.copy(alpha = 0.92f),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                                .clip(CircleShape)
                                .background(Color(0x66000000))
                                .clickable { vis.poke(); h.onOpenChapters() }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    } else {
                        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                    }
                    if (showPills) {
                        if (uiPrefs.overlayLoop && !live) OverlayPill(
                            if (isLooping) "Loop ON" else "Loop",
                            active = isLooping,
                        ) {
                            tapHaptic(); vis.poke()
                            val lcb = h.onSetLooping
                            if (lcb != null) lcb(!isLooping)
                            else c?.repeatMode = if (isLooping) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
                        }
                        if (uiPrefs.overlayMute) OverlayPill(
                            if (isMuted) "Muted" else "Mute",
                            active = isMuted,
                        ) {
                            tapHaptic(); vis.poke()
                            val mcb = h.onSetMuted
                            if (mcb != null) mcb(!isMuted)
                            else c?.volume = if (isMuted) 1f else 0f
                        }
                        if (uiPrefs.overlayTimestamp && !live) OverlayPill("Copy @time") {
                            tapHaptic(); vis.poke(); h.onCopyTimestamp()
                        }
                        if (uiPrefs.overlayScreenshot) OverlayPill("Snap") {
                            tapHaptic(); vis.poke(); h.onScreenshot()
                        }
                        if (uiPrefs.overlayLock) OverlayPill("Lock") {
                            tapHaptic(); h.onToggleLock()
                        }
                    }
                }
            }

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (live) {
                    // red LIVE pill at the live edge, grey GO LIVE when behind it
                    Text(
                        if (atEdge) "\u25CF LIVE" else "GO LIVE", color = Color.White,
                        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(CircleShape)
                            .background(if (atEdge) Color(0xFFE62117) else Color(0x99555555))
                            .clickable { vis.poke(); c?.seekToDefaultPosition() }
                            .padding(horizontal = 10.dp, vertical = 3.dp),
                    )
                } else {
                    Text(clock(shown.toLong()), color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
                val primaryColor = MaterialTheme.colorScheme.primary
                val tertiaryColor = MaterialTheme.colorScheme.tertiary
                Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                    // Gradient active track under the Slider thumb when enabled
                    if (uiPrefs.gradientSeekbar && duration > 0) {
                        val frac = (shown / duration.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(4.dp).padding(horizontal = 10.dp)) {
                            drawRoundRect(
                                color = Color(0x4DFFFFFF),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2, size.height / 2),
                            )
                            val w = size.width * frac
                            if (w > 1f) drawRoundRect(
                                brush = Brush.horizontalGradient(listOf(primaryColor, tertiaryColor)),
                                size = androidx.compose.ui.geometry.Size(w, size.height),
                                cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2, size.height / 2),
                            )
                        }
                    }
                    Slider(
                        value = shown.coerceIn(0f, duration.coerceAtLeast(1L).toFloat()),
                        onValueChange = { vis.poke(); dragging = true; dragValue = it },
                        onValueChangeFinished = {
                            val target = dragValue.toLong()
                            val scb = h.onSeek
                            if (scb != null) scb(target) else c?.seekTo(target)
                            dragging = false
                        },
                        valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                        colors = if (uiPrefs.gradientSeekbar) androidx.compose.material3.SliderDefaults.colors(
                            activeTrackColor = Color.Transparent,
                            inactiveTrackColor = Color.Transparent,
                            thumbColor = Color.White,
                        ) else androidx.compose.material3.SliderDefaults.colors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // Chapter divider notches + SponsorBlock segments on the track
                    val segs = dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.shown
                    if (duration > 0 && (segs.isNotEmpty() || chapterList.size > 1)) {
                        androidx.compose.foundation.Canvas(Modifier.fillMaxWidth().height(6.dp).padding(horizontal = 10.dp)) {
                            for (sg in segs) {
                                val x0 = (sg.startSeconds * 1000 / duration).toFloat().coerceIn(0f, 1f) * size.width
                                val x1 = (sg.endSeconds * 1000 / duration).toFloat().coerceIn(0f, 1f) * size.width
                                drawRect(
                                    color = Color(sg.category.color),
                                    topLeft = androidx.compose.ui.geometry.Offset(x0, 1f),
                                    size = androidx.compose.ui.geometry.Size(kotlin.math.max(x1 - x0, 3f), size.height - 2f),
                                )
                            }
                            if (chapterList.size > 1) {
                                for (ch in chapterList.drop(1)) {
                                    val x = (ch.startMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f) * size.width
                                    drawRect(
                                        color = Color.Black.copy(alpha = 0.85f),
                                        topLeft = androidx.compose.ui.geometry.Offset(x - 1.5f, 0f),
                                        size = androidx.compose.ui.geometry.Size(3f, size.height),
                                    )
                                }
                            }
                        }
                    }
                }
                if (!live) Text(clock(duration), color = Color.White, style = MaterialTheme.typography.labelMedium)
                else if (!atEdge) Text("-" + clock((duration - position).coerceAtLeast(0)), color = Color.White, style = MaterialTheme.typography.labelMedium)
                if (!live) RoundButton(onClick = poke(h.onSpeed), modifier = Modifier.padding(start = 8.dp), wide = true) {
                    Text(h.speedLabel(), color = Color.White, style = MaterialTheme.typography.labelLarge)
                }
                RoundButton(onClick = poke(h.onFullscreen), modifier = Modifier.padding(start = 6.dp)) {
                    ResIcon(R.drawable.ic_fullscreen, Color.White, 22.dp)
                }
            }
        }

        if (showSettings) PlayerSettingsSheet(
            h,
            onDismiss = { showSettings = false },
            onSleep = { showSettings = false; showSleep = true },
            onTranscript = { showSettings = false; showTranscript = true },
        )
        if (showSleep) SleepTimerSheet(player = { h.controller() }, pause = h.sleepPause, onDismiss = { showSleep = false })
        if (showTranscript) TranscriptSheet(
            currentPosMs = { (if (h.isLunoActive()) h.positionOverride() ?: 0L else h.controller()?.currentPosition ?: 0L).coerceAtLeast(0L) },
            onSeek = { target ->
                val scb = h.onSeek
                if (scb != null) scb(target) else h.controller()?.seekTo(target)
            },
            onDismiss = { showTranscript = false },
        )
    }
}

@Composable
private fun OverlayPill(label: String, active: Boolean = false, onClick: () -> Unit) {
    val bg = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.85f) else Color(0x7A000000)
    Text(
        label,
        color = Color.White,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(CircleShape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RoundButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: androidx.compose.ui.unit.Dp = 40.dp,
    highlight: Boolean = false,
    wide: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val bg = if (highlight) MaterialTheme.colorScheme.primary.copy(alpha = 0.85f) else Color(0x66000000)
    Box(
        modifier
            .then(if (wide) Modifier.height(size).widthIn(min = size) else Modifier.size(size))
            .clip(CircleShape)
            .background(bg)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = if (wide) 10.dp else 0.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

private fun clock(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

// shared so the activity's tap gesture can flip it: a tap on the video (not on a button) shows or hides the controls
object PlayerControlsVisibility {
    var visible by mutableStateOf(true)
    var pokes by mutableIntStateOf(0)
    fun poke() { visible = true; pokes++ }
    fun toggle() { visible = !visible; pokes++ }
}
