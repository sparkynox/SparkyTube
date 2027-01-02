package dev.sparkynox.sparkytube.player

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.common.MimeTypes
import dev.sparkynox.sparkytube.settings.SettingsPrefs

/**
 * Hardware video decoder & budget-SoC helpers used by ExoPlayer, LazyLuno, and NewPipe
 * so low-end phones (e.g. Helio A22 / Redmi 6A) avoid software AV1/VP9 decoding and frame drops.
 */
object VideoCodecHelper {

    @Volatile private var hwAvcCached: Boolean? = null
    @Volatile private var hwVp9Cached: Boolean? = null
    @Volatile private var hwAv1Cached: Boolean? = null

    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (info.isSoftwareOnly) return true
            if (info.isHardwareAccelerated) return false
        }
        val n = info.name.lowercase()
        return n.startsWith("omx.google.") ||
            n.startsWith("c2.android.") ||
            n.startsWith("omx.ffmpeg.") ||
            n.contains(".sw.") ||
            n.contains("software")
    }

    private fun hasHardwareDecoder(mime: String): Boolean = runCatching {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        list.codecInfos.any { info ->
            !info.isEncoder &&
                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                !isSoftwareCodec(info)
        }
    }.getOrDefault(false)

    fun hasHwAvc(): Boolean = hwAvcCached ?: hasHardwareDecoder(MimeTypes.VIDEO_H264).also { hwAvcCached = it }
    fun hasHwVp9(): Boolean = hwVp9Cached ?: hasHardwareDecoder(MimeTypes.VIDEO_VP9).also { hwVp9Cached = it }
    fun hasHwAv1(): Boolean = hwAv1Cached ?: hasHardwareDecoder(MimeTypes.VIDEO_AV1).also { hwAv1Cached = it }

    /**
     * Older MediaTek OMX decoders (API <= 29, e.g. Helio A22 / Redmi 6A) can pace frames worse
     * with forced async MediaCodec queueing; keep Media3's default sync queueing on them.
     */
    fun isLegacyMediaTek(): Boolean {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.Q) return false
        val hw = "${Build.HARDWARE} ${Build.BOARD} ${Build.MANUFACTURER}".lowercase()
        return hw.contains("mt6") || hw.contains("mt8") || hw.contains("mediatek") || hw.contains("helio")
    }

    /**
     * True when the device should prefer 30fps over 60fps and H.264 over VP9/AV1 at the same resolution.
     */
    fun preferSmoothLowRam(ctx: Context?): Boolean =
        ctx != null && SettingsPrefs.isLowRamHardware(ctx)

    /**
     * Scores a video stream's codec for smooth hardware playback:
     * H.264 (avc1) always wins on budget phones; software AV1/VP9 are ranked below everything else
     * because decoding them on Cortex-A53 CPUs causes heavy video lag.
     */
    fun codecScore(ctx: Context?, mime: String?, codec: String?): Int {
        val m = mime.orEmpty().lowercase()
        val c = codec.orEmpty().lowercase()
        val isAv1 = c.startsWith("av01") || c.startsWith("av1") || m.contains("av01") || m.contains("video/av1")
        val isVp9 = c.startsWith("vp9") || c.startsWith("vp09") || m.contains("vp9") || m.contains("vp09")
        val isAvc = c.startsWith("avc") || c.startsWith("h264") || m.contains("avc") || m.contains("h264")
        val lowRam = preferSmoothLowRam(ctx)

        return when {
            isAvc -> if (hasHwAvc()) 4 else 2
            isVp9 -> when {
                hasHwVp9() -> if (lowRam) 2 else 3
                else -> 0
            }
            isAv1 -> when {
                hasHwAv1() -> if (lowRam) 1 else 2
                else -> -2
            }
            // Unknown container (e.g. generic video/mp4 with missing codec string) stays neutral.
            else -> 1
        }
    }

    /** Preferred video MIME order for ExoPlayer's TrackSelector (e.g. HLS adaptive playlists). */
    fun preferredMimeOrder(ctx: Context?): Array<String> {
        val mimes = ArrayList<String>(3)
        if (hasHwAvc() || preferSmoothLowRam(ctx)) {
            mimes += MimeTypes.VIDEO_H264
        }
        if (hasHwVp9()) {
            mimes += MimeTypes.VIDEO_VP9
        }
        if (hasHwAv1()) {
            mimes += MimeTypes.VIDEO_AV1
        }
        if (mimes.isEmpty()) {
            mimes += MimeTypes.VIDEO_H264
            mimes += MimeTypes.VIDEO_VP9
        }
        return mimes.toTypedArray()
    }
}
