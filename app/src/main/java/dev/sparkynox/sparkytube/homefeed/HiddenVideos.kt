package dev.sparkynox.sparkytube.homefeed

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.plugins.api.PluginHooks

// Videos marked "Not interested", channels marked "Don't recommend channel",
// custom muted keywords, built-in AI brainrot / slop filtering, and community AiSList channel blocking.
// Persisted locally so they stay hidden after app restarts and even when YouTube ignores feedback.
object HiddenVideos {
    private const val PREFS_NAME = "sparky_hidden_videos"
    private const val KEY_VIDEOS = "video_ids"
    private const val KEY_CHANNELS = "channel_ids"
    private const val KEY_CHANNEL_NAMES = "channel_names"
    private const val KEY_MUTED_WORDS = "muted_words"
    private const val KEY_BRAINROT_ON = "brainrot_filter_on"
    private const val MAX_VIDEOS = 2000
    private const val MAX_CHANNELS = 500
    private const val MAX_WORDS = 200

    val ids = mutableStateListOf<String>()
    val channelIds = mutableStateListOf<String>()
    val channelNames = mutableStateListOf<String>()
    val mutedWords = mutableStateListOf<String>()

    @Volatile private var sp: SharedPreferences? = null
    @Volatile private var loaded = false
    var brainrotFilterEnabled by mutableStateOf(true)
        private set

    // Curated AI-brainrot / slop terms. Kept specific so normal AI/tech/coding videos are never hidden.
    private val brainrotPhrases = listOf(
        "italian brainrot",
        "brainrot",
        "brain rot",
        "ai brainrot",
        "ai slop",
        "ai cat story",
        "ai kitten",
        "ai baby podcast",
        "ai talking baby",
        "ai fruit cutting",
        "ai glass cutting",
        "ai rescue cat",
        "sad cat ai",
        "ai storytime",
        "skibidi",
        "tung tung",
        "tralalero",
        "bombardino",
        "bombardiro",
        "crocodilo",
        "ballerina cappuccina",
        "lirili larila",
        "brr brr patapim",
        "chimpanzini bananini",
        "cappuccino assassino",
        "trippi troppi",
        "boneca ambalabu",
        "sprunki",
        "cocomelon",
        "lankybox",
        "elsagate",
        "elsa gate",
        "sigma edit",
        "fanum tax",
        "gyatt",
        "only in ohio",
        "ohio meme",
        "rizzler",
        "monster school",
        "garten of banban",
        "rainbow friends",
        "huggy wuggy",
        "siren head",
        "scary teacher",
        "weird ai video",
        "ai animal story",
        "meow meow sad",
        "1000 degree knife",
        "#brainrot",
        "#aibrainrot",
        "#italianbrainrot",
        "#aislop",
        "#skibidi",
        "#sprunki",
        "#aicat",
        "#aistory",
        "#aiart",
        "#aigenerated",
        "#gyatt",
        "#rizzler",
    )

