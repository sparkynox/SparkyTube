package dev.sparkynox.sparkytube.homefeed

import android.os.SystemClock
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/** A filter chip above the feed ("All", "Music", "Gaming"...). Selecting one is a continuation request. */
data class FeedChip(val title: String, val token: String?, val selected: Boolean)

data class AccountInfo(val name: String, val handle: String?, val photo: String?)

/**
 * Small client for YouTube's private InnerTube API (WEB client), for the native Home feed.
 *
 * Reworked along the lines of LunoMusic's InnerTube client:
 *  - the session (cookie, visitorData, datasync id, client version) comes from [Session]
 *  - every request carries the same headers the web client sends
 *  - failures are logged and returned as an error message instead of being swallowed, so the UI can
 *    tell "not logged in" apart from "request failed"
 *  - a logged out request still returns the generic feed rather than nothing
 */
object InnerTubeClient {
    private const val ORIGIN = Session.ORIGIN
    private const val BASE_URL = "$ORIGIN/youtubei/v1"

    // Public key the web frontend embeds in its page source, same for everyone.
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"

    // Only used until a login has stored the real version out of the page's ytcfg.
    private const val FALLBACK_CLIENT_VERSION = "2.20261201.00.00"

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val TAG = "InnerTube"

    private val http = dev.sparkynox.sparkytube.net.SharedHttp.builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val prewarmed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Opens the DNS + TLS + HTTP/2 socket early so the first Home feed request skips handshake latency. */
    fun prewarm() {
        if (!prewarmed.compareAndSet(false, true)) return
        Thread({
            try {
                val req = Request.Builder()
                    .url("$ORIGIN/generate_204")
                    .head()
                    .header("User-Agent", UA)
                    .build()
                http.newCall(req).execute().close()
            } catch (_: Exception) {
                prewarmed.set(false)
            }
        }, "innertube-prewarm").start()
    }

    data class HomeFeedResult(
        val items: List<HomeFeedItem>,
        val isLoggedIn: Boolean,
        val continuationToken: String? = null,
        val chips: List<FeedChip> = emptyList(),
        /** null on success; a short message when the request failed */
        val error: String? = null,
        val fromSearch: Boolean = false,
    )

    private fun isIndicScriptHeavy(items: List<HomeFeedItem>): Boolean {
        val titles = items.mapNotNull { it.title.takeIf(String::isNotBlank) }.take(20)
        if (titles.size < 4) return false
        val indicCount = titles.count { t -> t.any { it.code in 0x0900..0x0DFF } }
        return indicCount * 10 >= titles.size * 3
    }

    /** First page of the home feed. When Region-only feed is active, drops account cookies/visitorData. */
    suspend fun fetchHomeFeed(): HomeFeedResult = withContext(Dispatchers.IO) {
        val region = dev.sparkynox.sparkytube.settings.ContentRegion
        val isolate = region.isolateActive()
        val gl = region.code()
        val primary = load(anonymous = isolate) { inc, anon ->
            post("browse", JSONObject().put("browseId", "FEwhat_to_watch"), includeOnBehalfOfUser = inc, anonymous = anon)
        }
        if (!isolate) return@withContext primary
        val geoFallbackNeeded = primary.items.size < 4 || (gl != "IN" && isIndicScriptHeavy(primary.items))
        if (!geoFallbackNeeded) {
            LogRecorder.i(TAG, "home(isolated=true, gl=$gl, src=browse): ${primary.items.size} items")
            return@withContext primary
        }
        val query = region.homeFallbackQuery()
        val reason = if (primary.items.size < 4) "empty(${primary.items.size})" else "geoip-indic"
        LogRecorder.i(TAG, "home(isolated=true, gl=$gl): browse fallback ($reason) -> search('$query')")
        val fallback = load(anonymous = true) { inc, anon ->
            post("search", JSONObject().put("query", query), includeOnBehalfOfUser = inc, anonymous = anon)
        }
        val videos = fallback.items.filter { it.videoId != null || it.shortsShelf != null || it.shelf != null }
        if (videos.isNotEmpty()) fallback.copy(items = videos, error = null, fromSearch = true)
        else primary
    }

    /** Next page, or the feed for a selected chip (chips are continuation tokens too). */
    suspend fun fetchHomeFeedContinuation(token: String, anonymous: Boolean = false): HomeFeedResult =
        load(anonymous = anonymous) { inc, anon ->
            post("browse", JSONObject().put("continuation", token), includeOnBehalfOfUser = inc, anonymous = anon)
        }

    const val TRENDING_CHIP_TOKEN = "__sparky_trending__"
    const val SUBSCRIBED_CHIP_TOKEN = "__sparky_subscribed__"

    /** Separate Trending feed. FEtrending and FEexplore return HTTP 400 INVALID_ARGUMENT on WEB now,
     *  so query trending anonymously with the selected region when Region-only feed is active. */
    suspend fun fetchTrending(): HomeFeedResult = withContext(Dispatchers.IO) {
        val region = dev.sparkynox.sparkytube.settings.ContentRegion
        val isolate = region.isolateActive()
        val gl = region.code()
        val query = region.trendingQuery()
        val r = load(anonymous = isolate) { inc, anon ->
            post("search", JSONObject().put("query", query), includeOnBehalfOfUser = inc, anonymous = anon)
        }
        val videos = r.items.filter { it.videoId != null || it.shortsShelf != null || it.shelf != null }
        LogRecorder.d(TAG, "trending(q='$query', isolated=$isolate, gl=$gl): ${videos.size} items, more=${r.continuationToken != null}")
        if (videos.isNotEmpty()) r.copy(items = videos, error = null, fromSearch = true)
        else HomeFeedResult(emptyList(), r.isLoggedIn, error = r.error ?: "couldn't load Trending")
    }

    private fun isServerLoggedOut(root: JSONObject): Boolean =
        root.optJSONObject("responseContext")
            ?.optJSONObject("mainAppWebResponseContext")
            ?.optBoolean("loggedOut", false) == true

    private suspend fun load(
        anonymous: Boolean = false,
        request: (includeOnBehalfOfUser: Boolean, anonymous: Boolean) -> JSONObject,
    ): HomeFeedResult = withContext(Dispatchers.IO) {
        val accountLoggedIn = Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        val effectiveAnon = anonymous || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        val loggedIn = accountLoggedIn && !effectiveAnon
        try {
            var root = request(true, effectiveAnon)
            var serverLoggedOut = loggedIn && isServerLoggedOut(root)
            if (serverLoggedOut && Session.dataSyncId != null) {
                LogRecorder.w(TAG, "feed came back loggedOut with onBehalfOfUser; retrying without it")
                val retry = request(false, effectiveAnon)
                if (!isServerLoggedOut(retry)) {
                    root = retry
                    serverLoggedOut = false
                }
            }
            if (serverLoggedOut) {
                LogRecorder.w(TAG, "YouTube treated signed-in request as logged out (returning generic feed)")
            }
            // Keep UI login state (avatar/account) when only the discovery feed dropped cookies for region isolation.
            val effectiveAuth = if (effectiveAnon) accountLoggedIn else (loggedIn && !serverLoggedOut)
            val items = ArrayList<HomeFeedItem>()
            collect(root, items)
            val result = HomeFeedResult(
                items = items.distinctBy { it.videoId ?: it.playlistId },
                isLoggedIn = effectiveAuth,
                continuationToken = findContinuationToken(root),
                chips = parseChips(root),
            )
            val noCh = result.items.count { it.videoId != null && it.channelId.isNullOrBlank() }
            LogRecorder.d(TAG, "feed: ${result.items.size} items (${noCh} no-channelId), ${result.chips.size} chips, more=${result.continuationToken != null}, auth=${loggedIn && !serverLoggedOut} (anon=$effectiveAnon), gl=${dev.sparkynox.sparkytube.settings.ContentRegion.code()}")
            if (result.items.isEmpty()) LogRecorder.w(TAG, "feed came back with 0 items (response shape may have changed)")
            result
        } catch (e: IOException) {
            HomeFeedResult(emptyList(), accountLoggedIn, error = e.message ?: "network error")
        } catch (e: Exception) {
            LogRecorder.e(TAG, "feed parse failed", e)
            HomeFeedResult(emptyList(), accountLoggedIn, error = "couldn't read the feed")
        }
    }

