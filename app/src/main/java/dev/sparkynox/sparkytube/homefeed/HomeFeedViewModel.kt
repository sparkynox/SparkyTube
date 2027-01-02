package dev.sparkynox.sparkytube.homefeed

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** State for the Compose home feed. Same shape as LunoMusic's home state: items, chips, continuation. */
class HomeFeedViewModel : ViewModel() {

    var items by mutableStateOf<List<HomeFeedItem>>(emptyList()); private set
    var chips by mutableStateOf<List<FeedChip>>(emptyList()); private set
    var selectedChip by mutableStateOf<FeedChip?>(null); private set
    var loading by mutableStateOf(false); private set
    var refreshing by mutableStateOf(false); private set
    var loadingMore by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    var loggedIn by mutableStateOf(Session.loggedIn); private set
    var accountName by mutableStateOf(Session.accountName); private set
    var accountPhoto by mutableStateOf(Session.accountPhoto); private set

    private val trendingChip = FeedChip("Trending", InnerTubeClient.TRENDING_CHIP_TOKEN, false)
    private val subscribedChip = FeedChip("Subscribed", InnerTubeClient.SUBSCRIBED_CHIP_TOKEN, false)
    val isTrendingSelected: Boolean get() = selectedChip?.token == InnerTubeClient.TRENDING_CHIP_TOKEN
    var allOverride by mutableStateOf(false); private set
    val isSubscribedSelected: Boolean
        get() = selectedChip?.token == InnerTubeClient.SUBSCRIBED_CHIP_TOKEN ||
            (selectedChip == null && !allOverride && dev.sparkynox.sparkytube.settings.UiPrefs.onlySubscribedHome && Session.loggedIn)

    private var continuation: String? = null
    private var continuationFromSearch = false
    private var loadJob: Job? = null

    private fun withCustomChips(raw: List<FeedChip>): List<FeedChip> {
        val out = if (raw.isEmpty()) mutableListOf(FeedChip("All", null, true)) else raw.toMutableList()
        var insertAt = if (out.first().token == null) 1 else 0
        if (Session.loggedIn && out.none { it.token == InnerTubeClient.SUBSCRIBED_CHIP_TOKEN || it.title.equals("Subscribed", ignoreCase = true) }) {
            out.add(insertAt, subscribedChip)
            insertAt++
        }
        if (out.none { it.token == InnerTubeClient.TRENDING_CHIP_TOKEN || it.title.equals("Trending", ignoreCase = true) }) {
            out.add(insertAt, trendingChip)
        }
        return out
    }

    /** Called whenever the feed becomes visible; only loads when there is nothing yet. */
    fun onShown() {
        syncLoginState()
        if (chips.isEmpty()) chips = withCustomChips(emptyList())
        if (items.isEmpty() && !loading) refresh()
    }