    fun init(context: Context) {
        AiSlopBlocklist.init(context)
        if (sp == null) sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val prefs = sp ?: return
            val savedVideos = prefs.getString(KEY_VIDEOS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }
            val savedChannels = prefs.getString(KEY_CHANNELS, "").orEmpty()
                .split(',').filter { it.isNotBlank() }
            val savedNames = prefs.getString(KEY_CHANNEL_NAMES, "").orEmpty()
                .split('\n').map { it.trim().lowercase() }.filter { it.isNotBlank() }
            val savedWords = prefs.getString(KEY_MUTED_WORDS, "").orEmpty()
                .split('\n').map { it.trim().lowercase() }.filter { it.isNotBlank() }
            brainrotFilterEnabled = prefs.getBoolean(KEY_BRAINROT_ON, true)
            if (ids.isEmpty() && savedVideos.isNotEmpty()) ids.addAll(savedVideos)
            if (channelIds.isEmpty() && savedChannels.isNotEmpty()) channelIds.addAll(savedChannels)
            if (channelNames.isEmpty() && savedNames.isNotEmpty()) channelNames.addAll(savedNames)
            if (mutedWords.isEmpty() && savedWords.isNotEmpty()) mutedWords.addAll(savedWords)
            loaded = true
        }
    }

    fun setBrainrotFilter(context: Context, enabled: Boolean) {
        init(context)
        brainrotFilterEnabled = enabled
        sp?.edit()?.putBoolean(KEY_BRAINROT_ON, enabled)?.apply()
    }

    fun setMutedWords(context: Context, words: List<String>) {
        init(context)
        val clean = words.map { it.trim().lowercase() }.filter { it.isNotBlank() }.distinct().take(MAX_WORDS)
        val snapshot = synchronized(this) {
            mutedWords.clear()
            mutedWords.addAll(clean)
            mutedWords.joinToString("\n")
        }
        sp?.edit()?.putString(KEY_MUTED_WORDS, snapshot)?.apply()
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

    fun hideChannel(context: Context?, channelId: String, channelName: String? = null) {
        context?.let { init(it) }
        if (channelId.isNotBlank()) {
            val snapshot = synchronized(this) {
                if (!channelIds.contains(channelId)) {
                    channelIds.add(channelId)
                    while (channelIds.size > MAX_CHANNELS) channelIds.removeAt(0)
                }
                channelIds.joinToString(",")
            }
            sp?.edit()?.putString(KEY_CHANNELS, snapshot)?.apply()
        }
        val normName = channelName?.trim()?.lowercase()?.takeIf { it.length >= 2 }
        if (normName != null) {
            val nameSnapshot = synchronized(this) {
                if (!channelNames.contains(normName)) {
                    channelNames.add(normName)
                    while (channelNames.size > MAX_CHANNELS) channelNames.removeAt(0)
                }
                channelNames.joinToString("\n")
            }
            sp?.edit()?.putString(KEY_CHANNEL_NAMES, nameSnapshot)?.apply()
        }
    }

    private fun matchesText(title: String, channel: String): Boolean {
        val hay = (title + " " + channel).lowercase()
        val chLow = channel.trim().lowercase()
        val ui = dev.sparkynox.sparkytube.settings.UiPrefs
        if (brainrotFilterEnabled) {
            if (brainrotPhrases.any { hay.contains(it) }) return true
        }
        if (ui.hideMusic) {
            if (chLow.endsWith(" - topic") || chLow.contains("vevo")) return true
            if (musicMarkers.any { hay.contains(it) }) return true
        }
        if (ui.hideMovies) {
            if (movieMarkers.any { hay.contains(it) }) return true
        }
        if (mutedWords.isNotEmpty() && mutedWords.any { hay.contains(it) }) return true
        return false
    }

    private val musicMarkers = listOf(
        "official music video",
        "official video",
        "official audio",
        "official lyric",
        "lyric video",
        "lyrics video",
        "audio only",
        "full song",
        "full audio",
        "audio jukebox",
        "jukebox",
        "music video",
        "slowed + reverb",
        "slowed and reverb",
        "dj mix",
        "mashup",
        "phonk",
        "lofi hip hop",
        "lo-fi beats",
        "#musicvideo",
        "#officialvideo",
        "#song",
    )

    private val movieMarkers = listOf(
        "full movie",
        "full film",
        "full hindi movie",
        "south movie",
        "dubbed movie",
        "hindi dubbed",
        "hollywood movie",
        "bollywood movie",
        "official trailer",
        "teaser trailer",
        "movie trailer",
        "film trailer",
        "movie clip",
        "movie scene",
        "movie explained",
        "ending explained",
        "web series full",
        "full episode",
        "#fullmovie",
        "#trailer",
    )

    fun reload(context: Context) {
        loaded = false
        synchronized(this) {
            ids.clear()
            channelIds.clear()
            channelNames.clear()
            mutedWords.clear()
        }
        init(context)
    }

    fun isHidden(item: HomeFeedItem): Boolean {
        val ui = dev.sparkynox.sparkytube.settings.UiPrefs
        if (ui.hideShorts && (item.isShort || item.shortsShelf != null)) return true
        if (ui.hideMembersOnly && item.membersOnly) return true
        if (ui.hideLive && item.durationText.equals("LIVE", ignoreCase = true)) return true
        if (ui.hideMixes && (item.title.startsWith("Mix -", ignoreCase = true) ||
                item.title.startsWith("Mix –", ignoreCase = true) ||
                (item.playlistId != null && item.playlistId.startsWith("RD")))) return true
        val vid = item.videoId
        val ch = item.channelId
        val chName = item.channelName.trim().lowercase()
        if (vid != null && vid in ids) return true
        if (ch != null && ch in channelIds) return true
        if (brainrotFilterEnabled && AiSlopBlocklist.isBlocked(ch)) return true
        if (chName.isNotEmpty() && chName in channelNames) return true
        if (PluginHooks.isChannelBlocked(ch, item.channelName, null)) return true
        if (matchesText(item.title, item.channelName)) return true
        return false
    }

    fun visible(items: List<HomeFeedItem>, applyPlugins: Boolean = true): List<HomeFeedItem> {
        @Suppress("UNUSED_VARIABLE") val rev = PluginHooks.dataRevision
        val ui = dev.sparkynox.sparkytube.settings.UiPrefs
        val hideActive = ui.hideShorts || ui.hideMembersOnly || ui.hideLive || ui.hideMixes || ui.hideMusic || ui.hideMovies
        val aiActive = brainrotFilterEnabled && AiSlopBlocklist.enabled && AiSlopBlocklist.blockedCount > 0
        val pluginChActive = PluginHooks.hasChannelFilters()
        val localActive = hideActive || brainrotFilterEnabled || aiActive || pluginChActive ||
            ids.isNotEmpty() || channelIds.isNotEmpty() || channelNames.isNotEmpty() || mutedWords.isNotEmpty()
        val filtered = if (!localActive) items else items.mapNotNull { item ->
            val ss = item.shortsShelf
            if (ss != null) {
                if (ui.hideShorts) return@mapNotNull null
                val keep = ss.filterNot { isHidden(it) }
                return@mapNotNull if (keep.isEmpty()) null else item.copy(shortsShelf = keep)
            }
            val sh = item.shelf
            if (sh != null) {
                val keep = sh.items.filterNot { isHidden(it) }
                return@mapNotNull if (keep.isEmpty()) null else item.copy(shelf = sh.copy(items = keep))
            }
            val post = item.post
            if (post != null) {
                if (post.channelId != null && (post.channelId in channelIds || (brainrotFilterEnabled && AiSlopBlocklist.isBlocked(post.channelId)))) {
                    return@mapNotNull null
                }
                val author = post.author.trim().lowercase()
                if (author.isNotEmpty() && author in channelNames) return@mapNotNull null
                if (PluginHooks.isChannelBlocked(post.channelId, post.author, null)) return@mapNotNull null
                if (matchesText(post.text, post.author)) return@mapNotNull null
                return@mapNotNull item
            }
            if (isHidden(item)) null else item
        }
        return if (applyPlugins) PluginHooks.transformFeed(filtered) else filtered
    }
}
