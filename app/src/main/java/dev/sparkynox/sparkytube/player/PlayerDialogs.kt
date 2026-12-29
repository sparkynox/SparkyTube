package dev.sparkynox.sparkytube.player

import android.app.Activity
import android.view.ViewGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.download.ThumbnailDownloader
import dev.sparkynox.sparkytube.download.VideoDownloader
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import dev.sparkynox.sparkytube.telemetry.Telemetry
import dev.sparkynox.sparkytube.ui.SparkyTheme

/**
 * Material 3 Compose bottom-sheet pickers (using SparkyTube's LunoSheet & SparkyTheme)
 * replacing legacy AlertDialog pickers for speed, quality, audio tracks, and downloads.
 */
object PlayerDialogs {

    private fun showComposeSheet(
        context: android.content.Context,
        content: @Composable (dismiss: () -> Unit) -> Unit,
    ) {
        val activity = context as? Activity ?: return
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val composeView = ComposeView(activity)
        var dismissed = false
        val dismiss = {
            if (!dismissed) {
                dismissed = true
                root.removeView(composeView)
            }
        }
        composeView.setContent {
            SparkyTheme(fill = false, background = false) {
                LunoSheet(onDismissRequest = dismiss) {
                    content(dismiss)
                }
            }
        }
        root.addView(
            composeView,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
    }

    @Composable
    private fun SheetHeader(title: String, subtitle: String? = null) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun SheetChoiceRow(
        label: String,
        selected: Boolean = false,
        subtitle: String? = null,
        onClick: () -> Unit,
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (selected) {
                Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
    }

    fun showSpeedPicker(
        context: android.content.Context,
        speeds: FloatArray,
        currentSpeed: Float,
        formatLabel: (Float) -> String,
        onPicked: (Float) -> Unit,
    ) {
        showComposeSheet(context) { dismiss ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
                SheetHeader("Playback speed")
                speeds.forEach { s ->
                    val label = if (s == 1f) "Normal (1x)" else formatLabel(s)
                    SheetChoiceRow(label, selected = s == currentSpeed) {
                        onPicked(s)
                        dismiss()
                    }
                }
            }
        }
    }

    fun showQualityPicker(
        context: android.content.Context,
        qualities: List<StreamExtractor.QualityOption>,
        currentQualityLabel: String,
        onPicked: (Int) -> Unit,
    ) {
        showComposeSheet(context) { dismiss ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
                SheetHeader("Video quality")
                if (qualities.isEmpty()) {
                    Text(
                        "No quality options available for this video yet — try again once playback has started.",
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val currentIndex = qualities.indexOfFirst { it.label == currentQualityLabel }
                    qualities.forEachIndexed { idx, q ->
                        SheetChoiceRow(
                            StreamExtractor.formatQualityLabel(q.label, q.resolutionValue),
                            selected = idx == currentIndex,
                            subtitle = if (q.audioUrl != null) "Adaptive (video + audio)" else "Muxed MP4",
                        ) {
                            onPicked(idx)
                            dismiss()
                        }
                    }
                }
            }
        }
    }

    fun showHlsQualityPicker(
        context: android.content.Context,
        options: List<Pair<String, Int>>,
        currentLabel: String,
        onPicked: (Int) -> Unit,
    ) {
        showComposeSheet(context) { dismiss ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
                SheetHeader("Video quality")
                if (options.isEmpty()) {
                    Text(
                        "No quality options available for this video yet — try again once playback has started.",
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    options.forEachIndexed { idx, (label, height) ->
                        val selected = label == currentLabel || (label == "Auto" && currentLabel.startsWith("Auto"))
                        SheetChoiceRow(
                            label = label,
                            selected = selected,
                            subtitle = if (height <= 0) "Adaptive HLS" else "HLS stream",
                        ) {
                            onPicked(height)
                            dismiss()
                        }
                    }
                }
            }
        }
    }

    fun showAudioTrackPicker(
        context: android.content.Context,
        tracks: List<StreamExtractor.AudioTrackOption>,
        currentLabel: String,
        onPicked: (StreamExtractor.AudioTrackOption) -> Unit,
    ) {
        showComposeSheet(context) { dismiss ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
                SheetHeader("Audio track")
                if (tracks.isEmpty()) {
                    Text(
                        "This video only has one audio track available.",
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    tracks.forEach { t ->
                        SheetChoiceRow(
                            t.label,
                            selected = t.label == currentLabel,
                            subtitle = if (t.isOriginal) "Original" else null,
                        ) {
                            onPicked(t)
                            dismiss()
                        }
                    }
                }
            }
        }
    }

    fun showDownloadQualityPicker(
        context: android.content.Context,
        qualities: List<StreamExtractor.QualityOption>,
        audios: List<StreamExtractor.DownloadAudioOption>,
        title: String,
        videoId: String?,
        onPickAudioOnly: () -> Unit,
    ) {
        Telemetry.count(context, "download_menu")
        showComposeSheet(context) { dismiss ->
            Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp).verticalScroll(rememberScrollState())) {
                SheetHeader("Download", subtitle = title.takeIf { it.isNotBlank() })
                if (qualities.isEmpty()) {
                    Text(
                        "Couldn't find a downloadable stream for this video.",
                        Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    qualities.forEach { q ->
                        SheetChoiceRow(
                            StreamExtractor.formatQualityLabel(q.label, q.resolutionValue),
                            subtitle = if (q.audioUrl != null) "MP4 (muxed with audio)" else "MP4 direct",
                        ) {
                            dismiss()
                            VideoDownloader.downloadVideo(context, q.url, q.audioUrl, title, q.label, videoId)
                        }
                    }
                    if (audios.isNotEmpty()) {
                        SheetChoiceRow("Audio only…", subtitle = "MP3 / M4A options") {
                            dismiss()
                            onPickAudioOnly()
                        }
                    }
                    SheetChoiceRow("Thumbnail (image)", subtitle = "Save HD cover") {
                        dismiss()
                        videoId?.let { ThumbnailDownloader.save(context, it, title) }
                    }
                }
            }
        }
    }
}
