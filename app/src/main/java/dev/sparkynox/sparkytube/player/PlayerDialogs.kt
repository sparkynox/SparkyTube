package dev.sparkynox.sparkytube.player

import android.app.AlertDialog
import android.content.Context
import dev.sparkynox.sparkytube.download.ThumbnailDownloader
import dev.sparkynox.sparkytube.download.VideoDownloader
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.telemetry.Telemetry

/**
 * Reusable player picker dialogs extracted from MainActivity (speed, quality, audio dub, download).
 */
object PlayerDialogs {

    fun showSpeedPicker(
        context: Context,
        speeds: FloatArray,
        currentSpeed: Float,
        formatLabel: (Float) -> String,
        onPicked: (Float) -> Unit,
    ) {
        val labels = speeds.map { if (it == 1f) "Normal" else formatLabel(it) }.toTypedArray()
        val current = speeds.indexOfFirst { it == currentSpeed }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Playback speed")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                onPicked(speeds[which])
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showQualityPicker(
        context: Context,
        qualities: List<StreamExtractor.QualityOption>,
        currentQualityLabel: String,
        onPicked: (Int) -> Unit,
    ) {
        if (qualities.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("Video quality")
                .setMessage("No quality options available for this video yet — try again once playback has started.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = qualities.map { StreamExtractor.formatQualityLabel(it.label, it.resolutionValue) }.toTypedArray()
        val currentIndex = qualities.indexOfFirst { it.label == currentQualityLabel }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Video quality")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                onPicked(which)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showAudioTrackPicker(
        context: Context,
        tracks: List<StreamExtractor.AudioTrackOption>,
        currentLabel: String,
        onPicked: (StreamExtractor.AudioTrackOption) -> Unit,
    ) {
        if (tracks.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("Audio track")
                .setMessage("This video only has one audio track available.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = tracks.map { it.label }.toTypedArray()
        val currentIndex = tracks.indexOfFirst { it.label == currentLabel }.coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("Audio track")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                tracks.getOrNull(which)?.let(onPicked)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showDownloadQualityPicker(
        context: Context,
        qualities: List<StreamExtractor.QualityOption>,
        audios: List<StreamExtractor.DownloadAudioOption>,
        title: String,
        videoId: String?,
        onPickAudioOnly: () -> Unit,
    ) {
        Telemetry.count(context, "download_menu")
        if (qualities.isEmpty()) {
            AlertDialog.Builder(context)
                .setTitle("No download available")
                .setMessage("Couldn't find a downloadable stream for this video.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        val labels = (
            qualities.map { StreamExtractor.formatQualityLabel(it.label, it.resolutionValue) } +
                (if (audios.isNotEmpty()) listOf("Audio only…") else emptyList()) +
                "Thumbnail (image)"
            ).toTypedArray()

        AlertDialog.Builder(context)
            .setTitle("Download quality")
            .setItems(labels) { _, which ->
                if (which == labels.size - 1) {
                    videoId?.let { ThumbnailDownloader.save(context, it, title) }
                    return@setItems
                }
                if (which >= qualities.size) {
                    onPickAudioOnly()
                    return@setItems
                }
                val chosen = qualities[which]
                VideoDownloader.downloadVideo(context, chosen.url, chosen.audioUrl, title, chosen.label, videoId)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
