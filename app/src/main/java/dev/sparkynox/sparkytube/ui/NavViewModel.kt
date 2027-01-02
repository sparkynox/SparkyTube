package dev.sparkynox.sparkytube.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.sparkynox.sparkytube.homefeed.FeedState
import dev.sparkynox.sparkytube.homefeed.HiddenVideos
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import dev.sparkynox.sparkytube.lunokit.channels.ChannelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * All navigation state for the Compose UI lives here, so the system back button, the bottom bar and
 * the screens never disagree about where the user is.
 *
 *   tab          which bottom tab is selected
 *   pages        sub-pages pushed on top of the tab (search results, history, a playlist...)
 *   watchVisible the Watch screen (title, description, related) is open under the player
 */
class NavViewModel : ViewModel() {

    enum class Tab { HOME, SHORTS, SUBS, LIBRARY }

    class Page(val title: String, val feed: FeedState)

    var tab by mutableStateOf(Tab.HOME)

    // the accounts sheet, opened from the avatar in the top bar
    var showAccounts by mutableStateOf(false)

    // full-screen search (NewPipe), drawn above the tabs
    var searchVisible by mutableStateOf(false)
    val search = dev.sparkynox.sparkytube.search.SearchState(viewModelScope)
    val pages = mutableStateListOf<Page>()

    // channel pages (LunoChannels), drawn above the tab / pages, under search and watch
    val channels = mutableStateListOf<ChannelState>()

    fun openChannel(id: String) {
        if (channels.lastOrNull()?.channelId == id) return
        channels.add(ChannelState(viewModelScope, id))
    }

    fun popChannel(): Boolean {
        if (channels.isEmpty()) return false
        channels.removeAt(channels.lastIndex)
        return true
    }

    val subs = FeedState(viewModelScope, FeedState.Source.Browse("FEsubscriptions"))

    var subChannels by mutableStateOf<List<InnerTubeClient.ChannelItem>>(emptyList()); private set
    private var subChannelsLoaded = false

    fun loadSubChannels() {
        if (subChannelsLoaded) return
        subChannelsLoaded = true
        viewModelScope.launch {
            val r = InnerTubeClient.fetchSubscribedChannels()
            if (r.isEmpty()) subChannelsLoaded = false else subChannels = r
        }
    }

    /** Another account is active now: drop everything that belonged to the old one. */
    fun resetForAccountChange() {
        pages.clear(); channels.clear(); tab = Tab.HOME
        subs.reset()
        subChannels = emptyList(); subChannelsLoaded = false
        InnerTubeClient.clearSubChannelsCache()
        shorts = emptyList()
        closeShorts()
    }

    /** Active content region changed: drop cached Shorts and refresh whichever region-scoped view is visible. */
    fun onRegionChanged() {
        shorts = emptyList()
        shortsError = null
        if (tab == Tab.SHORTS) loadShorts(force = true)
        if (searchVisible && search.submitted.isNotBlank()) search.submit(search.submitted)
        else search.suggestions.clear()
    }

    fun push(title: String, source: FeedState.Source) {
        pages.add(Page(title, FeedState(viewModelScope, source)))
    }

    fun pop(): Boolean {
        if (pages.isEmpty()) return false
        pages.removeAt(pages.lastIndex)
        return true
    }

    // ---------- Shorts

    var shorts by mutableStateOf<List<HomeFeedItem>>(emptyList()); private set
    var shortsLoading by mutableStateOf(false); private set
    var shortsError by mutableStateOf<String?>(null); private set

    fun loadShorts(force: Boolean = false) {
        if (shortsLoading || (!force && shorts.isNotEmpty())) return
        viewModelScope.launch {
            shortsLoading = true
            shortsError = null
            try {
                val r = InnerTubeClient.fetchShorts()
                shorts = r.items
                shortsError = r.error
            } catch (e: CancellationException) {
                throw e
            } finally {
                shortsLoading = false
            }
        }
    }

    // ---------- native Shorts viewer (full screen, vertical swipe)

