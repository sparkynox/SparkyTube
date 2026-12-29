package dev.sparkynox.sparkytube.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import dev.sparkynox.sparkytube.R
import dev.sparkynox.sparkytube.sleep.SleepTimer
import dev.sparkynox.sparkytube.captions.Captions
import dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs

private enum class Page {
    ROOT,
    QUALITY,
    SPEED,
    CAPTIONS_AUDIO,
    CAPTIONS,
    MUSIC_LYRICS,
    DISPLAY,
    FULLSCREEN_FIT,
    AMBIENT,
    MORE,
}

private fun parentOf(p: Page): Page = when (p) {
    Page.CAPTIONS -> Page.CAPTIONS_AUDIO
    Page.FULLSCREEN_FIT, Page.AMBIENT -> Page.DISPLAY
    else -> Page.ROOT
}

/**
 * Compact YouTube-style player settings menu opened from the gear on the player.
 * Related settings are nested under short category rows so the sheet takes far less screen space.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerSettingsSheet(
    h: PlayerControlsHost,
    onDismiss: () -> Unit,
    onSleep: () -> Unit,
    onTranscript: () -> Unit = {},
) {
    var page by remember { mutableStateOf(Page.ROOT) }
    val c = h.controller()
    var loop by remember { mutableStateOf(c?.repeatMode == Player.REPEAT_MODE_ONE) }
    var music by remember { mutableStateOf(h.musicOn()) }
    var speed by remember { mutableStateOf(h.speed()) }
    var quality by remember { mutableStateOf(h.qualityLabel()) }
    var fitMode by remember { mutableStateOf(h.fullscreenResizeMode()) }
    var lyricsStudioOpen by remember { mutableStateOf(false) }
    val onIcon = MaterialTheme.colorScheme.onSecondaryContainer

    val captionSummary = if (Captions.selected >= 0) {
        Captions.tracks.getOrNull(Captions.selected)?.label ?: "On"
    } else if (Captions.loading) {
        "Loading"
    } else if (Captions.tracks.isEmpty()) {
        "None"
    } else {
        "Off"
    }
    val audioCount = h.audioTracks()
    val captionsAudioSummary = buildString {
        append(captionSummary)
        if (audioCount > 1) append(" · $audioCount audio")
    }
    val lyricsLabel = dev.sparkynox.sparkytube.lunokit.lyrics.LyricsPrefs.bgOption().label
    val musicSummary = if (music) "On · $lyricsLabel" else "Off"
    val displaySummary = buildString {
        append(fitMode.label)
        if (loop) append(" · Loop")
        if (AmbientPrefs.enabled) append(" · Ambient")
    }
    val sleepText = if (!SleepTimer.active) "Off" else if (SleepTimer.atVideoEnd) "End of video" else
        "${((SleepTimer.endsAt - System.currentTimeMillis()) / 60000L).coerceAtLeast(0) + 1} min"

    LunoSheet(onDismissRequest = onDismiss) {
        AnimatedContent(
            targetState = page,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(100)) },
            modifier = Modifier.animateContentSize(),
            label = "playerSettings",
        ) { p ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 10.dp).verticalScroll(rememberScrollState())) {
                if (p != Page.ROOT) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { page = parentOf(p) }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                        }
                        Text(
                            when (p) {
                                Page.QUALITY -> "Quality"
                                Page.SPEED -> "Playback speed"
                                Page.CAPTIONS_AUDIO -> "Captions & audio"
                                Page.CAPTIONS -> "Subtitles / CC"
                                Page.MUSIC_LYRICS -> "Music & lyrics"
                                Page.DISPLAY -> "Display & playback"
                                Page.FULLSCREEN_FIT -> "Fullscreen video fit"
                                Page.AMBIENT -> "Ambient mode"
                                else -> "More"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    SheetDivider()
                }
                when (p) {
                    Page.ROOT -> {
                        Row0(R.drawable.ic_quality, onIcon, "Quality", quality, chevron = true) { page = Page.QUALITY }
                        SheetDivider()
                        Row0(R.drawable.ic_play, onIcon, "Playback speed", fmtSpeed(speed), chevron = true) { page = Page.SPEED }
                        SheetDivider()
                        Row0(android.R.drawable.ic_menu_info_details, onIcon, "Captions & audio", captionsAudioSummary, chevron = true) { page = Page.CAPTIONS_AUDIO }
                        SheetDivider()
                        Row0(R.drawable.ic_music_note, onIcon, "Music & lyrics", musicSummary, chevron = true) { page = Page.MUSIC_LYRICS }
                        SheetDivider()
                        Row0(R.drawable.ic_fullscreen, onIcon, "Display & playback", displaySummary, chevron = true) { page = Page.DISPLAY }
                        SheetDivider()
                        Row0(android.R.drawable.ic_lock_idle_alarm, onIcon, "Sleep timer", sleepText, chevron = true) { onSleep() }
                        SheetDivider()
                        Row0(R.drawable.ic_about, onIcon, "More", null, chevron = true) { page = Page.MORE }
                    }
                    Page.QUALITY -> {
                        val list = h.qualities()
                        val liveQuality = h.qualityLabel()
                        if (list.isEmpty()) Text(
                            "No quality options yet, try again once playback has started.",
                            Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        list.forEachIndexed { i, label ->
                            if (i > 0) SheetDivider()
                            val selected = label == quality || label == liveQuality ||
                                (label == "Auto" && liveQuality.startsWith("Auto"))
                            ChoiceRow(label, selected) {
                                quality = label
                                h.onPickQuality(i)
                                onDismiss()
                            }
                        }
                    }
                    Page.SPEED -> h.speeds.forEachIndexed { i, s ->
                        if (i > 0) SheetDivider()
                        ChoiceRow(fmtSpeed(s), s == speed) { speed = s; h.setSpeed(s); onDismiss() }
                    }
                    Page.CAPTIONS_AUDIO -> {
                        Row0(android.R.drawable.ic_menu_info_details, onIcon, "Subtitles / CC", captionSummary, chevron = true) { page = Page.CAPTIONS }
                        SheetDivider()
                        Row0(android.R.drawable.ic_menu_sort_by_size, onIcon, "Transcript", "Search", chevron = true) { onTranscript() }
                        if (audioCount > 1) {
                            SheetDivider()
                            Row0(R.drawable.ic_audio_track, onIcon, "Audio track", "$audioCount tracks", chevron = true) { onDismiss(); h.onAudio() }
                        }
                    }
                    Page.CAPTIONS -> {
                        if (Captions.tracks.isEmpty()) Text(
                            if (Captions.loading) "Looking for captions..." else "This video has no captions.",
                            Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        ) else {
                            ChoiceRow("Off", Captions.selected < 0) { Captions.select(-1); onDismiss() }
                            Captions.tracks.forEachIndexed { i, t ->
                                SheetDivider()
                                ChoiceRow(t.label, Captions.selected == i) { Captions.select(i); onDismiss() }
                            }
                        }
                    }
                    Page.MUSIC_LYRICS -> {
                        SettingRow(
                            icon = { ResIcon(R.drawable.ic_music_note, onIcon, 19.dp) },
                            label = "Music mode",
                            trailing = { Switch(checked = music, onCheckedChange = null) },
                        ) { music = !music; h.onMusic() }
                        SheetDivider()
                        Row0(R.drawable.ic_music_note, onIcon, "Lyrics Studio (V3.0)", lyricsLabel, chevron = true) { lyricsStudioOpen = true }
                        SheetDivider()
                        Row0(R.drawable.ic_volume_up, onIcon, "Audio FX", null, chevron = true) { onDismiss(); h.onAudioFx() }
                    }
                    Page.DISPLAY -> {
                        Row0(R.drawable.ic_fullscreen, onIcon, "Fullscreen video fit", fitMode.label, chevron = true) { page = Page.FULLSCREEN_FIT }
                        SheetDivider()
                        SettingRow(
                            icon = { Icon(Icons.Filled.Refresh, null, Modifier.size(19.dp), tint = onIcon) },
                            label = "Loop video",
                            trailing = { Switch(checked = loop, onCheckedChange = null) },
                        ) {
                            loop = !loop
                            c?.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                        }
                        SheetDivider()
                        SettingRow(
                            icon = { ResIcon(android.R.drawable.ic_menu_gallery, onIcon, 19.dp) },
                            label = "Ambient mode",
                            trailing = { Switch(checked = AmbientPrefs.enabled, onCheckedChange = null) },
                        ) { AmbientPrefs.changeEnabled(!AmbientPrefs.enabled) }
                        if (AmbientPrefs.enabled) {
                            SheetDivider()
                            Row0(android.R.drawable.ic_menu_preferences, onIcon, "Ambient settings", null, chevron = true) { page = Page.AMBIENT }
                        }
                    }
                    Page.FULLSCREEN_FIT -> dev.sparkynox.sparkytube.settings.SettingsPrefs.FullscreenResizeMode.entries.forEachIndexed { i, mode ->
                        if (i > 0) SheetDivider()
                        ChoiceRow(mode.label, mode == fitMode, subtitle = mode.subtitle) {
                            fitMode = mode
                            h.setFullscreenResizeMode(mode)
                            onDismiss()
                        }
                    }
                    Page.AMBIENT -> {
                        AmbientSlider("Strength", AmbientPrefs.strength, 0..100, "%") { AmbientPrefs.changeStrength(it) }
                        AmbientSlider("Spread", AmbientPrefs.spreadDp, 40..800, " dp") { AmbientPrefs.changeSpread(it) }
                        AmbientSlider(
                            if (android.os.Build.VERSION.SDK_INT >= 31) "Blur" else "Blur (needs Android 12+)",
                            AmbientPrefs.blurDp, 0..60, " dp",
                        ) { AmbientPrefs.changeBlur(it) }
                        AmbientSlider("Saturation", AmbientPrefs.saturation, 50..200, "%") { AmbientPrefs.changeSaturation(it) }
                        AmbientSlider("Update rate", AmbientPrefs.fps, 4..24, " fps") { AmbientPrefs.changeFps(it) }
                        SheetDivider()
                        SettingRow(
                            icon = { ResIcon(R.drawable.ic_play, onIcon, 19.dp) }, label = "Smooth frames",
                            trailing = { Switch(checked = AmbientPrefs.smooth, onCheckedChange = null) },
                        ) { AmbientPrefs.changeSmooth(!AmbientPrefs.smooth) }
                    }
                    Page.MORE -> {
                        val chCount = h.chapters().size
                        if (chCount > 0) {
                            Row0(android.R.drawable.ic_menu_agenda, onIcon, "Chapters", "$chCount", chevron = true) { onDismiss(); h.onOpenChapters() }
                            SheetDivider()
                        }
                        Row0(R.drawable.ic_share, onIcon, "Copy link at current time", null) { onDismiss(); h.onCopyTimestamp() }
                        SheetDivider()
                        Row0(android.R.drawable.ic_menu_camera, onIcon, "Save frame screenshot", null) { onDismiss(); h.onScreenshot() }
                        if (h.downloadEnabled()) {
                            SheetDivider()
                            Row0(R.drawable.ic_download, onIcon, "Download", null) { onDismiss(); h.onDownload() }
                        }
                        SheetDivider()
                        Row0(R.drawable.ic_library, onIcon, "Downloaded videos", null) { onDismiss(); h.onDownloadsList() }
                    }
                }
            }
        }
    }
    if (lyricsStudioOpen) {
        dev.sparkynox.sparkytube.lunokit.lyrics.LyricsStudioDialog(onDismiss = { lyricsStudioOpen = false })
    }
}

private fun fmtSpeed(s: Float) = if (s == s.toInt().toFloat()) "${s.toInt()}x" else "${s}x"

@Composable
private fun SheetDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        thickness = 0.8.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
    )
}

@Composable
private fun Row0(res: Int, tint: androidx.compose.ui.graphics.Color, label: String, value: String?, chevron: Boolean = false, onClick: () -> Unit) {
    SettingRow(
        icon = { ResIcon(res, tint, 19.dp) }, label = label,
        trailing = {
            if (value != null) {
                Text(
                    value,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (chevron) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    null,
                    Modifier.padding(start = 2.dp).size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        onClick = onClick,
    )
}

@Composable
private fun SettingRow(icon: @Composable () -> Unit, label: String, trailing: @Composable () -> Unit = {}, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val border = sparkyCardBorder()
        val ring = if (border != null) Modifier.border(border, androidx.compose.foundation.shape.RoundedCornerShape(10.dp)) else Modifier
        androidx.compose.foundation.layout.Box(ring) {
            ShapedIconBox(34.dp, MaterialTheme.colorScheme.secondaryContainer) { icon() }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            Modifier.weight(1f).padding(end = 8.dp),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing()
    }
}

@Composable
private fun ChoiceRow(label: String, selected: Boolean, subtitle: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label, style = MaterialTheme.typography.bodyLarge,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (selected) Icon(Icons.Filled.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun AmbientSlider(label: String, value: Int, range: IntRange, unit: String, onChange: (Int) -> Unit) {
    var v by remember { mutableFloatStateOf(value.toFloat()) }
    Column(Modifier.padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Text("${v.toInt()}$unit", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = v,
            onValueChange = { v = it; onChange(it.toInt()) },
            onValueChangeFinished = { AmbientPrefs.save() },
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}