    /** Name and photo of the logged in account, null when logged out or on failure. */
    suspend fun fetchAccount(): AccountInfo? = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext null
        try {
            val root = post("account/account_menu", JSONObject())
            val h = findFirst(root, "activeAccountHeaderRenderer") ?: return@withContext null
            val name = text(h.optJSONObject("accountName")) ?: return@withContext null
            AccountInfo(
                name = name,
                handle = text(h.optJSONObject("channelHandle")),
                photo = lastThumb(h.optJSONObject("accountPhoto")?.optJSONArray("thumbnails")),
            )
        } catch (e: Exception) {
            LogRecorder.w(TAG, "couldn't load the account info", e)
            null
        }
    }

    /** Any browse page: FEsubscriptions, FEhistory, VLLL (liked), VLWL (watch later), VL<playlist id>... */
    suspend fun fetchBrowse(browseId: String): HomeFeedResult =
        load { inc, anon -> post("browse", JSONObject().put("browseId", browseId), includeOnBehalfOfUser = inc, anonymous = anon) }

    /** More related videos under a watch page (continuation tokens there belong to the `next` endpoint). */
    suspend fun fetchNextContinuation(token: String): HomeFeedResult =
        load { inc, anon -> post("next", JSONObject().put("continuation", token), includeOnBehalfOfUser = inc, anonymous = anon) }

    suspend fun fetchSearch(query: String, anonymous: Boolean = false): HomeFeedResult =
        load(anonymous = anonymous) { inc, anon -> post("search", JSONObject().put("query", query), includeOnBehalfOfUser = inc, anonymous = anon) }

    suspend fun fetchSearchContinuation(token: String, anonymous: Boolean = false): HomeFeedResult =
        load(anonymous = anonymous) { inc, anon -> post("search", JSONObject().put("continuation", token), includeOnBehalfOfUser = inc, anonymous = anon) }

    /**
     * Shorts for the Shorts tab. YouTube has no plain "shorts home" browse id for the web client, so
     * this harvests the Shorts shelves out of the home feed (up to 3 pages) and falls back to a
     * "#shorts" search. When Region-only feed is active, queries anonymously with the target region.
     */
    suspend fun fetchShorts(): HomeFeedResult = withContext(Dispatchers.IO) {
        val region = dev.sparkynox.sparkytube.settings.ContentRegion
        val isolate = region.isolateActive()
        val gl = region.code()
        val loggedIn = Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        val found = LinkedHashMap<String, HomeFeedItem>()
        fun harvest(root: JSONObject) {
            val tmp = ArrayList<HomeFeedItem>()
            collectShorts(root, tmp)
            tmp.forEach { s -> s.videoId?.let { found.putIfAbsent(it, s) } }
        }
        try {
            if (isolate) {
                val q = region.shortsQuery()
                harvest(post("search", JSONObject().put("query", q), anonymous = true))
                if (found.size < 6) {
                    val browse = post("browse", JSONObject().put("browseId", "FEwhat_to_watch"), anonymous = true)
                    harvest(browse)
                }
                LogRecorder.d(TAG, "shorts(isolated=true, gl=$gl, q='$q'): ${found.size} found")
            } else {
                var root = post("browse", JSONObject().put("browseId", "FEwhat_to_watch"))
                var pages = 0
                while (true) {
                    harvest(root)
                    val token = findContinuationToken(root)
                    if (found.size >= 12 || token == null || ++pages >= 3) break
                    root = post("browse", JSONObject().put("continuation", token))
                }
                if (found.size < 6) harvest(post("search", JSONObject().put("query", "#shorts")))
                LogRecorder.d(TAG, "shorts: ${found.size} found (gl=$gl)")
            }
            HomeFeedResult(found.values.toList(), loggedIn)
        } catch (e: IOException) {
            HomeFeedResult(found.values.toList(), loggedIn, error = e.message ?: "network error")
        } catch (e: Exception) {
            LogRecorder.e(TAG, "shorts parse failed", e)
            HomeFeedResult(emptyList(), loggedIn, error = "couldn't read Shorts")
        }
    }

    data class WatchInfo(
        val title: String?,
        val meta: String?,
        val channelName: String?,
        val channelAvatar: String?,
        val subscribers: String?,
        val description: String?,
        val related: List<HomeFeedItem>,
        val continuation: String?,
        val error: String? = null,
        val channelId: String? = null,
        val subscribed: Boolean = false,
        val queue: List<HomeFeedItem> = emptyList(),
        val queueTitle: String? = null,
        val likeStatus: Int = 0, // 0 none, 1 liked, 2 disliked
        val commentsToken: String? = null,
        val isLive: Boolean = false,
        val viewCount: String? = null,
        val publishDate: String? = null,
        val likeCount: String? = null,
        val commentCount: String? = null,
    )

    /** Everything under the player on a watch page: title, channel, description and the related list. */
    suspend fun fetchWatch(videoId: String, playlistId: String? = null): WatchInfo = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().put("videoId", videoId)
            if (playlistId != null) body.put("playlistId", playlistId)
            val root = post("next", body)
            val primary = findFirst(root, "videoPrimaryInfoRenderer")
            val secondary = findFirst(root, "videoSecondaryInfoRenderer")
            val owner = secondary?.optJSONObject("owner")?.optJSONObject("videoOwnerRenderer")

            val views = text(primary?.optJSONObject("viewCount")?.optJSONObject("videoViewCountRenderer")?.optJSONObject("viewCount"))
            val date = text(primary?.optJSONObject("dateText"))
            val desc = secondary?.optJSONObject("attributedDescription")?.optString("content")?.takeIf { it.isNotBlank() }
                ?: text(secondary?.optJSONObject("description"))
            val likes = findLikeCount(root)
            val comments = findCommentCount(root)

            val results = findFirst(root, "secondaryResults")
            val related = ArrayList<HomeFeedItem>()
            collect(results, related)

            val info = WatchInfo(
                title = text(primary?.optJSONObject("title")),
                meta = listOfNotNull(views, date).joinToString(" \u2022 ").ifBlank { null },
                channelName = text(owner?.optJSONObject("title")),
                channelAvatar = lastThumb(owner?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")),
                subscribers = text(owner?.optJSONObject("subscriberCountText")),
                description = desc,
                related = related.filter { it.videoId != videoId }.distinctBy { it.videoId ?: it.playlistId },
                continuation = findContinuationToken(results),
                channelId = owner?.let { findChannelId(it) },
                subscribed = owner?.let { isSubscribed(it) } ?: false,
                likeStatus = likeStatusOf(root),
                commentsToken = CommentsApi.findToken(root),
                isLive = findFirst(primary, "liveBadge") != null || (primary?.toString()?.contains("BADGE_STYLE_TYPE_LIVE_NOW") == true),
                queue = if (playlistId != null) parseQueue(root, playlistId) else emptyList(),
                queueTitle = if (playlistId != null) findFirst(root, "playlist")?.optJSONObject("playlist")?.optString("title")?.takeIf { it.isNotBlank() } else null,
                viewCount = views,
                publishDate = date,
                likeCount = likes,
                commentCount = comments,
            )
            val ownerHandle = owner?.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                ?.optString("canonicalBaseUrl")?.takeIf { it.startsWith("/@") }?.removePrefix("/")
            info.channelId?.let { cid ->
                if (!info.channelName.isNullOrBlank()) {
                    dev.sparkynox.sparkytube.plugins.api.PluginHooks.recordChannel(cid, info.channelName, ownerHandle, info.channelAvatar, info.subscribed)
                }
            }
            val finalInfo = dev.sparkynox.sparkytube.plugins.api.PluginHooks.transformWatchInfo(videoId, info)
            LogRecorder.d(TAG, "watch $videoId: title=${finalInfo.title != null}, channel=${finalInfo.channelName != null}, related=${finalInfo.related.size}")
            finalInfo
        } catch (e: Exception) {
            LogRecorder.w(TAG, "watch info failed for $videoId", e)
            WatchInfo(null, null, null, null, null, null, emptyList(), null, e.message ?: "couldn't load")
        }
    }

    private fun findLikeCount(root: JSONObject): String? {
        runCatching {
            val vm = findFirst(root, "segmentedLikeDislikeButtonViewModel")
            val toggle = vm?.optJSONObject("likeButtonViewModel")
                ?.optJSONObject("likeButtonViewModel")
                ?.optJSONObject("toggleButtonViewModel")
                ?.optJSONObject("toggleButtonViewModel")
            for (branch in listOf("defaultButtonViewModel", "toggledButtonViewModel")) {
                val title = toggle?.optJSONObject(branch)
                    ?.optJSONObject("buttonViewModel")
                    ?.optString("title")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() && it != "0" && !it.equals("like", true) && it.any { ch -> ch.isDigit() } }
                if (title != null) return title
            }
            val seg = findFirst(root, "segmentedLikeDislikeButtonRenderer")
            val legacy = text(seg?.optJSONObject("likeButton")?.optJSONObject("toggleButtonRenderer")?.optJSONObject("defaultText"))
                ?.trim()
                ?.takeIf { it.isNotBlank() && it != "0" && !it.equals("like", true) && it.any { ch -> ch.isDigit() } }
            if (legacy != null) return legacy
        }
        return null
    }

    private fun findCommentCount(root: JSONObject): String? {
        runCatching {
            val entry = findFirst(root, "commentsEntryPointHeaderRenderer")
            text(entry?.optJSONObject("commentCount"))?.takeIf { it.isNotBlank() }?.let { return it }
            val panels = root.optJSONArray("engagementPanels") ?: return null
            for (i in 0 until panels.length()) {
                val p = panels.optJSONObject(i)?.optJSONObject("engagementPanelSectionListRenderer") ?: continue
                val id = p.optString("panelIdentifier")
                if (id.contains("comment", ignoreCase = true)) {
                    val hdr = p.optJSONObject("header")?.optJSONObject("engagementPanelTitleHeaderRenderer")
                    text(hdr?.optJSONObject("contextualInfo"))?.takeIf { it.isNotBlank() }?.let { return it }
                }
            }
        }
        return null
    }

    // YouTube has moved the like state around over the years, so look in all the known places
    private fun likeStatusOf(root: JSONObject): Int {
        when (findString(root, "likeStatus")) {
            "LIKE" -> return 1
            "DISLIKE" -> return 2
            "INDIFFERENT" -> return 0
        }
        val seg = findFirst(root, "segmentedLikeDislikeButtonRenderer")
        if (seg?.optJSONObject("likeButton")?.optJSONObject("toggleButtonRenderer")?.optBoolean("isToggled") == true) return 1
        if (seg?.optJSONObject("dislikeButton")?.optJSONObject("toggleButtonRenderer")?.optBoolean("isToggled") == true) return 2
        return 0
    }

    private fun isSubscribed(owner: JSONObject): Boolean {
        if (findFirst(owner, "subscribeButtonRenderer")?.optBoolean("subscribed", false) == true) return true
        // the bell only exists once you are subscribed
        if (findFirst(owner, "subscriptionNotificationToggleButtonRenderer") != null) return true
        val raw = owner.toString()
        return raw.contains("\"subscribed\":true") || raw.contains("\"isSubscribed\":true")
    }

    private fun findString(node: Any?, key: String): String? {
        when (node) {
            is JSONObject -> {
                node.optString(key).takeIf { node.opt(key) is String && it.isNotEmpty() }?.let { return it }
                node.keys().forEach { k -> findString(node.opt(k), key)?.let { return it } }
            }
            is JSONArray -> for (i in 0 until node.length()) findString(node.opt(i), key)?.let { return it }
        }
        return null
    }

    // first video of a playlist or mix, for when one was queued instead of a single video
    suspend fun fetchPlaylistStart(playlistId: String): HomeFeedItem? = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().put("playlistId", playlistId)
            // mixes are RD + the seed video id
            if (playlistId.startsWith("RD") && playlistId.length == 13) body.put("videoId", playlistId.substring(2))
            parseQueue(post("next", body), playlistId).firstOrNull()
        } catch (e: Exception) {
            LogRecorder.w(TAG, "playlist start failed for $playlistId", e)
            null
        }
    }

    /**
     * The "Mix" YouTube's own site shows under a plain video. Asking for next with the RD + video id
     * playlist gives the same list. Empty when YouTube has no mix for the video.
     */
    suspend fun fetchMix(videoId: String): Pair<List<HomeFeedItem>, String?> = withContext(Dispatchers.IO) {
        try {
            val pl = "RD$videoId"
            val root = post("next", JSONObject().put("videoId", videoId).put("playlistId", pl))
            val items = parseQueue(root, pl)
            val title = findFirst(root, "playlist")?.optJSONObject("playlist")?.optString("title")?.takeIf { it.isNotBlank() }
            LogRecorder.d(TAG, "mix for $videoId: ${items.size} items")
            items to title
        } catch (e: Exception) {
            LogRecorder.w(TAG, "mix failed for $videoId", e)
            emptyList<HomeFeedItem>() to null
        }
    }

    // the playlist / mix panel next to a watch page
    private fun parseQueue(root: JSONObject, playlistId: String): List<HomeFeedItem> {
        val out = ArrayList<HomeFeedItem>()
        fun walk(n: Any?) {
            when (n) {
                is JSONObject -> {
                    n.optJSONObject("playlistPanelVideoRenderer")?.let { r ->
                        val id = r.optString("videoId").takeIf { it.isNotBlank() } ?: return@let
                        val title = text(r.optJSONObject("title")) ?: return@let
                        val chName = text(r.optJSONObject("shortBylineText"))
                            ?: text(r.optJSONObject("longBylineText")) ?: ""
                        val chId = findChannelId(r)
                        val av = normUrl(preferredThumb(r.optJSONObject("channelThumbnail")?.optJSONArray("thumbnails"), 176))
                        if (chId != null && chName.isNotBlank()) {
                            dev.sparkynox.sparkytube.plugins.api.PluginHooks.recordChannel(chId, chName, null, av, false)
                        }
                        out.add(
                            HomeFeedItem(
                                videoId = id, playlistId = playlistId, title = title,
                                channelName = chName,
                                thumbnailUrl = preferredThumb(r.optJSONObject("thumbnail")?.optJSONArray("thumbnails"), 540) ?: "",
                                channelAvatarUrl = av,
                                durationText = text(r.optJSONObject("lengthText")) ?: "",
                                viewCountText = "",
                                channelId = chId,
                            )
                        )
                    }
                    n.keys().forEach { walk(n.opt(it)) }
                }
                is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
            }
        }
        walk(root)
        return out.distinctBy { it.videoId }
    }

    // ---------- actions (need a signed in session)

    private suspend fun action(path: String, body: JSONObject): Boolean = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext false
        try {
            post(path, body)
            true
        } catch (e: Exception) {
            LogRecorder.w(TAG, "$path failed: ${e.message}")
            false
        }
    }

    suspend fun like(videoId: String) = action("like/like", JSONObject().put("target", JSONObject().put("videoId", videoId)))
    suspend fun dislike(videoId: String) = action("like/dislike", JSONObject().put("target", JSONObject().put("videoId", videoId)))
    suspend fun removeLike(videoId: String) = action("like/removelike", JSONObject().put("target", JSONObject().put("videoId", videoId)))
    suspend fun subscribe(channelId: String) =
        action("subscription/subscribe", JSONObject().put("channelIds", JSONArray().put(channelId)).put("params", "EgIIAhgA"))
    suspend fun unsubscribe(channelId: String) =
        action("subscription/unsubscribe", JSONObject().put("channelIds", JSONArray().put(channelId)).put("params", "CgIIAhgA"))

    suspend fun notInterested(token: String) = sendFeedback(token, "not_interested")
    suspend fun dontRecommendChannel(token: String) = sendFeedback(token, "dont_recommend")

    private suspend fun sendFeedback(token: String, label: String): Boolean = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext false
        try {
            val body = JSONObject()
                .put("feedbackTokens", JSONArray().put(token))
                .put("isFeedbackTokenUnencrypted", false)
                .put("shouldMerge", false)
            val r = post("feedback", body)
            val processed = r.optJSONArray("feedbackResponses")?.optJSONObject(0)?.optBoolean("isProcessed", true) ?: true
            LogRecorder.d(TAG, "feedback($label) processed=$processed")
            processed
        } catch (e: Exception) {
            LogRecorder.w(TAG, "feedback($label) failed: ${e.message}")
            false
        }
    }

    // ---------- playlists

    data class PlaylistOption(val id: String, val title: String, val hasVideo: Boolean)

    suspend fun fetchPlaylistsFor(videoId: String): List<PlaylistOption> = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext emptyList()
        try {
            val root = post("playlist/get_add_to_playlist", JSONObject().put("videoIds", JSONArray().put(videoId)).put("excludeWatchLater", false))
            val out = ArrayList<PlaylistOption>()
            fun walk(n: Any?) {
                when (n) {
                    is JSONObject -> {
                        n.optJSONObject("playlistAddToOptionRenderer")?.let { r ->
                            val id = r.optString("playlistId").takeIf { it.isNotBlank() } ?: return@let
                            val title = text(r.optJSONObject("title")) ?: id
                            out.add(PlaylistOption(id, title, r.optString("containsSelectedVideos") == "ALL"))
                        }
                        n.keys().forEach { walk(n.opt(it)) }
                    }
                    is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
                }
            }
            walk(root)
            LogRecorder.d(TAG, "add-to-playlist options: ${out.size}")
            out
        } catch (e: Exception) {
            LogRecorder.w(TAG, "playlist list failed: ${e.message}")
            emptyList()
        }
    }

    suspend fun addToPlaylist(playlistId: String, videoId: String): Boolean = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext false
        try {
            val r = post(
                "browse/edit_playlist",
                JSONObject().put("playlistId", playlistId)
                    .put("actions", JSONArray().put(JSONObject().put("action", "ACTION_ADD_VIDEO").put("addedVideoId", videoId)))
            )
            // YouTube answers 200 even when it refused, the real result is in status
            val st = r.optString("status")
            LogRecorder.d(TAG, "edit_playlist $playlistId status=$st")
            st.isEmpty() || st == "STATUS_SUCCEEDED"
        } catch (e: Exception) {
            LogRecorder.w(TAG, "edit_playlist failed: ${e.message}")
            false
        }
    }

    // ---------- subscribed channels (the avatar strip on the Subs tab)

    data class ChannelItem(val id: String, val name: String, val avatar: String?, val handle: String? = null)

    @Volatile private var subChannelsCache: List<ChannelItem> = emptyList()
    @Volatile private var subChannelsCacheAtMs: Long = 0L
    private val subChannelsLock = Any()
    private var subChannelsInFlight: kotlinx.coroutines.CompletableDeferred<List<ChannelItem>>? = null

    fun clearSubChannelsCache() {
        subChannelsCache = emptyList()
        subChannelsCacheAtMs = 0L
    }

    suspend fun fetchSubscribedChannels(force: Boolean = false): List<ChannelItem> = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@withContext emptyList()
        val now = System.currentTimeMillis()
        if (!force && subChannelsCache.isNotEmpty() && now - subChannelsCacheAtMs < 60_000L) {
            return@withContext subChannelsCache
        }
        val waitFor: kotlinx.coroutines.CompletableDeferred<List<ChannelItem>>?
        val mine: kotlinx.coroutines.CompletableDeferred<List<ChannelItem>>?
        synchronized(subChannelsLock) {
            val existing = subChannelsInFlight
            if (existing != null) {
                waitFor = existing
                mine = null
            } else {
                val created = kotlinx.coroutines.CompletableDeferred<List<ChannelItem>>()
                subChannelsInFlight = created
                waitFor = null
                mine = created
            }
        }
        if (waitFor != null) return@withContext waitFor.await()
        try {
            val root = post("browse", JSONObject().put("browseId", "FEchannels"))
            val out = LinkedHashMap<String, ChannelItem>()
            fun walk(n: Any?) {
                when (n) {
                    is JSONObject -> {
                        n.optJSONObject("channelRenderer")?.let { r ->
                            val id = r.optString("channelId").takeIf { it.isNotBlank() }
                            val name = text(r.optJSONObject("title"))
                            if (id != null && name != null) {
                                val av = lastThumb(r.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                                    ?.let { if (it.startsWith("//")) "https:$it" else it }
                                val handle = r.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")
                                    ?.optString("canonicalBaseUrl")?.takeIf { it.startsWith("/@") }?.removePrefix("/")
                                    ?: text(r.optJSONObject("subscriberCountText"))?.takeIf { it.startsWith("@") }
                                    ?: text(r.optJSONObject("videoCountText"))?.takeIf { it.startsWith("@") }
                                    ?: text(r.optJSONObject("channelHandleText"))?.takeIf { it.startsWith("@") }
                                out[id] = ChannelItem(id, name, av, handle)
                            }
                        }
                        n.keys().forEach { walk(n.opt(it)) }
                    }
                    is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
                }
            }
            walk(root)
            val result = out.values.toList()
            if (result.isNotEmpty()) {
                subChannelsCache = result
                subChannelsCacheAtMs = System.currentTimeMillis()
                dev.sparkynox.sparkytube.plugins.api.PluginHooks.replaceSubscribedChannels(
                    result.map {
                        dev.sparkynox.sparkytube.plugins.api.PluginHooks.ChannelEntry(
                            id = it.id,
                            name = it.name,
                            handle = it.handle.orEmpty(),
                            avatarUrl = it.avatar.orEmpty(),
                            subscribed = true,
                        )
                    },
                )
            }
            LogRecorder.d(TAG, "subscribed channels: ${result.size}")
            mine!!.complete(result)
            result
        } catch (e: Exception) {
            LogRecorder.w(TAG, "channel list failed: ${e.message}")
            mine!!.complete(emptyList())
            emptyList()
        } finally {
            synchronized(subChannelsLock) {
                if (subChannelsInFlight === mine) subChannelsInFlight = null
            }
        }
    }

    // ---------- channel pages (LunoKit / LunoChannels)

    data class ChannelTab(val title: String, val params: String?)

    data class ChannelHeader(
        val id: String,
        val name: String,
        val handle: String?,
        val avatar: String?,
        val banner: String?,
        val subscribers: String?,
        val videoCount: String?,
        val description: String?,
        val subscribed: Boolean?,
    )

    data class ChannelPage(val header: ChannelHeader?, val tabs: List<ChannelTab>, val error: String? = null)

    suspend fun fetchChannel(channelId: String): ChannelPage = withContext(Dispatchers.IO) {
        try {
            val root = post("browse", JSONObject().put("browseId", channelId))
            val page = ChannelPage(parseChannelHeader(channelId, root), parseChannelTabs(root))
            LogRecorder.d(TAG, "channel $channelId: header=${page.header != null}, tabs=${page.tabs.map { it.title }}")
            page
        } catch (e: Exception) {
            LogRecorder.w(TAG, "channel $channelId failed: ${e.message}")
            ChannelPage(null, emptyList(), e.message ?: "couldn't load the channel")
        }
    }

    /** One tab of a channel (Videos, Live, Playlists, or Shorts when [shorts] is true). */
    suspend fun fetchChannelTab(channelId: String, params: String?, shorts: Boolean = false): HomeFeedResult =
        loadChannel(shorts) {
            val body = JSONObject().put("browseId", channelId)
            if (params != null) body.put("params", params)
            post("browse", body)
        }

    suspend fun fetchChannelContinuation(token: String, shorts: Boolean = false): HomeFeedResult =
        loadChannel(shorts) { post("browse", JSONObject().put("continuation", token)) }

    private suspend fun loadChannel(shorts: Boolean, request: () -> JSONObject): HomeFeedResult = withContext(Dispatchers.IO) {
        val loggedIn = Session.loggedIn
        try {
            val root = request()
            val items = ArrayList<HomeFeedItem>()
            if (shorts) collectShorts(root, items) else collect(root, items)
            HomeFeedResult(items.distinctBy { it.videoId ?: it.playlistId }, loggedIn, findContinuationToken(root))
        } catch (e: IOException) {
            HomeFeedResult(emptyList(), loggedIn, error = e.message ?: "network error")
        } catch (e: Exception) {
            LogRecorder.e(TAG, "channel tab parse failed", e)
            HomeFeedResult(emptyList(), loggedIn, error = "couldn't read this channel")
        }
    }

    private fun parseChannelTabs(root: JSONObject): List<ChannelTab> {
        val tabs = findFirst(root, "twoColumnBrowseResultsRenderer")?.optJSONArray("tabs") ?: return emptyList()
        return tabs.objs().mapNotNull { t ->
            val r = t.optJSONObject("tabRenderer") ?: return@mapNotNull null
            val title = r.optString("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val params = r.optJSONObject("endpoint")?.optJSONObject("browseEndpoint")?.optString("params")?.takeIf { it.isNotBlank() }
            ChannelTab(title, params)
        }
    }

    // old pages use c4TabbedHeaderRenderer, newer ones pageHeaderViewModel, so both are read
    private fun parseChannelHeader(id: String, root: JSONObject): ChannelHeader? {
        val meta = root.optJSONObject("metadata")?.optJSONObject("channelMetadataRenderer")
        val c4 = findFirst(root, "c4TabbedHeaderRenderer")
        val vm = findFirst(root, "pageHeaderViewModel")

        val name = meta?.optString("title")?.takeIf { it.isNotBlank() }
            ?: text(c4?.optJSONObject("title"))
            ?: findFirst(vm?.optJSONObject("title"), "dynamicTextViewModel")?.optJSONObject("text")?.optString("content")?.takeIf { it.isNotBlank() }
            ?: return null

        fun fix(u: String?) = u?.let { if (it.startsWith("//")) "https:$it" else it }
        val avatar = fix(
            lastThumb(meta?.optJSONObject("avatar")?.optJSONArray("thumbnails"))
                ?: lastThumb(c4?.optJSONObject("avatar")?.optJSONArray("thumbnails"))
                ?: lastThumb(findFirst(vm?.optJSONObject("image"), "avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources"))
        )
        val banner = fix(
            lastThumb(c4?.optJSONObject("banner")?.optJSONArray("thumbnails"))
                ?: lastThumb(findFirst(vm?.optJSONObject("banner"), "imageBannerViewModel")?.optJSONObject("image")?.optJSONArray("sources"))
        )

        val parts = vm?.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")?.objs()
            ?.flatMap { row ->
                row.optJSONArray("metadataParts")?.objs()
                    ?.mapNotNull { it.optJSONObject("text")?.optString("content")?.takeIf { s -> s.isNotBlank() } } ?: emptyList()
            } ?: emptyList()

        val subBtn = findFirst(root, "subscribeButtonRenderer")
        val header = ChannelHeader(
            id = id,
            name = name,
            handle = parts.firstOrNull { it.startsWith("@") } ?: text(c4?.optJSONObject("channelHandleText")),
            avatar = avatar,
            banner = banner,
            subscribers = parts.firstOrNull { it.contains("subscriber", true) } ?: text(c4?.optJSONObject("subscriberCountText")),
            videoCount = parts.firstOrNull { it.contains("video", true) } ?: text(c4?.optJSONObject("videosCountText")),
            description = meta?.optString("description")?.takeIf { it.isNotBlank() },
            subscribed = if (subBtn != null && subBtn.has("subscribed")) subBtn.optBoolean("subscribed") else null,
        )
        dev.sparkynox.sparkytube.plugins.api.PluginHooks.recordChannel(
            header.id, header.name, header.handle, header.avatar, header.subscribed == true,
        )
        return header
    }

    // ---------- request

    /**
     * Returns [cookie] with `gl=<gl>` merged into its `PREF=` entry for the outgoing request only
     * (does not mutate the stored session cookie or touch any auth tokens).
     */
    private fun withRegionPrefCookie(cookie: String, gl: String): String {
        val segments = cookie.split(";").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
        val idx = segments.indexOfFirst { it.startsWith("PREF=") }
        if (idx >= 0) {
            val raw = segments[idx].removePrefix("PREF=")
            val parts = raw.split("&").filter { it.isNotBlank() && !it.startsWith("gl=") }
            segments[idx] = "PREF=" + (parts + "gl=$gl").joinToString("&")
        } else {
            segments += "PREF=gl=$gl"
        }
        return segments.joinToString("; ")
    }

    internal fun post(
        path: String,
        body: JSONObject,
        clientName: String = "WEB",
        clientNameId: String = "1",
        includeOnBehalfOfUser: Boolean = true,
        clientVersionOverride: String? = null,
        userAgentOverride: String? = null,
        anonymous: Boolean = false,
    ): JSONObject {
        val anon = anonymous || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        val clientVer = clientVersionOverride ?: Session.clientVersion ?: FALLBACK_CLIENT_VERSION
        val ua = userAgentOverride ?: UA
        val gl = dev.sparkynox.sparkytube.settings.ContentRegion.code()
        val customRegion = dev.sparkynox.sparkytube.settings.ContentRegion.isCustom()
        val client = JSONObject()
            .put("clientName", clientName)
            .put("clientVersion", clientVer)
            .put("hl", "en")
            .put("gl", gl)
        if (!anon) Session.visitorData?.let { client.put("visitorData", it) }

        val ctx = JSONObject().put("client", client)
        // brand accounts: act as the account that was picked at login
        if (!anon && includeOnBehalfOfUser && Session.loggedIn) Session.dataSyncId?.let { ctx.put("user", JSONObject().put("onBehalfOfUser", it)) }
        body.put("context", ctx)

        val finalBody = dev.sparkynox.sparkytube.plugins.api.PluginHooks.interceptInnerTubeRequest(path, body, clientName)
        val rb = Request.Builder()
            .url("$BASE_URL/$path?key=$API_KEY&prettyPrint=false")
            .post(finalBody.toString().toRequestBody(jsonType))
            .header("User-Agent", ua)
            .header("Content-Type", "application/json")
            .header("Accept-Language", "en-$gl,en;q=0.9")
            .header("Origin", ORIGIN)
            .header("X-Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
            .header("X-YouTube-Client-Name", clientNameId)
            .header("X-YouTube-Client-Version", clientVer)
        if (!anon) Session.visitorData?.let { rb.header("X-Goog-Visitor-Id", it) }

        val cookie = if (anon) null else Session.cookie
        val sapisid = Session.sapisidOfCookie(cookie)
        if (cookie != null && sapisid != null) {
            rb.header("Cookie", if (customRegion) withRegionPrefCookie(cookie, gl) else cookie)
            rb.header("X-Goog-AuthUser", Session.authUser)
            rb.header("Authorization", sapisidHash(sapisid))
        } else if (anon && customRegion) {
            // Non-auth region preference cookie only (no account cookies or visitorData).
            rb.header("Cookie", "PREF=gl=$gl&hl=en")
        }

        val t0 = SystemClock.elapsedRealtime()
        http.newCall(rb.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            val ms = SystemClock.elapsedRealtime() - t0
            if (!r.isSuccessful) {
                LogRecorder.e(TAG, "$path -> HTTP ${r.code} in ${ms}ms (auth=${!anon && Session.loggedIn}, anon=$anon, gl=$gl) body=${text.take(300)}")
                throw IOException("YouTube answered ${r.code}")
            }
            LogRecorder.d(TAG, "$path -> ${r.code} in ${ms}ms, ${text.length} bytes")
            return dev.sparkynox.sparkytube.plugins.api.PluginHooks.interceptInnerTubeResponse(path, JSONObject(text), clientName)
        }
    }

    /**
     * Flexible InnerTube POST that lets callers supply their own API key (or null to omit ?key=),
     * extra context.client fields, clientScreen / embedUrl, and optional poToken, while reusing
     * SparkyTube's single OkHttp client and signed-in SAPISIDHASH cookies.
     */
    internal fun postCustom(
        path: String,
        body: JSONObject,
        clientName: String,
        clientNameId: String,
        clientVersion: String,
        userAgent: String,
        apiKey: String? = API_KEY,
        extraClientFields: Map<String, Any> = emptyMap(),
        embedUrl: String? = null,
        clientScreen: String? = null,
        poToken: String? = null,
    ): JSONObject {
        val incognito = dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
        val gl = dev.sparkynox.sparkytube.settings.ContentRegion.code()
        val customRegion = dev.sparkynox.sparkytube.settings.ContentRegion.isCustom()
        val client = JSONObject()
            .put("clientName", clientName)
            .put("clientVersion", clientVersion)
            .put("hl", "en")
            .put("gl", gl)
        for ((k, v) in extraClientFields) client.put(k, v)
        if (!clientScreen.isNullOrBlank()) client.put("clientScreen", clientScreen)
        if (!incognito) Session.visitorData?.let { client.put("visitorData", it) }

        val ctx = JSONObject().put("client", client)
        if (!embedUrl.isNullOrBlank()) {
            ctx.put("thirdParty", JSONObject().put("embedUrl", embedUrl))
        }
        if (!incognito && Session.loggedIn) Session.dataSyncId?.let { ctx.put("user", JSONObject().put("onBehalfOfUser", it)) }
        body.put("context", ctx)
        if (!poToken.isNullOrBlank()) {
            body.put("serviceIntegrityDimensions", JSONObject().put("poToken", poToken))
        }

        val finalBody = dev.sparkynox.sparkytube.plugins.api.PluginHooks.interceptInnerTubeRequest(path, body, clientName)
        val url = if (!apiKey.isNullOrBlank()) "$BASE_URL/$path?key=$apiKey&prettyPrint=false"
        else "$BASE_URL/$path?prettyPrint=false"
        val rb = Request.Builder()
            .url(url)
            .post(finalBody.toString().toRequestBody(jsonType))
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .header("Accept-Language", "en-$gl,en;q=0.9")
            .header("Origin", ORIGIN)
            .header("X-Origin", ORIGIN)
            .header("Referer", "$ORIGIN/")
            .header("X-YouTube-Client-Name", clientNameId)
            .header("X-YouTube-Client-Version", clientVersion)
        if (!incognito) Session.visitorData?.let { rb.header("X-Goog-Visitor-Id", it) }

        val cookie = if (incognito) null else Session.cookie
        val sapisid = Session.sapisidOfCookie(cookie)
        if (cookie != null && sapisid != null) {
            rb.header("Cookie", if (customRegion) withRegionPrefCookie(cookie, gl) else cookie)
            rb.header("X-Goog-AuthUser", Session.authUser)
            rb.header("Authorization", sapisidHash(sapisid))
        }

        val t0 = SystemClock.elapsedRealtime()
        http.newCall(rb.build()).execute().use { r ->
            val text = r.body?.string() ?: ""
            val ms = SystemClock.elapsedRealtime() - t0
            if (!r.isSuccessful) {
                LogRecorder.e(TAG, "$path ($clientName) -> HTTP ${r.code} in ${ms}ms (auth=${!incognito && Session.loggedIn}, gl=$gl) body=${text.take(220)}")
                throw IOException("YouTube answered ${r.code}")
            }
            LogRecorder.d(TAG, "$path ($clientName) -> ${r.code} in ${ms}ms, ${text.length} bytes")
            return dev.sparkynox.sparkytube.plugins.api.PluginHooks.interceptInnerTubeResponse(path, JSONObject(text), clientName)
        }
    }

    /** Plain GET with the signed in session attached. Returns the HTTP code, -1 on a network error. */
    internal fun rawGet(url: String, userAgentOverride: String? = null): Int {
        return try {
            val incognito = dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
            val rb = Request.Builder().url(url).get()
                .header("User-Agent", userAgentOverride ?: UA)
                .header("Origin", ORIGIN)
                .header("Referer", "$ORIGIN/")
            val cookie = if (incognito) null else Session.cookie
            val sapisid = Session.sapisidOfCookie(cookie)
            if (cookie != null && sapisid != null) {
                rb.header("Cookie", cookie)
                rb.header("X-Goog-AuthUser", Session.authUser)
                rb.header("Authorization", sapisidHash(sapisid))
            }
            http.newCall(rb.build()).execute().use { it.code }
        } catch (e: Exception) {
            LogRecorder.w(TAG, "GET failed: ${e.message}")
            -1
        }
    }

    // SHA1("{timestamp} {sapisid} {origin}"), computed locally from the cookie, nothing is fetched for it
    private fun sapisidHash(sapisid: String): String {
        val t = System.currentTimeMillis() / 1000
        val digest = MessageDigest.getInstance("SHA-1").digest("$t $sapisid $ORIGIN".toByteArray(Charsets.UTF_8))
        return "SAPISIDHASH ${t}_${digest.joinToString("") { "%02x".format(it) }}"
    }

    // ---------- parsing
    // The tree is walked for known renderers instead of following fixed paths, YouTube keeps
    // moving the wrappers around them.

    private val adContainers = setOf(
        "adSlotRenderer",
        "promotedSparklesWebRenderer",
        "inFeedAdLayoutRenderer",
        "promotedVideoRenderer",
        "searchPyvRenderer",
        "displayAdRenderer",
        "statementBannerRenderer",
        "brandVideoSingletonRenderer",
        "companionAdRenderer",
    )

    private fun collect(node: Any?, out: MutableList<HomeFeedItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("richItemRenderer")?.let { rich ->
                    val before = out.size
                    collect(rich.opt("content"), out)
                    if (out.size > before) {
                        val fallbackNi = findNotInterestedToken(rich)
                        val fallbackDr = findDontRecommendToken(rich)
                        if (fallbackNi != null || fallbackDr != null) {
                            for (idx in before until out.size) {
                                val cur = out[idx]
                                if (cur.feedbackToken == null || cur.dontRecommendToken == null) {
                                    out[idx] = cur.copy(
                                        feedbackToken = cur.feedbackToken ?: fallbackNi,
                                        dontRecommendToken = cur.dontRecommendToken ?: fallbackDr,
                                    )
                                }
                            }
                        }
                    }
                    return
                }
                node.optJSONObject("videoRenderer")?.let { parseVideoRenderer(it)?.let(out::add) }
                node.optJSONObject("gridVideoRenderer")?.let { parseVideoRenderer(it)?.let(out::add) }
                node.optJSONObject("lockupViewModel")?.let { parseLockup(it)?.let(out::add) }
                node.optJSONObject("compactVideoRenderer")?.let { parseVideoRenderer(it)?.let(out::add) }
                node.optJSONObject("playlistVideoRenderer")?.let { parseVideoRenderer(it)?.let(out::add) }
                node.optJSONObject("radioRenderer")?.let { parsePlaylistLike(it)?.let(out::add) }
                // a shelf between normal videos becomes one row item: Shorts, or a titled row like "Listen again"
                (node.optJSONObject("reelShelfRenderer") ?: node.optJSONObject("richShelfRenderer"))?.let { shelf ->
                    val shorts = ArrayList<HomeFeedItem>()
                    collectShorts(shelf, shorts)
                    val unique = shorts.distinctBy { it.videoId }
                    if (unique.size >= 2) {
                        out.add(
                            HomeFeedItem(
                                videoId = null, playlistId = "shorts-shelf-" + unique.first().videoId,
                                title = "Shorts", channelName = "", thumbnailUrl = "", durationText = "", viewCountText = "",
                                shortsShelf = unique,
                            )
                        )
                    } else {
                        val vids = ArrayList<HomeFeedItem>()
                        collect(shelf.opt("contents"), vids)
                        val title = text(shelf.optJSONObject("title"))
                        if (vids.size >= 2 && !title.isNullOrBlank()) out.add(
                            HomeFeedItem(
                                videoId = null, playlistId = "shelf-" + title + "-" + (vids.first().videoId ?: vids.first().playlistId),
                                title = title, channelName = "", thumbnailUrl = "", durationText = "", viewCountText = "",
                                shelf = ShelfData(title, text(shelf.optJSONObject("subtitle")), vids.distinctBy { it.videoId ?: it.playlistId }),
                            )
                        )
                    }
                }
                // community posts, with their pictures and polls
                (node.optJSONObject("postRenderer") ?: node.optJSONObject("backstagePostRenderer"))
                    ?.let { parsePost(it)?.let(out::add) }
                (node.optJSONObject("playlistRenderer") ?: node.optJSONObject("compactPlaylistRenderer") ?: node.optJSONObject("gridPlaylistRenderer"))
                    ?.let { parsePlaylistLike(it)?.let(out::add) }
                // shelves, posts, and ad wrappers are handled/skipped above
                node.keys().forEach { k ->
                    if (k != "richShelfRenderer" && k != "reelShelfRenderer" &&
                        k != "postRenderer" && k != "backstagePostRenderer" &&
                        k !in adContainers
                    ) {
                        collect(node.opt(k), out)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), out)
        }
    }

    private fun parsePost(r: JSONObject): HomeFeedItem? {
        val postId = r.optString("postId").takeIf { it.isNotBlank() } ?: return null
        val author = text(r.optJSONObject("authorText")) ?: ""
        val body = text(r.optJSONObject("contentText")) ?: ""
        val att = r.optJSONObject("backstageAttachment")

        val images = ArrayList<String>()
        fun addImages(n: Any?) {
            when (n) {
                is JSONObject -> {
                    n.optJSONObject("backstageImageRenderer")?.optJSONObject("image")?.optJSONArray("thumbnails")
                        ?.let { lastThumb(it) }?.let(images::add)
                    n.keys().forEach { k -> if (k != "backstageImageRenderer") addImages(n.opt(k)) }
                }
                is JSONArray -> for (i in 0 until n.length()) addImages(n.opt(i))
            }
        }
        addImages(att)

        val poll = findFirst(att, "pollRenderer")?.let { p ->
            val choices = p.optJSONArray("choices")?.objs()?.mapNotNull { c ->
                val t = text(c.optJSONObject("text")) ?: return@mapNotNull null
                val pct = text(c.optJSONObject("votePercentageIfNotSelected")) ?: text(c.optJSONObject("votePercentageIfSelected"))
                t to pct
            } ?: emptyList()
            if (choices.isEmpty()) null else PostPoll(choices, text(p.optJSONObject("totalVotes")))
        }
        if (body.isBlank() && images.isEmpty() && poll == null) return null

        val data = PostData(
            postId = postId, author = author,
            avatar = lastThumb(r.optJSONObject("authorThumbnail")?.optJSONArray("thumbnails")),
            time = text(r.optJSONObject("publishedTimeText")) ?: "",
            text = body, images = images, poll = poll,
            likes = text(r.optJSONObject("voteCount")) ?: "",
            channelId = findChannelId(r),
        )
        return HomeFeedItem(
            videoId = null, playlistId = "post-$postId", title = body.take(80).ifBlank { author }, channelName = author,
            thumbnailUrl = images.firstOrNull() ?: "", durationText = "", viewCountText = "", post = data,
        )
    }

    /** Channel picture for cards that carry only a channel id (playlists, mixes). One request per channel, kept in memory. */
    suspend fun fetchChannelAvatar(channelId: String): String? = withContext(Dispatchers.IO) {
        try {
            val root = post("browse", JSONObject().put("browseId", channelId))
            findFirst(root, "avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources")?.let { lastThumb(it) }
                ?: findFirst(root, "avatar")?.optJSONArray("thumbnails")?.let { lastThumb(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun parseVideoRenderer(r: JSONObject): HomeFeedItem? {
        val videoId = r.optString("videoId").takeIf { it.isNotBlank() } ?: return null
        val title = text(r.optJSONObject("title"))?.takeIf { it.isNotBlank() } ?: return null
        val channel = text(r.optJSONObject("ownerText")) ?: text(r.optJSONObject("shortBylineText"))
            ?: text(r.optJSONObject("longBylineText")) ?: ""

        // lengthText is missing on many shelves, the time status overlay has it too
        val duration = text(r.optJSONObject("lengthText"))
            ?: r.optJSONArray("thumbnailOverlays")?.objs()
                ?.firstNotNullOfOrNull { it.optJSONObject("thumbnailOverlayTimeStatusRenderer") }
                ?.let { text(it.optJSONObject("text")) }
            ?: ""

        val views = text(r.optJSONObject("shortViewCountText")) ?: text(r.optJSONObject("viewCountText"))
            ?: text(r.optJSONObject("videoInfo")) ?: ""
        val age = text(r.optJSONObject("publishedTimeText")) ?: ""

        val avatar = normUrl(
            preferredThumb(
                r.optJSONObject("channelThumbnailSupportedRenderers")
                    ?.optJSONObject("channelThumbnailWithLinkRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails"),
                176,
            )
                ?: preferredThumb(r.optJSONObject("channelThumbnail")?.optJSONArray("thumbnails"), 176)
                ?: preferredThumb(r.optJSONObject("ownerThumbnail")?.optJSONArray("thumbnails"), 176)
                ?: preferredThumb(findFirst(r, "avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources"), 176)
        )

        val channelIdVal = findChannelId(r)
        if (channelIdVal != null && channel.isNotBlank()) {
            dev.sparkynox.sparkytube.plugins.api.PluginHooks.recordChannel(channelIdVal, channel, null, avatar, false)
        }

        return HomeFeedItem(
            videoId = videoId,
            playlistId = null,
            title = title,
            channelName = channel,
            thumbnailUrl = preferredThumb(r.optJSONObject("thumbnail")?.optJSONArray("thumbnails"), 540) ?: "",
            channelAvatarUrl = avatar,
            durationText = duration,
            viewCountText = listOf(views, age).filter { it.isNotBlank() }.joinToString(" • "),
            channelId = channelIdVal,
            feedbackToken = findNotInterestedToken(r),
            dontRecommendToken = findDontRecommendToken(r),
            watchedPercent = r.optJSONArray("thumbnailOverlays")?.objs()
                ?.firstNotNullOfOrNull { it.optJSONObject("thumbnailOverlayResumePlaybackRenderer") }
                ?.optInt("percentDurationWatched", 0)?.coerceIn(0, 100) ?: 0,
            ageRestricted = isAgeRestrictedBadges(r.optJSONArray("badges")),
            membersOnly = isMembersOnly(r),
        )
    }

    private fun isAgeRestrictedBadges(badges: JSONArray?): Boolean {
        if (badges == null) return false
        for (i in 0 until badges.length()) {
            val item = badges.optJSONObject(i) ?: continue
            val m = item.optJSONObject("metadataBadgeRenderer")
            if (m != null) {
                val label = m.optString("label")
                val style = m.optString("style")
                if (label.contains("18+") || label.contains("age-restricted", ignoreCase = true) ||
                    style.contains("AGE_RESTRICTED", ignoreCase = true)
                ) return true
            }
            val vm = item.optJSONObject("badgeViewModel")
            if (vm != null) {
                val t = vm.optString("badgeText")
                val s = vm.optString("badgeStyle")
                if (t.contains("18+") || t.contains("age-restricted", ignoreCase = true) ||
                    s.contains("AGE_RESTRICTED", ignoreCase = true)
                ) return true
            }
        }
        return false
    }

    private val memberSkipKeys = setOf(
        "title", "description", "ownerBadges", "channelThumbnailSupportedRenderers",
        "menu", "trackingParams", "loggingDirectives", "inlinePlaybackEndpoint",
        "navigationEndpoint", "onTap", "richThumbnail", "avatar", "thumbnail",
    )

    private val menuSkipKeys = setOf(
        "thumbnail", "contentImage", "trackingParams", "loggingDirectives",
        "richThumbnail", "channelThumbnail", "channelThumbnailSupportedRenderers",
        "avatar", "description", "inlinePlaybackEndpoint", "thumbnailOverlays",
    )

    private val channelSkipKeys = setOf(
        "thumbnail", "contentImage", "trackingParams", "loggingDirectives",
        "menu", "richThumbnail", "badges", "accessibility", "thumbnailOverlays",
        "inlinePlaybackEndpoint", "description",
    )

    private fun firstImageName(obj: JSONObject?): String {
        if (obj == null) return ""
        val sources = obj.optJSONArray("sources") ?: return obj.optString("iconType")
        val first = sources.optJSONObject(0) ?: return ""
        return first.optJSONObject("clientResource")?.optString("imageName").orEmpty()
    }

    private fun isMembersLabel(s: String): Boolean =
        s.contains("MEMBERS", ignoreCase = true) ||
            s.contains("members only", ignoreCase = true) ||
            s.contains("members first", ignoreCase = true)

    // Detects YouTube channel membership videos ("Members only" / "Members first")
    // without scanning video titles or calling .toString() on JSON subtrees.
    private fun isMembersOnly(node: Any?): Boolean {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("metadataBadgeRenderer")?.let { b ->
                    if (isMembersLabel(b.optString("style")) || isMembersLabel(b.optString("label"))) return true
                }
                node.optJSONObject("badgeViewModel")?.let { b ->
                    if (isMembersLabel(b.optString("badgeStyle")) ||
                        isMembersLabel(b.optString("badgeText")) ||
                        isMembersLabel(b.optString("accessibilityText")) ||
                        isMembersLabel(b.optJSONObject("icon")?.optString("name").orEmpty())
                    ) return true
                }
                node.optJSONObject("thumbnailBadgeViewModel")?.let { b ->
                    if (isMembersLabel(b.optString("badgeStyle")) ||
                        isMembersLabel(b.optString("text")) ||
                        isMembersLabel(firstImageName(b.optJSONObject("icon")))
                    ) return true
                }
                node.optJSONArray("badges")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        if (isMembersOnly(arr.opt(i))) return true
                    }
                }
                node.keys().forEach { k ->
                    if (k !in memberSkipKeys && k != "badges" && isMembersOnly(node.opt(k))) return true
                }
            }
            is JSONArray -> for (i in 0 until node.length()) if (isMembersOnly(node.opt(i))) return true
        }
        return false
    }

    private fun findMenuFeedbackToken(
        node: Any?,
        iconMatch: (String) -> Boolean,
        textMatch: (String) -> Boolean,
    ): String? {
        when (node) {
            is JSONObject -> {
                (node.optJSONObject("menuServiceItemRenderer") ?: node.optJSONObject("menuNavigationItemRenderer"))?.let { m ->
                    val icon = m.optJSONObject("icon")?.optString("iconType").orEmpty()
                    val label = text(m.optJSONObject("text")).orEmpty().lowercase(Locale.ROOT)
                    if (iconMatch(icon) || textMatch(label)) {
                        findFeedbackToken(m)?.let { return it }
                    }
                }
                // newer lockup cards keep the menu as view models
                node.optJSONObject("listItemViewModel")?.let { m ->
                    val iconName = firstImageName(m.optJSONObject("leadingImage"))
                    val label = m.optJSONObject("title")?.optString("content").orEmpty().lowercase(Locale.ROOT)
                    if (iconMatch(iconName) || textMatch(label)) {
                        findFeedbackToken(m)?.let { return it }
                    }
                }
                node.keys().forEach { k ->
                    if (k !in menuSkipKeys) {
                        findMenuFeedbackToken(node.opt(k), iconMatch, textMatch)?.let { return it }
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                findMenuFeedbackToken(node.opt(i), iconMatch, textMatch)?.let { return it }
            }
        }
        return null
    }

    private fun findNotInterestedToken(node: Any?): String? = findMenuFeedbackToken(
        node,
        iconMatch = { it.contains("NOT_INTERESTED") || it == "HIDE" || it.contains("HIDE_") || it.contains("_HIDE") },
        textMatch = { it.contains("not interested") },
    )

    private fun findDontRecommendToken(node: Any?): String? = findMenuFeedbackToken(
        node,
        iconMatch = { it.contains("REMOVE_CIRCLE") || it.contains("DO_NOT_RECOMMEND") || it.contains("DO_NOT_DISTURB") },
        textMatch = { it.contains("don't recommend") || it.contains("do not recommend") },
    )

    private fun findFeedbackToken(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("feedbackEndpoint")?.optString("feedbackToken")?.takeIf { it.isNotBlank() }?.let { return it }
                node.keys().forEach { k -> findFeedbackToken(node.opt(k))?.let { return it } }
            }
            is JSONArray -> for (i in 0 until node.length()) findFeedbackToken(node.opt(i))?.let { return it }
        }
        return null
    }

    // first browseEndpoint / channelId under the node that points at a channel (UC...)
    private fun findChannelId(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("browseEndpoint")?.optString("browseId")
                    ?.takeIf { it.startsWith("UC") && it.length >= 20 }?.let { return it }
                node.optString("channelId")
                    .takeIf { it.startsWith("UC") && it.length >= 20 }?.let { return it }
                node.optString("externalChannelId")
                    .takeIf { it.startsWith("UC") && it.length >= 20 }?.let { return it }
                node.keys().forEach { k ->
                    if (k !in channelSkipKeys) {
                        findChannelId(node.opt(k))?.let { return it }
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) findChannelId(node.opt(i))?.let { return it }
        }
        return null
    }

    // YouTube's newer card layout. Written from the response shape, so it is deliberately lenient.
    private fun parseLockup(l: JSONObject): HomeFeedItem? {
        val type = l.optString("contentType")
        val id = l.optString("contentId").takeIf { it.isNotBlank() } ?: return null
        val isVideo = type.endsWith("_VIDEO")
        val isPlaylist = type.endsWith("_PLAYLIST") || type.endsWith("_MIX")
        if (!isVideo && !isPlaylist) return null

        val meta = l.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
        val title = meta?.optJSONObject("title")?.optString("content")?.takeIf { it.isNotBlank() } ?: return null

        val rows = meta.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
            ?.objs()?.map { row ->
                row.optJSONArray("metadataParts")?.objs()
                    ?.mapNotNull { it.optJSONObject("text")?.optString("content")?.takeIf { s -> s.isNotBlank() } }
                    ?: emptyList()
            } ?: emptyList()
        val channel = rows.firstOrNull()?.joinToString(" • ") ?: ""
        val rest = rows.drop(1).flatten().joinToString(" • ")

        val thumbRoot = l.optJSONObject("contentImage")
        val thumb = findFirst(thumbRoot, "image")?.optJSONArray("sources")?.let { lastThumb(it) } ?: ""
        val badge = findFirst(thumbRoot, "thumbnailBadgeViewModel")?.optString("text")?.takeIf { it.isNotBlank() }

        val avatar = normUrl(
            preferredThumb(findFirst(meta.optJSONObject("image"), "avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources"), 176)
                ?: preferredThumb(findFirst(meta.optJSONObject("image"), "decoratedAvatarViewModel")?.optJSONObject("avatar")?.optJSONObject("avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources"), 176)
                ?: preferredThumb(findFirst(l, "avatarViewModel")?.optJSONObject("image")?.optJSONArray("sources"), 176)
        )

        val niToken = findNotInterestedToken(l)
        val drToken = findDontRecommendToken(l)
        val isMember = isMembersOnly(l)

        val lockupChId = findChannelId(l)
        if (lockupChId != null && channel.isNotBlank()) {
            val cleanCh = channel.substringBefore(" • ").trim()
            if (cleanCh.isNotEmpty()) {
                dev.sparkynox.sparkytube.plugins.api.PluginHooks.recordChannel(lockupChId, cleanCh, null, avatar, false)
            }
        }

        return if (isVideo) {
            // the new layout keeps YouTube's watched line under thumbnailBottomOverlayViewModel
            val progressRoot = findFirst(thumbRoot, "thumbnailBottomOverlayViewModel") ?: thumbRoot
            val seen = (findFirst(progressRoot, "thumbnailOverlayProgressBarViewModel")?.optInt("startPercent", 0) ?: 0).coerceIn(0, 100)
            HomeFeedItem(id, null, title, channel, thumb, avatar, badge ?: "", rest, channelId = lockupChId,
                feedbackToken = niToken, dontRecommendToken = drToken, watchedPercent = seen, membersOnly = isMember)
        } else {
            val firstVideo = findFirst(l, "watchEndpoint")?.optString("videoId")?.takeIf { it.length == 11 }
            HomeFeedItem(firstVideo, id, title, channel, thumb, avatar, "", rest, itemCountText = badge,
                channelId = lockupChId, feedbackToken = niToken, dontRecommendToken = drToken, membersOnly = isMember)
        }
    }

    private fun parsePlaylistLike(r: JSONObject): HomeFeedItem? {
        val playlistId = r.optString("playlistId").takeIf { it.isNotBlank() } ?: return null
        val title = text(r.optJSONObject("title"))?.takeIf { it.isNotBlank() } ?: return null
        val channel = text(r.optJSONObject("longBylineText")) ?: text(r.optJSONObject("shortBylineText")) ?: ""
        val thumbs = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?: r.optJSONObject("thumbnailRenderer")?.optJSONObject("showCustomThumbnailRenderer")
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val count = text(r.optJSONObject("videoCountShortText")) ?: text(r.optJSONObject("videoCountText"))
        return HomeFeedItem(
            videoId = r.optString("videoId").takeIf { it.isNotBlank() }
                ?: r.optJSONObject("navigationEndpoint")?.optJSONObject("watchEndpoint")?.optString("videoId")?.takeIf { it.length == 11 },
            playlistId = playlistId,
            title = title,
            channelName = channel,
            thumbnailUrl = lastThumb(thumbs) ?: "",
            durationText = "",
            viewCountText = "",
            itemCountText = count?.takeIf { it.isNotBlank() },
            channelId = findChannelId(r),
        )
    }

    // Shorts come as shortsLockupViewModel (current) or reelItemRenderer (older), never as a normal video card
    private fun collectShorts(node: Any?, out: MutableList<HomeFeedItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("shortsLockupViewModel")?.let { parseShortLockup(it)?.let(out::add) }
                node.optJSONObject("reelItemRenderer")?.let { parseReelItem(it)?.let(out::add) }
                node.keys().forEach { collectShorts(node.opt(it), out) }
            }
            is JSONArray -> for (i in 0 until node.length()) collectShorts(node.opt(i), out)
        }
    }

    private fun parseShortLockup(l: JSONObject): HomeFeedItem? {
        val id = findFirst(l, "reelWatchEndpoint")?.optString("videoId")?.takeIf { it.length == 11 }
            ?: l.optString("entityId").removePrefix("shorts-shelf-item-").takeIf { it.length == 11 }
            ?: return null
        val overlay = l.optJSONObject("overlayMetadata")
        val title = overlay?.optJSONObject("primaryText")?.optString("content")?.takeIf { it.isNotBlank() } ?: "Short"
        val views = overlay?.optJSONObject("secondaryText")?.optString("content") ?: ""
        val thumb = lastThumb(l.optJSONObject("thumbnail")?.optJSONArray("sources"))
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        return HomeFeedItem(id, null, title, "", thumb, null, "", views, isShort = true, channelId = findChannelId(l))
    }

    private fun parseReelItem(r: JSONObject): HomeFeedItem? {
        val id = r.optString("videoId").takeIf { it.length == 11 } ?: return null
        val title = text(r.optJSONObject("headline")) ?: "Short"
        val thumb = lastThumb(r.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
            ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        return HomeFeedItem(id, null, title, "", thumb, null, "", text(r.optJSONObject("viewCountText")) ?: "", isShort = true, channelId = findChannelId(r))
    }

    private fun parseChips(root: JSONObject): List<FeedChip> {
        val bar = findFirst(root, "feedFilterChipBarRenderer") ?: return emptyList()
        return bar.optJSONArray("contents")?.objs()?.mapNotNull { c ->
            val r = c.optJSONObject("chipCloudChipRenderer") ?: return@mapNotNull null
            val title = text(r.optJSONObject("text")) ?: return@mapNotNull null
            val token = r.optJSONObject("navigationEndpoint")?.optJSONObject("continuationCommand")?.optString("token")
                ?.takeIf { it.isNotBlank() }
            FeedChip(title, token, r.optBoolean("isSelected"))
        } ?: emptyList()
    }

    private fun findContinuationToken(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("continuationItemRenderer")
                    ?.optJSONObject("continuationEndpoint")?.optJSONObject("continuationCommand")
                    ?.optString("token")?.takeIf { it.isNotBlank() }?.let { return it }
                node.keys().forEach { k -> findContinuationToken(node.opt(k))?.let { return it } }
            }
            is JSONArray -> for (i in 0 until node.length()) findContinuationToken(node.opt(i))?.let { return it }
        }
        return null
    }

    // ---------- json helpers

    private fun text(o: JSONObject?): String? {
        if (o == null) return null
        o.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return null
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text") ?: "" }.takeIf { it.isNotBlank() }
    }

    private fun normUrl(raw: String?): String? {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty()) return null
        return if (u.startsWith("//")) "https:$u" else u
    }

    /** Picks a right-sized thumbnail (avoids fetching 1280px/900px assets for mobile cards/avatars, cutting data 3-5x). */
    private fun preferredThumb(a: JSONArray?, maxWidth: Int = 540): String? {
        if (a == null || a.length() == 0) return null
        var bestFits: String? = null
        var bestFitsW = Int.MAX_VALUE
        var bestUnder: String? = null
        var bestUnderW = -1
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val u = normUrl(o.optString("url")) ?: continue
            val w = o.optInt("width", 0)
            if (w <= 0) continue
            if (w <= maxWidth && w > bestUnderW) {
                bestUnderW = w
                bestUnder = u
            }
            if (w in (maxWidth / 2)..(maxWidth + 160) && w < bestFitsW) {
                bestFitsW = w
                bestFits = u
            }
        }
        return bestUnder ?: bestFits ?: normUrl(a.optJSONObject(a.length() - 1)?.optString("url"))
    }

    private fun lastThumb(a: JSONArray?): String? = preferredThumb(a, maxWidth = 540)

    private fun JSONArray.objs(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    /** Depth first search for the first object stored under [key]. */
    private fun findFirst(node: Any?, key: String): JSONObject? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject(key)?.let { return it }
                node.keys().forEach { k -> findFirst(node.opt(k), key)?.let { return it } }
            }
            is JSONArray -> for (i in 0 until node.length()) findFirst(node.opt(i), key)?.let { return it }
        }
        return null
    }
}
