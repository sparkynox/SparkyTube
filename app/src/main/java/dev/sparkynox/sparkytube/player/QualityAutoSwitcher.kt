package dev.sparkynox.sparkytube.player

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.NativeNet
import dev.sparkynox.sparkytube.settings.SettingsPrefs

/**
 * Stateful Smart Auto quality controller extracted from MainActivity.
 * Steps quality down quickly when stalling on slow networks and upgrades smoothly
 * (capped at 360p) only after sustained headroom.
 */
class QualityAutoSwitcher {

    var bufferingSinceMs: Long = 0L
    var lastSwitchAt: Long = 0L
    var lastDowngradeAt: Long = 0L
    var stableFastSinceMs: Long = 0L
    var stableCandidateRes: Int = 0
    private var upgradeBlockedUntilMs: Long = 0L
    private var upgradeFailCount: Int = 0

    fun reset() {
        bufferingSinceMs = 0L
        lastDowngradeAt = 0L
        stableFastSinceMs = 0L
        stableCandidateRes = 0
        upgradeBlockedUntilMs = 0L
        upgradeFailCount = 0
    }

    fun onBufferingChanged(isBuffering: Boolean) {
        if (isBuffering) {
            if (bufferingSinceMs == 0L) bufferingSinceMs = SystemClock.elapsedRealtime()
            stableFastSinceMs = 0L
            stableCandidateRes = 0
        } else {
            bufferingSinceMs = 0L
        }
    }

    fun notePreparing(atMs: Long) {
        bufferingSinceMs = atMs
    }

    fun noteSmartFailure(isUpgrade: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        lastSwitchAt = now
        stableFastSinceMs = 0L
        stableCandidateRes = 0
        if (isUpgrade) {
            upgradeFailCount++
            upgradeBlockedUntilMs = now + minOf(60_000L * upgradeFailCount, 180_000L)
        }
    }

    fun noteSmartSuccess(isUpgrade: Boolean = false) {
        if (isUpgrade) {
            upgradeFailCount = 0
            upgradeBlockedUntilMs = 0L
        }
    }

    fun noteUpgradeDowngrade() {
        lastSwitchAt = SystemClock.elapsedRealtime()
        lastDowngradeAt = lastSwitchAt
        stableFastSinceMs = 0L
        stableCandidateRes = 0
        bufferingSinceMs = lastSwitchAt
    }

    fun maybeDowngrade(
        context: Context,
        controller: MediaController?,
        qualities: List<StreamExtractor.QualityOption>,
        currentQualityLabel: String,
        userPickedQuality: Boolean,
        isNativePlaybackActive: Boolean,
        isLiveStream: Boolean,
        isResolving: Boolean,
        userInitiatedPause: Boolean,
        applyQuality: (index: Int, fromSmartAuto: Boolean) -> Unit,
    ) {
        if (!SettingsPrefs.isAutoQualitySwitchEnabled(context)) return
        if (userPickedQuality || !isNativePlaybackActive || isLiveStream || isResolving) return
        val c = controller ?: return
        if (!c.playWhenReady || userInitiatedPause || qualities.size <= 1) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastSwitchAt < 6_000L) return

        val curIdx = qualities.indexOfFirst { it.label == currentQualityLabel }
        if (curIdx < 0) return
        val cur = qualities[curIdx]
        val lowerCandidates = qualities.filter { it.resolutionValue in 1 until cur.resolutionValue }
        if (lowerCandidates.isEmpty()) return

        val bps = NativeNet.bytesPerSecond()
        val stalledMs = if (c.playbackState == Player.STATE_BUFFERING && bufferingSinceMs > 0L) now - bufferingSinceMs else 0L
        val neededBps = StreamExtractor.minBytesPerSecFor(cur.resolutionValue)
        val tooSlowForRes = bps > 0 && neededBps > 0 && bps < (neededBps * 7 / 10)
        val stalledTooLong = stalledMs >= (if (cur.resolutionValue >= 720) 3_500L else if (bps <= 0L) 7_500L else 5_000L)

        if (!stalledTooLong && !(tooSlowForRes && stalledMs >= 1_500L)) return