    var shortsViewerOpen by mutableStateOf(false); private set
    var viewerShorts by mutableStateOf<List<HomeFeedItem>>(emptyList()); private set
    var viewerStart by mutableIntStateOf(0); private set
    private var viewerToken: String? = null
    private var viewerSeeded = false
    private var viewerFallbackDone = false
    private var viewerLoading = false

    fun openShorts(list: List<HomeFeedItem>, index: Int) {
        val clean = list.filter { it.videoId != null }
        if (clean.isEmpty()) return
        val wanted = list.getOrNull(index)?.videoId
        viewerShorts = clean
        viewerStart = clean.indexOfFirst { it.videoId == wanted }.coerceAtLeast(0)
        viewerToken = null; viewerSeeded = false; viewerFallbackDone = false
        shortsViewerOpen = true
    }

    fun closeShorts() {
        shortsViewerOpen = false
        viewerShorts = emptyList()
    }

    /** The viewer calls this when it gets near the end of what it has. */
    fun loadMoreViewerShorts() {
        val last = viewerShorts.lastOrNull()?.videoId ?: return
        if (viewerLoading) return
        viewerLoading = true
        viewModelScope.launch {
            try {
                val page = if (!viewerSeeded) {
                    viewerSeeded = true
                    dev.sparkynox.sparkytube.homefeed.ShortsApi.start(last)
                } else {
                    viewerToken?.let { dev.sparkynox.sparkytube.homefeed.ShortsApi.more(it) }
                }
                var added = merge(page?.items ?: emptyList())
                viewerToken = page?.token
                // the reel endpoints gave nothing: fall back to the Shorts the home feed has
                if (added == 0 && viewerToken == null && !viewerFallbackDone) {
                    viewerFallbackDone = true
                    added = merge(InnerTubeClient.fetchShorts().items)
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                viewerLoading = false
            }
        }
    }

    private fun merge(items: List<HomeFeedItem>): Int {
        val seen = viewerShorts.mapTo(HashSet()) { it.videoId }
        val add = items.filter { it.videoId != null && it.videoId !in seen && !HiddenVideos.isHidden(it) }
        if (add.isNotEmpty()) viewerShorts = viewerShorts + add
        return add.size
    }

    // ---------- Watch

    private var watchShown by mutableStateOf(false)
    var watchVisible: Boolean
        get() = watchShown
        set(v) {
            if (v) watchDrag = 0f
            watchShown = v
        }
    var watchId by mutableStateOf<String?>(null); private set
    var watchTitle by mutableStateOf(""); private set

    // false from the moment a video is opened until the native player actually has it, the watch page shows a loading picture meanwhile
    var playerReady by mutableStateOf(false)
    // the video that is open is a live broadcast (set by the activity once the stream is resolved)
    var watchLive by mutableStateOf(false)
    var watchInfo by mutableStateOf<InnerTubeClient.WatchInfo?>(null); private set
    var related by mutableStateOf<List<HomeFeedItem>>(emptyList()); private set
    var relatedLoading by mutableStateOf(false); private set

    private var relatedToken: String? = null
    private var watchJob: Job? = null

    var watchPlaylistId by mutableStateOf<String?>(null); private set

    // Persisted across WatchScreen minimize/restore so Like/Dislike/Subscribe glow never resets.
    val reactionOverrides = androidx.compose.runtime.mutableStateMapOf<String, Int>()
    val subscribedOverrides = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()

    // Shown in the About sheet (extractor/client/quality + where the video was opened from).
    var watchSourceLabel by mutableStateOf("")
    var watchOriginLabel by mutableStateOf("")

    // videos added from the ⋮ menu, they play before playlist / related
    val userQueue = androidx.compose.runtime.mutableStateListOf<HomeFeedItem>()
    // playlists and mixes can be queued too, they have no videoId
    private fun key(i: HomeFeedItem) = i.videoId ?: i.playlistId

    fun clearQueue() = userQueue.clear()

    fun moveInQueue(index: Int, delta: Int) {
        val to = index + delta
        if (index !in userQueue.indices || to !in userQueue.indices) return
        val item = userQueue.removeAt(index)
        userQueue.add(to, item)
    }

    // the queue and last playback session survive app restarts, updates and force stops
    private var queuePrefs: android.content.SharedPreferences? = null
    private var sessionPrefs: android.content.SharedPreferences? = null
    private var restoredQueue: List<HomeFeedItem> = emptyList()
    private var restoredQueueTitle: String? = null
    private var panelDismissed = false

    data class SavedSession(
        val videoId: String,
        val title: String,
        val playlistId: String?,
        val positionMs: Long,
        val durationMs: Long,
        val musicMode: Boolean,
        val isMini: Boolean,
        val queueTitle: String?,
        val queue: List<HomeFeedItem>,
        val autoMixTitle: String?,
        val autoMix: List<HomeFeedItem>,
        val related: List<HomeFeedItem>,
    )

    private fun itemToJson(it: HomeFeedItem): org.json.JSONObject =
        org.json.JSONObject()
            .put("v", it.videoId ?: "").put("p", it.playlistId ?: "")
            .put("t", it.title).put("c", it.channelName).put("th", it.thumbnailUrl)
            .put("d", it.durationText).put("vw", it.viewCountText)
            .put("n", it.itemCountText ?: "").put("ci", it.channelId ?: "")
            .put("av", it.channelAvatarUrl ?: "")
            .put("ar", it.ageRestricted).put("mo", it.membersOnly)

    private fun jsonToItem(o: org.json.JSONObject): HomeFeedItem =
        HomeFeedItem(
            videoId = o.optString("v").ifEmpty { null },
            playlistId = o.optString("p").ifEmpty { null },
            title = o.optString("t"),
            channelName = o.optString("c"),
            thumbnailUrl = o.optString("th"),
            channelAvatarUrl = o.optString("av").ifEmpty { null },
            durationText = o.optString("d"),
            viewCountText = o.optString("vw"),
            itemCountText = o.optString("n").ifEmpty { null },
            channelId = o.optString("ci").ifEmpty { null },
            ageRestricted = o.optBoolean("ar", false),
            membersOnly = o.optBoolean("mo", false),
        )

    private fun listToJsonArray(list: List<HomeFeedItem>, limit: Int = 50): org.json.JSONArray {
        val arr = org.json.JSONArray()
        list.take(limit).forEach { arr.put(itemToJson(it)) }
        return arr
    }

    private fun jsonArrayToList(raw: String?): List<HomeFeedItem> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).map { jsonToItem(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    fun attachContext(ctx: android.content.Context) {
        if (queuePrefs != null) return
        val appCtx = ctx.applicationContext
        val sp = appCtx.getSharedPreferences("sparkytube_queue", android.content.Context.MODE_PRIVATE)
        queuePrefs = sp
        sessionPrefs = appCtx.getSharedPreferences("sparkytube_last_session", android.content.Context.MODE_PRIVATE)
        jsonArrayToList(sp.getString("items", "[]")).forEach { userQueue.add(it) }
        var first = true
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { userQueue.toList() }.collect { list ->
                if (first) { first = false; return@collect }
                if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@collect
                sp.edit().putString("items", listToJsonArray(list, 100).toString()).apply()
            }
        }
    }

    fun saveLastSession(positionMs: Long, durationMs: Long, musicMode: Boolean, isMini: Boolean) {
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
        val sp = sessionPrefs ?: return
        val vid = watchId ?: return
        if (vid.isBlank()) return
        val curQueue = queue
        val qTitle = watchInfo?.queueTitle ?: restoredQueueTitle
        val prevPos = sp.getLong("pos", 0L)
        val prevVid = sp.getString("vid", null)
        // Never overwrite a good saved position with 0 during initial buffering/reload.
        val safePos = if (positionMs >= 3_000L) positionMs
            else if (prevVid == vid && prevPos >= 3_000L) prevPos
            else positionMs.coerceAtLeast(0L)
        val safeDur = if (durationMs > 0L) durationMs else if (prevVid == vid) sp.getLong("dur", 0L) else 0L
        sp.edit()
            .putString("vid", vid)
            .putString("title", watchTitle.ifBlank { watchInfo?.title.orEmpty() })
            .putString("pl", watchPlaylistId ?: "")
            .putLong("pos", safePos)
            .putLong("dur", safeDur)
            .putBoolean("music", musicMode)
            .putBoolean("mini", isMini)
            .putString("qtitle", qTitle ?: "")
            .putString("queue", listToJsonArray(curQueue, 50).toString())
            .putString("mtitle", autoMixTitle ?: "")
            .putString("mix", listToJsonArray(autoMix, 50).toString())
            .putString("rel", listToJsonArray(related, 30).toString())
            .apply()
    }

    fun loadLastSession(): SavedSession? {
        val sp = sessionPrefs ?: return null
        val vid = sp.getString("vid", null)?.takeIf { it.isNotBlank() } ?: return null
        return SavedSession(
            videoId = vid,
            title = sp.getString("title", "").orEmpty(),
            playlistId = sp.getString("pl", "").orEmpty().ifBlank { null },
            positionMs = sp.getLong("pos", 0L).coerceAtLeast(0L),
            durationMs = sp.getLong("dur", 0L).coerceAtLeast(0L),
            musicMode = sp.getBoolean("music", false),
            isMini = sp.getBoolean("mini", false),
            queueTitle = sp.getString("qtitle", "").orEmpty().ifBlank { null },
            queue = jsonArrayToList(sp.getString("queue", null)),
            autoMixTitle = sp.getString("mtitle", "").orEmpty().ifBlank { null },
            autoMix = jsonArrayToList(sp.getString("mix", null)),
            related = jsonArrayToList(sp.getString("rel", null)),
        )
    }

    fun clearLastSession() {
        sessionPrefs?.edit()?.clear()?.apply()
    }

    fun restoreSessionState(s: SavedSession) {
        panelDismissed = false
        watchId = s.videoId
        watchTitle = s.title
        watchPlaylistId = s.playlistId
        restoredQueue = s.queue
        restoredQueueTitle = s.queueTitle
        autoMix = s.autoMix
        autoMixTitle = s.autoMixTitle
        related = s.related
        watchOriginLabel = "Restored session"
        watchVisible = !s.isMini
        playerReady = false
        loadWatch(s.videoId, s.playlistId, keepRestoredLists = true)
    }

    // what was played before, for the Previous button
    class Played(val id: String, val title: String, val playlistId: String?)
    private val played = ArrayList<Played>()
    fun hasPreviousVideo(): Boolean = played.isNotEmpty()
    fun previousVideo(): Played? = if (played.isEmpty()) null else played.removeAt(played.lastIndex)
    fun playNext(item: HomeFeedItem) { userQueue.removeAll { key(it) == key(item) }; userQueue.add(0, item) }
    fun addToQueue(item: HomeFeedItem) { if (userQueue.none { key(it) == key(item) }) userQueue.add(item) }

    // the playlist / mix that was playing when a queued video cut in, so it carries on afterwards
    private class Resume(val playlistId: String, val items: List<HomeFeedItem>, val fromId: String?)
    private var resume: Resume? = null
    val queue: List<HomeFeedItem>
        get() = if (panelDismissed) emptyList()
            else (watchInfo?.queue?.takeIf { it.isNotEmpty() } ?: restoredQueue)
    val currentQueueTitle: String? get() = watchInfo?.queueTitle ?: restoredQueueTitle

    fun removeFromPanel(item: HomeFeedItem) {
        val targetKey = key(item) ?: return
        val curInfo = watchInfo
        if (curInfo != null && curInfo.queue.isNotEmpty()) {
            watchInfo = curInfo.copy(queue = curInfo.queue.filterNot { key(it) == targetKey })
        }
        if (restoredQueue.isNotEmpty()) {
            restoredQueue = restoredQueue.filterNot { key(it) == targetKey }
        }
        if (autoMix.isNotEmpty()) {
            autoMix = autoMix.filterNot { key(it) == targetKey }
        }
    }

    fun dismissPanel() {
        panelDismissed = true
        restoredQueue = emptyList()
        restoredQueueTitle = null
        autoMix = emptyList()
        autoMixTitle = null
        val curInfo = watchInfo
        if (curInfo != null && curInfo.queue.isNotEmpty()) {
            watchInfo = curInfo.copy(queue = emptyList(), queueTitle = null)
        }
        watchPlaylistId = null
        sessionPrefs?.edit()
            ?.putString("pl", "")
            ?.putString("qtitle", "")
            ?.putString("queue", "[]")
            ?.putString("mtitle", "")
            ?.putString("mix", "[]")
            ?.apply()
    }

    // the Mix YouTube offers under a plain video. Kept apart from [queue] so autoplay is untouched
    // 0..1 while the video is dragged down to the mini player, the watch page fades with it
    var watchDrag by mutableStateOf(0f)

    var autoMix by mutableStateOf<List<HomeFeedItem>>(emptyList()); private set
    var autoMixTitle by mutableStateOf<String?>(null); private set

    // auto = opened by autoplay (queue / playlist / related), false = the user picked it
    fun openWatch(videoId: String, title: String, playlistId: String? = null, auto: Boolean = false, back: Boolean = false) {
        if (videoId == watchId && watchInfo != null) {
            watchVisible = true
            return
        }
        panelDismissed = false
        playerReady = false
        watchLive = false
        val cur = watchId
        if (!back && cur != null && cur != videoId) {
            played.add(Played(cur, watchTitle, watchPlaylistId))
            if (played.size > 40) played.removeAt(0)
        }
        userQueue.removeAll { it.videoId == videoId }
        val pl = watchPlaylistId
        resume = when {
            !auto -> null
            playlistId != null -> null
            pl != null && queue.isNotEmpty() -> Resume(pl, queue, watchId)
            else -> resume
        }
        watchId = videoId
        watchPlaylistId = playlistId
        watchTitle = title
        watchInfo = null
        restoredQueue = emptyList()
        restoredQueueTitle = null
        autoMix = emptyList(); autoMixTitle = null
        related = emptyList()
        relatedToken = null
        watchOriginLabel = when {
            back -> "Previous video"
            auto -> "Autoplay / Next"
            playlistId != null -> "Playlist / Mix"
            else -> "Selected video"
        }
        watchVisible = true

        loadWatch(videoId, playlistId)
    }

    private fun loadWatch(videoId: String, playlistId: String?, keepRestoredLists: Boolean = false) {
        watchJob?.cancel()
        watchJob = viewModelScope.launch {
            // the stream gets the connection first: page text and related videos (about 600 KB each) follow once the
            // player is going, or after a while when something else plays the video
            if (!playerReady) kotlinx.coroutines.withTimeoutOrNull(3_500) {
                androidx.compose.runtime.snapshotFlow { playerReady }.first { it }
            }
            if (watchId != videoId) return@launch
            val info = InnerTubeClient.fetchWatch(videoId, playlistId)
            if (watchId != videoId) return@launch
            if (keepRestoredLists && info.error != null) return@launch
            watchInfo = if (keepRestoredLists && info.queue.isEmpty() && restoredQueue.isNotEmpty()) {
                info.copy(queue = restoredQueue, queueTitle = restoredQueueTitle)
            } else {
                info
            }
            if (info.queue.isNotEmpty()) {
                restoredQueue = emptyList()
                restoredQueueTitle = null
            }
            if (info.related.isNotEmpty() || !keepRestoredLists) {
                related = info.related
                relatedToken = info.continuation
            }
            // plain video: show the Mix YouTube would, after the page itself is already up
            if (!panelDismissed && playlistId == null && info.queue.isEmpty() && info.error == null) {
                val (items, title) = InnerTubeClient.fetchMix(videoId)
                if (watchId == videoId && !panelDismissed && items.size > 1) { autoMix = items; autoMixTitle = title }
            }
        }
    }

    /** Make the page match what the player is playing, without opening or closing it. */
    fun syncWatch(videoId: String, title: String) {
        val shown = watchVisible
        if (watchId != videoId) {
            openWatch(videoId, title, null, false, false)
            playerReady = true
        } else if (watchJob?.isActive != true && (watchInfo == null || watchInfo?.error != null || related.isEmpty())) {
            loadWatch(videoId, watchPlaylistId, keepRestoredLists = related.isNotEmpty() || autoMix.isNotEmpty() || restoredQueue.isNotEmpty())
        }
        watchVisible = shown
    }

    /** Connection came back: reload the open watch page and any feed page that failed while offline. */
    fun reloadAfterOffline() {
        val id = watchId
        if (id != null) {
            val info = watchInfo
            if (info == null || info.error != null || related.isEmpty()) {
                loadWatch(id, watchPlaylistId, keepRestoredLists = related.isNotEmpty() || autoMix.isNotEmpty() || restoredQueue.isNotEmpty())
            }
        }
        pages.forEach { p -> if (p.feed.error != null || (p.feed.items.isEmpty() && !p.feed.loading)) p.feed.refresh() }
        listOf(subs).forEach { f -> if (f.error != null) f.refresh() }
    }

    fun closeWatch() {
        resume = null
        panelDismissed = false
        restoredQueue = emptyList()
        restoredQueueTitle = null
        playerReady = false
        watchLive = false
        watchVisible = false
        watchId = null
        watchInfo = null
        watchSourceLabel = ""
        watchOriginLabel = ""
        autoMix = emptyList(); autoMixTitle = null
        related = emptyList()
        relatedToken = null
        watchJob?.cancel()
        clearLastSession()
    }

    fun loadMoreRelated() {
        val token = relatedToken ?: return
        if (relatedLoading) return
        val forId = watchId
        viewModelScope.launch {
            relatedLoading = true
            try {
                val r = InnerTubeClient.fetchNextContinuation(token)
                if (watchId != forId) return@launch
                val seen = related.mapTo(HashSet()) { it.videoId ?: it.playlistId }
                related = related + r.items.filter { (it.videoId ?: it.playlistId) !in seen }
                relatedToken = r.continuationToken
            } catch (e: CancellationException) {
                throw e
            } finally {
                relatedLoading = false
            }
        }
    }

    /** What autoplay moves on to when the current video ends (skips blocked/hidden channels). */
    fun nextVideo(): HomeFeedItem? {
        userQueue.firstOrNull { !HiddenVideos.isHidden(it) }?.let { return it }
        val q = queue
        if (q.isNotEmpty()) {
            val i = q.indexOfFirst { it.videoId == watchId }
            if (i >= 0) {
                q.drop(i + 1).firstOrNull { it.videoId != null && !HiddenVideos.isHidden(it) }?.let { return it }
            }
        }
        // plain video with a Mix under it: carry on inside the Mix, skipping any blocked channels
        if (!panelDismissed && q.isEmpty() && autoMix.isNotEmpty()) {
            val i = autoMix.indexOfFirst { it.videoId == watchId }
            if (i >= 0) {
                autoMix.drop(i + 1).firstOrNull { it.videoId != null && !HiddenVideos.isHidden(it) }?.let { return it }
            }
        }
        resume?.let { r ->
            val i = r.items.indexOfFirst { it.videoId == r.fromId }
            if (i >= 0) {
                r.items.drop(i + 1).firstOrNull { it.videoId != null && !HiddenVideos.isHidden(it) }?.let { return it }
            }
        }
        return nextRelated()
    }

    private fun nextRelated(): HomeFeedItem? =
        related.firstOrNull { it.videoId != null && it.videoId != watchId && !HiddenVideos.isHidden(it) }
}
