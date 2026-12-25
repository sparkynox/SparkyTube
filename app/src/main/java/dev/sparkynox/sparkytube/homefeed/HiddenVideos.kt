package dev.sparkynox.sparkytube.homefeed

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateListOf

// Videos marked "Not interested" and channels marked "Don't recommend channel".
// Persisted locally so they stay hidden after app restarts and even when YouTube ignores feedback.
object HiddenVideos {
    private const val PREFS_NAME = "sparky_hidden_videos"
    private const val KEY_VIDEOS = "video_ids"
    private const val KEY_CHANNELS = "channel_ids"
    private const val MAX_VIDEOS = 2000
    private const val MAX_CHANNELS = 500

    val ids = mutableStateListOf<String>()
    val channelIds = mutableStateListOf<String>()

    @Volatile private var sp: SharedPreferences? = null
    @Volatile private var loaded = false

    fun init(context: Context) {
        if (sp == null) sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = sp ?: return
            val savedVideos = prefs.getString(KEY_VIDEOS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }
            val savedChannels = prefs.getString(KEY_CHANNELS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }
            if (ids.isEmpty() && savedVideos.isNotEmpty()) ids.addAll(savedVideos)
            if (channelIds.isEmpty() && savedChannels.isNotEmpty()) channelIds.addAll(savedChannels)
            loaded = true
        }
    }

    fun hideVideo(context: Context?, videoId: String) {
        if (videoId.isBlank()) return
        context?.let { init(it) }
        val snapshot = synchronized(this) {
            if (!ids.contains(videoId)) {
                ids.add(videoId)
                while (ids.size > MAX_VIDEOS) ids.removeAt(0)
            }
            ids.joinToString(",")
        }
        sp?.edit()?.putString(KEY_VIDEOS, snapshot)?.apply()
    }

    fun hideChannel(context: Context?, channelId: String) {
        if (channelId.isBlank()) return
        context?.let { init(it) }
        val snapshot = synchronized(this) {
            if (!channelIds.contains(channelId)) {
                channelIds.add(channelId)
                while (channelIds.size > MAX_CHANNELS) channelIds.removeAt(0)
            }
            channelIds.joinToString(",")
        }
        sp?.edit()?.putString(KEY_CHANNELS, snapshot)?.apply()
    }

    fun isHidden(item: HomeFeedItem): Boolean {
        val vid = item.videoId
        val ch = item.channelId
        if (vid != null && vid in ids) return true
        if (ch != null && ch in channelIds) return true
        return false
    }

    fun visible(items: List<HomeFeedItem>): List<HomeFeedItem> {
        if (ids.isEmpty() && channelIds.isEmpty()) return items
        return items.mapNotNull { item ->
            val ss = item.shortsShelf
            if (ss != null) {
                val filtered = ss.filterNot { isHidden(it) }
                return@mapNotNull if (filtered.isEmpty()) null else item.copy(shortsShelf = filtered)
            }
            val sh = item.shelf
            if (sh != null) {
                val filtered = sh.items.filterNot { isHidden(it) }
                return@mapNotNull if (filtered.isEmpty()) null else item.copy(shelf = sh.copy(items = filtered))
            }
            val post = item.post
            if (post != null && post.channelId != null && post.channelId in channelIds) return@mapNotNull null
            if (isHidden(item)) null else item
        }
    }
}