    fun refresh(pull: Boolean = false) {
        loadJob?.cancel()
        moreJob?.cancel()
        loadingMore = false
        loadJob = viewModelScope.launch {
            if (pull) refreshing = true else loading = true
            error = null
            try {
                val r = when (val token = selectedChip?.token) {
                    InnerTubeClient.TRENDING_CHIP_TOKEN -> InnerTubeClient.fetchTrending()
                    InnerTubeClient.SUBSCRIBED_CHIP_TOKEN -> InnerTubeClient.fetchBrowse("FEsubscriptions")
                    null -> if (!allOverride && dev.sparkynox.sparkytube.settings.UiPrefs.onlySubscribedHome && Session.loggedIn) {
                        InnerTubeClient.fetchBrowse("FEsubscriptions")
                    } else {
                        InnerTubeClient.fetchHomeFeed()
                    }
                    else -> InnerTubeClient.fetchHomeFeedContinuation(
                        token,
                        anonymous = dev.sparkynox.sparkytube.settings.ContentRegion.isolateActive(),
                    )
                }
                loggedIn = r.isLoggedIn
                if (r.error != null && r.items.isEmpty()) {
                    error = r.error
                } else {
                    items = r.items
                    continuation = r.continuationToken
                    continuationFromSearch = r.fromSearch
                    // the chip bar only comes with the plain home response; keep it when a chip is active
                    if (r.chips.isNotEmpty() && selectedChip == null && !isSubscribedSelected) chips = withCustomChips(r.chips)
                    else if (chips.isEmpty()) chips = withCustomChips(emptyList())
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                loading = false
                refreshing = false
            }
        }
    }

    fun selectChip(c: FeedChip) {
        // tapping the active chip, or "All", goes back to the plain feed
        val alreadySub = selectedChip == null && isSubscribedSelected && c.token == InnerTubeClient.SUBSCRIBED_CHIP_TOKEN
        val back = c.token == null || selectedChip == c || alreadySub
        allOverride = c.token == null || (back && c.token == InnerTubeClient.SUBSCRIBED_CHIP_TOKEN)
        selectedChip = if (back) null else c
        items = emptyList()
        continuation = null
        continuationFromSearch = false
        refresh()
    }

    private var moreJob: kotlinx.coroutines.Job? = null

    fun loadMore() {
        var nextToken = continuation ?: return
        if (loadingMore || loading || refreshing) return
        val useSearch = continuationFromSearch
        val anon = !isSubscribedSelected && dev.sparkynox.sparkytube.settings.ContentRegion.isolateActive()
        moreJob = viewModelScope.launch {
            loadingMore = true
            try {
                var attempts = 0
                var addedVisible = 0
                while (attempts < 3) {
                    attempts++
                    val r = if (useSearch) InnerTubeClient.fetchSearchContinuation(nextToken, anonymous = anon)
                    else InnerTubeClient.fetchHomeFeedContinuation(nextToken, anonymous = anon)
                    if (r.error != null) {
                        LogRecorder.w("Home", "load more failed: ${r.error}")
                        return@launch
                    }
                    val seen = items.mapTo(HashSet()) { it.videoId ?: it.playlistId }
                    val deduped = r.items.filter { (it.videoId ?: it.playlistId) !in seen }
                    val kept = HiddenVideos.visible(deduped, applyPlugins = false)
                    val dropped = deduped.size - kept.size
                    if (dropped > 0) LogRecorder.i("AiSlopList", "filtered $dropped hidden/filtered item(s) on scroll page")
                    if (deduped.isNotEmpty()) items = items + deduped
                    continuation = r.continuationToken
                    nextToken = r.continuationToken ?: break
                    addedVisible += kept.size
                    if (addedVisible > 0) break
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                loadingMore = false
            }
        }
    }

    /** LoginActivity finished: start over with the new account. */
    fun onLoggedIn() {
        LogRecorder.i("Home", "logged in, reloading feed")
        syncLoginState()
        accountName = Session.accountName; accountPhoto = Session.accountPhoto
        allOverride = false; selectedChip = null; chips = withCustomChips(emptyList()); items = emptyList(); continuation = null; continuationFromSearch = false
        refresh()
        loadAccount()
    }

    /** Another saved account became active (switch, or the active one was removed). */
    fun onAccountChanged() {
        LogRecorder.i("Home", "account changed, reloading feed")
        loggedIn = Session.loggedIn
        accountName = Session.accountName; accountPhoto = Session.accountPhoto
        allOverride = false; selectedChip = null; chips = withCustomChips(emptyList()); items = emptyList(); continuation = null; continuationFromSearch = false
        refresh()
        if (loggedIn && accountName.isEmpty()) loadAccount()
    }

    /** Active content region changed: reload Home / Trending / Subscribed feed for the new region. */
    fun onRegionChanged() {
        val keepToken = selectedChip?.token?.takeIf {
            it == InnerTubeClient.TRENDING_CHIP_TOKEN || it == InnerTubeClient.SUBSCRIBED_CHIP_TOKEN
        }
        if (keepToken == null) {
            allOverride = false
            selectedChip = null
        }
        items = emptyList()
        continuation = null
        continuationFromSearch = false
        refresh()
    }

    private fun syncLoginState() {
        loggedIn = Session.loggedIn
        if (loggedIn && accountName.isEmpty()) loadAccount()
    }

    private fun loadAccount() {
        viewModelScope.launch {
            val a = InnerTubeClient.fetchAccount() ?: return@launch
            Session.accountName = a.name; Session.accountHandle = a.handle ?: ""; Session.accountPhoto = a.photo ?: ""
            accountName = a.name; accountPhoto = a.photo ?: ""
            dev.sparkynox.sparkytube.auth.AccountStore.updateProfile(a.name, a.handle ?: "", a.photo ?: "")
        }
    }
}
