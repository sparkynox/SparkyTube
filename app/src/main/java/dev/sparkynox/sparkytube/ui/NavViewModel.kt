package dev.sparkynox.sparkytube.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.sparkynox.sparkytube.homefeed.FeedState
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
        shorts = emptyList()
        closeShorts()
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
        val add = items.filter { it.videoId != null && it.videoId !in seen }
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

    // the queue survives app restarts
    private var queuePrefs: android.content.SharedPreferences? = null

    fun attachContext(ctx: android.content.Context) {
        if (queuePrefs != null) return
        val sp = ctx.applicationContext.getSharedPreferences("sparkytube_queue", android.content.Context.MODE_PRIVATE)
        queuePrefs = sp
        runCatching {
            val arr = org.json.JSONArray(sp.getString("items", "[]"))
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                userQueue.add(
                    HomeFeedItem(
                        videoId = o.optString("v").ifEmpty { null },
                        playlistId = o.optString("p").ifEmpty { null },
                        title = o.optString("t"),
                        channelName = o.optString("c"),
                        thumbnailUrl = o.optString("th"),
                        durationText = o.optString("d"),
                        viewCountText = "",
                        itemCountText = o.optString("n").ifEmpty { null },
                        channelId = o.optString("ci").ifEmpty { null },
                    )
                )
            }
        }
        var first = true
        viewModelScope.launch {
            androidx.compose.runtime.snapshotFlow { userQueue.toList() }.collect { list ->
                if (first) { first = false; return@collect }
                val arr = org.json.JSONArray()
                list.forEach {
                    arr.put(
                        org.json.JSONObject()
                            .put("v", it.videoId ?: "").put("p", it.playlistId ?: "")
                            .put("t", it.title).put("c", it.channelName).put("th", it.thumbnailUrl)
                            .put("d", it.durationText).put("n", it.itemCountText ?: "").put("ci", it.channelId ?: "")
                    )
                }
                sp.edit().putString("items", arr.toString()).apply()
            }
        }
    }

    // what was played before, for the Previous button
    class Played(val id: String, val title: String, val playlistId: String?)
    private val played = ArrayList<Played>()
    fun previousVideo(): Played? = if (played.isEmpty()) null else played.removeAt(played.lastIndex)
    fun playNext(item: HomeFeedItem) { userQueue.removeAll { key(it) == key(item) }; userQueue.add(0, item) }
    fun addToQueue(item: HomeFeedItem) { if (userQueue.none { key(it) == key(item) }) userQueue.add(item) }

    // the playlist / mix that was playing when a queued video cut in, so it carries on afterwards
    private class Resume(val playlistId: String, val items: List<HomeFeedItem>, val fromId: String?)
    private var resume: Resume? = null
    val queue: List<HomeFeedItem> get() = watchInfo?.queue ?: emptyList()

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
        autoMix = emptyList(); autoMixTitle = null
        related = emptyList()
        relatedToken = null
        watchVisible = true

        loadWatch(videoId, playlistId)
    }

    private fun loadWatch(videoId: String, playlistId: String?) {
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
            watchInfo = info
            related = info.related
            relatedToken = info.continuation
            // plain video: show the Mix YouTube would, after the page itself is already up
            if (playlistId == null && info.queue.isEmpty() && info.error == null) {
                val (items, title) = InnerTubeClient.fetchMix(videoId)
                if (watchId == videoId && items.size > 1) { autoMix = items; autoMixTitle = title }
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
            loadWatch(videoId, watchPlaylistId)
        }
        watchVisible = shown
    }

    /** Connection came back: reload the open watch page and any feed page that failed while offline. */
    fun reloadAfterOffline() {
        val id = watchId
        if (id != null) {
            val info = watchInfo
            if (info == null || info.error != null || related.isEmpty()) loadWatch(id, watchPlaylistId)
        }
        pages.forEach { p -> if (p.feed.error != null || (p.feed.items.isEmpty() && !p.feed.loading)) p.feed.refresh() }
        listOf(subs).forEach { f -> if (f.error != null) f.refresh() }
    }

    fun closeWatch() {
        resume = null
        playerReady = false
        watchLive = false
        watchVisible = false
        watchId = null
        watchInfo = null
        autoMix = emptyList(); autoMixTitle = null
        related = emptyList()
        relatedToken = null
        watchJob?.cancel()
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

    /** What autoplay moves on to when the current video ends. */
    fun nextVideo(): HomeFeedItem? {
        userQueue.firstOrNull()?.let { return it }
        val q = queue
        if (q.isNotEmpty()) {
            val i = q.indexOfFirst { it.videoId == watchId }
            q.getOrNull(i + 1)?.let { return it }
        }
        // plain video with a Mix under it: carry on inside the Mix, like the YouTube site does
        if (q.isEmpty() && autoMix.isNotEmpty()) {
            val i = autoMix.indexOfFirst { it.videoId == watchId }
            if (i >= 0) autoMix.getOrNull(i + 1)?.let { return it }
        }
        resume?.let { r ->
            val i = r.items.indexOfFirst { it.videoId == r.fromId }
            if (i >= 0) r.items.getOrNull(i + 1)?.let { return it }
        }
        return nextRelated()
    }

    private fun nextRelated(): HomeFeedItem? = related.firstOrNull { it.videoId != null && it.videoId != watchId }
}