        val smartTarget = StreamExtractor.preferredQualityTarget()
        val next = (if (bps > 0) lowerCandidates.filter { it.resolutionValue <= smartTarget } else emptyList())
            .maxWithOrNull(compareBy<StreamExtractor.QualityOption> { it.resolutionValue }.thenBy { it.audioUrl == null })
            ?: lowerCandidates.maxWithOrNull(compareBy<StreamExtractor.QualityOption> { it.resolutionValue }.thenBy { it.audioUrl == null })
            ?: return
        val nextIdx = qualities.indexOf(next)
        if (nextIdx < 0) return

        lastSwitchAt = now
        lastDowngradeAt = now
        stableFastSinceMs = 0L
        stableCandidateRes = 0
        bufferingSinceMs = now
        LogRecorder.i("SmartAuto", "downgrade ${cur.label} -> ${next.label} (stalled=${stalledMs}ms, speed=${bps / 1024} KB/s)")
        // Toast is emitted by MainActivity only after the switch actually succeeds.
        applyQuality(nextIdx, true)
    }

    fun maybeUpgrade(
        context: Context,
        controller: MediaController?,
        qualities: List<StreamExtractor.QualityOption>,
        currentQualityLabel: String,
        userPickedQuality: Boolean,
        isNativePlaybackActive: Boolean,
        isLiveStream: Boolean,
        isResolving: Boolean,
        userInitiatedPause: Boolean,
        applyQuality: (index: Int, fromSmartAuto: Boolean) -> Unit,
    ) {
        if (!SettingsPrefs.isAutoQualitySwitchEnabled(context) ||
            userPickedQuality || !isNativePlaybackActive || isLiveStream || isResolving ||
            SettingsPrefs.isDataSaverEnabled(context) ||
            PlaybackService.isSeamlessBlocked()
        ) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }
        val c = controller ?: return
        if (c.playbackState != Player.STATE_READY || !c.playWhenReady || userInitiatedPause || c.playerError != null) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }
        if (qualities.size <= 1) return

        val now = SystemClock.elapsedRealtime()
        if (now < upgradeBlockedUntilMs) return
        if (now - lastSwitchAt < 10_000L) return
        if (lastDowngradeAt > 0L && now - lastDowngradeAt < 30_000L) return

        val bufferedAheadMs = (c.bufferedPosition - c.currentPosition).coerceAtLeast(0L)
        if (bufferedAheadMs < 4_000L) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }

        val curIdx = qualities.indexOfFirst { it.label == currentQualityLabel }
        if (curIdx < 0) return
        val cur = qualities[curIdx]
        if (cur.resolutionValue >= 360) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }

        val bps = NativeNet.bytesPerSecond()
        if (bps <= 0L) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }

        val candidate = qualities
            .filter { it.resolutionValue in (cur.resolutionValue + 1)..360 }
            .filter { bps >= StreamExtractor.minBytesPerSecFor(it.resolutionValue) * 135 / 100 }
            .maxWithOrNull(compareBy<StreamExtractor.QualityOption> { it.resolutionValue }.thenBy { it.audioUrl == null })
        if (candidate == null) {
            stableFastSinceMs = 0L
            stableCandidateRes = 0
            return
        }

        if (stableFastSinceMs == 0L || stableCandidateRes == 0) {
            stableFastSinceMs = now
            stableCandidateRes = candidate.resolutionValue
            return
        }
        val targetRes = minOf(candidate.resolutionValue, stableCandidateRes)
        stableCandidateRes = targetRes
        val stableMs = now - stableFastSinceMs
        if (stableMs < 8_000L) return

        val next = qualities
            .filter { it.resolutionValue == targetRes }
            .maxByOrNull { it.audioUrl == null }
            ?: return
        val nextIdx = qualities.indexOf(next)
        if (nextIdx < 0) return

        lastSwitchAt = now
        stableFastSinceMs = 0L
        stableCandidateRes = 0
        LogRecorder.i("SmartAuto", "upgrade ${cur.label} -> ${next.label} (stable=${stableMs}ms, speed=${bps / 1024} KB/s)")
        // Toast is emitted by MainActivity only after the switch actually succeeds.
        applyQuality(nextIdx, true)
    }
}
