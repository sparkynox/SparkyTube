package dev.sparkynox.sparkytube.privacy

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.logs.LogRecorder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Session-only Incognito Mode.
 * Never persisted to SharedPreferences: restarting the app ALWAYS turns it OFF and wipes
 * every temporary record created during Incognito without touching any real saved data.
 */
object IncognitoMode {
    private const val TAG = "Incognito"
    const val BLOCKED_TOAST = "Disabled in Incognito mode"

    var enabled by mutableStateOf(false)
        private set

    // Temporary in-memory stores used ONLY while Incognito is active.
    private val tempPositions = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val tempProgress = ConcurrentHashMap<String, Int>()
    private val tempWatched = Collections.synchronizedSet(HashSet<String>())
    private val tempSearches = CopyOnWriteArrayList<String>()
    private val tempAgeRestricted = Collections.synchronizedSet(HashSet<String>())

    fun toggle(): Boolean {
        set(!enabled)
        return enabled
    }

    fun set(on: Boolean) {
        if (enabled == on) return
        enabled = on
        dev.sparkynox.sparkytube.history.WebViewHistoryFallback.cancel()
        dev.sparkynox.sparkytube.history.InnerTubeHistory.clearSeeded()
        if (!on) {
            clearSessionData()
        } else {
            LogRecorder.i(TAG, "Incognito mode ON (session-only; real data untouched)")
        }
    }

    fun clearSessionData() {
        tempPositions.clear()
        tempProgress.clear()
        synchronized(tempWatched) { tempWatched.clear() }
        tempSearches.clear()
        synchronized(tempAgeRestricted) { tempAgeRestricted.clear() }
        LogRecorder.i(TAG, "Incognito session data cleared")
    }

    // ── Temporary Watch History helpers ──────────────────────────────────────
    fun saveTempPosition(videoId: String, positionMs: Long, durationMs: Long, pct: Int, markWatched: Boolean, clearResume: Boolean) {
        if (markWatched) tempWatched.add(videoId)
        tempProgress[videoId] = pct
        if (clearResume) tempPositions.remove(videoId) else tempPositions[videoId] = positionMs to durationMs
    }

    fun getTempPosition(videoId: String): Long? = tempPositions[videoId]?.first?.takeIf { it > 0L }
    fun getTempProgress(videoId: String): Int = tempProgress[videoId] ?: 0
    fun isTempWatched(videoId: String): Boolean = synchronized(tempWatched) { videoId in tempWatched }
    fun clearTempPosition(videoId: String) { tempPositions.remove(videoId) }

    // ── Temporary Search History helpers ─────────────────────────────────────
    fun recentTempSearches(): List<String> = tempSearches.toList()
    fun rememberTempSearch(q: String) {
        val next = (listOf(q) + tempSearches.filter { !it.equals(q, true) }).take(15)
        tempSearches.clear()
        tempSearches.addAll(next)
    }
    fun forgetTempSearch(q: String) { tempSearches.removeAll { it == q } }
    fun clearTempSearches() { tempSearches.clear() }

    // ── Temporary Age-Restricted helpers ─────────────────────────────────────
    fun markTempAge(videoId: String) { tempAgeRestricted.add(videoId) }
    fun hasTempAge(videoId: String): Boolean = synchronized(tempAgeRestricted) { videoId in tempAgeRestricted }
}
