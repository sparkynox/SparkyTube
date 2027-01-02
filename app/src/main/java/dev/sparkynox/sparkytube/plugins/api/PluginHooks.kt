package dev.sparkynox.sparkytube.plugins.api

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.search.SearchHit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * System-level extension hooks for native (Kotlin/dex) plugins.
 * Kept separate from [SparkyPlugin] / [PluginHost] so existing compiled plugins remain binary-compatible.
 *
 * Plugins register hooks using their pluginId; [dev.sparkynox.sparkytube.plugins.NativePlugins]
 * automatically unregisters every hook and resets built-in flags whenever plugins reload or turn off.
 */
object PluginHooks {
    private const val TAG = "PluginHooks"
    private const val CHANNELS_PREFS = "sparky_channel_directory"
    private const val CHANNELS_KEY = "entries_v1"
    private const val MAX_NORMAL_CHANNELS = 400

    const val EXTRACTOR_LAZYARIA = "lazyaria"
    const val EXTRACTOR_LAZYARIA_BACKUP = "lazyaria_backup"
    const val EXTRACTOR_LAZYLUNO = "lazyluno"
    const val EXTRACTOR_NEWPIPE = "newpipe"

    // ── Cross-classloader safe SAM interfaces (live in plugins.api, never duplicated in plugin dex) ──
    fun interface TextProvider {
        fun get(): String
    }

    fun interface BoolGetter {
        fun get(): Boolean
    }

    fun interface BoolSetter {
        fun set(value: Boolean)
    }

    fun interface ContextAction {
        fun run(context: Context)
    }

    fun interface ChannelPredicate {
        /** Return true to hide this channel and its videos/shorts/posts/search results everywhere. */
        fun shouldBlock(channelId: String, channelName: String, handle: String): Boolean
    }

    class ChannelEntry(
        val id: String,
        val name: String,
        val handle: String,
        val avatarUrl: String,
        val subscribed: Boolean,
    )

    interface ChannelManagerCallbacks {
        fun getBlocked(): List<ChannelEntry>
        fun block(entry: ChannelEntry)
        fun unblock(entry: ChannelEntry)
    }

    fun interface CustomExtractor {
        /** Return a [StreamExtractor.ResolvedStream] to handle playback, or null to pass to the next extractor. */
        suspend fun resolve(context: Context, videoId: String): StreamExtractor.ResolvedStream?
    }

    fun interface ResolvedTransformer {
        /** Mutate or replace a resolved stream (add/remove/reorder qualities, tweak URLs, etc.). Return null to discard it. */
        fun transform(videoId: String, resolved: StreamExtractor.ResolvedStream): StreamExtractor.ResolvedStream?
    }

    fun interface FeedTransformer {
        /** Filter, reorder, inject, or transform items on Home, Trending, Shorts, Up Next, Mix, and Channel feeds. */
        fun transform(items: List<HomeFeedItem>): List<HomeFeedItem>
    }

    fun interface SearchTransformer {
        /** Filter, reorder, or transform Search results (videos, playlists, channels). */
        fun transform(hits: List<SearchHit>): List<SearchHit>
    }

    fun interface WatchInfoTransformer {
        /** Modify Watch screen metadata before display. */
        fun transform(videoId: String, info: InnerTubeClient.WatchInfo): InnerTubeClient.WatchInfo
    }

    fun interface QualitySelector {
        /** Return a custom initial/auto [StreamExtractor.QualityOption], or null to let SparkyTube pick. */
        fun pick(qualities: List<StreamExtractor.QualityOption>, dataSaver: Boolean): StreamExtractor.QualityOption?
    }

    fun interface EventInterceptor {
        /** Return modified dataJson to continue emitting, or null to cancel/suppress the event. */
        fun intercept(name: String, dataJson: String): String?
    }

    /** Intercept/modify/block ANY InnerTube API request or response. */
    interface InnerTubeInterceptor {
        /** Return modified body JSON to send, or null to keep original. Throw to abort the request. */
        fun onRequest(path: String, body: JSONObject, clientName: String): JSONObject? = null
        /** Return modified response JSON, or null to keep original. */
        fun onResponse(path: String, response: JSONObject, clientName: String): JSONObject? = null
    }

    /** Declarative Compose UI slot content injected directly into SparkyTube screens. */
    class UiSlot(
        val pluginId: String,
        val id: String,
        val slot: String, // "home_top", "watch_below_player", "player_overlay", "settings_top", "library_top"
        val priority: Int,
        val content: @androidx.compose.runtime.Composable (Context) -> Unit,
    )

    /** Declarative custom setting row injected into Settings -> target section (default: "plugin_settings"). */
    sealed class PluginSetting(
        val pluginId: String,
        val id: String,
        val title: String,
        val subtitle: () -> String,
        val section: String = "plugin_settings",
    ) {
        class Toggle(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
            val get: () -> Boolean, val set: (Boolean) -> Unit,
            section: String = "plugin_settings",
        ) : PluginSetting(pluginId, id, title, subtitle, section)

        class Action(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
            val onClick: (Context) -> Unit,
            section: String = "plugin_settings",
        ) : PluginSetting(pluginId, id, title, subtitle, section)

        class Info(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
            section: String = "plugin_settings",
        ) : PluginSetting(pluginId, id, title, subtitle, section)
    }

    data class VideoMenuAction(
        val pluginId: String,
        val id: String,
        val label: String,
        val onClick: (Context, HomeFeedItem) -> Unit,
    )

    private class Registered<T>(val pluginId: String, val id: String, val priority: Int, val value: T)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(Dispatchers.IO)

    /** Bumped by [notifyDataChanged] so Compose feeds/search/settings recompose immediately. */
    var dataRevision by mutableIntStateOf(0)
        private set

    @JvmStatic
    fun notifyDataChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dataRevision++
        } else {
            mainHandler.post { dataRevision++ }
        }
    }

    private val extractors = CopyOnWriteArrayList<Registered<CustomExtractor>>()
    private val resolvedTransformers = CopyOnWriteArrayList<Registered<ResolvedTransformer>>()
    private val feedTransformers = CopyOnWriteArrayList<Registered<FeedTransformer>>()
    private val searchTransformers = CopyOnWriteArrayList<Registered<SearchTransformer>>()
    private val watchInfoTransformers = CopyOnWriteArrayList<Registered<WatchInfoTransformer>>()
    private val channelFilters = CopyOnWriteArrayList<Registered<ChannelPredicate>>()
    private val qualitySelectors = CopyOnWriteArrayList<Registered<QualitySelector>>()
    private val eventInterceptors = CopyOnWriteArrayList<Registered<EventInterceptor>>()
    private val innerTubeInterceptors = CopyOnWriteArrayList<Registered<InnerTubeInterceptor>>()
    private val uiSlots = CopyOnWriteArrayList<UiSlot>()
    private val settings = CopyOnWriteArrayList<PluginSetting>()
    private val menuActions = CopyOnWriteArrayList<VideoMenuAction>()

    // Built-in extractor & feature overrides (absent key = default enabled).
    private val builtInFlags = Collections.synchronizedMap(HashMap<String, Boolean>())
    private val builtInOwners = Collections.synchronizedMap(HashMap<String, String>())
    private val featureFlags = Collections.synchronizedMap(HashMap<String, Boolean>())
    private val featureOwners = Collections.synchronizedMap(HashMap<String, String>())
    private val textOwners = Collections.synchronizedMap(HashMap<String, String>())

    // Lightweight known-channel directory (subscribed + discovered from feeds/search/watch).
    private val channelLock = Any()
    private val channelMap = LinkedHashMap<String, ChannelEntry>()
    @Volatile private var channelPrefs: SharedPreferences? = null
    @Volatile private var channelDirLoaded = false
    @Volatile private var savePending = false

    @JvmStatic
    fun initChannelDirectory(context: Context) {
        if (channelPrefs == null) {
            channelPrefs = context.applicationContext.getSharedPreferences(CHANNELS_PREFS, Context.MODE_PRIVATE)
        }
        if (channelDirLoaded) return
        synchronized(channelLock) {
            if (channelDirLoaded) return
            val raw = channelPrefs?.getString(CHANNELS_KEY, null).orEmpty()
            if (raw.isNotEmpty()) {
                runCatching {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id").trim()
                        val name = o.optString("name").trim()
                        if (id.isEmpty() || name.isEmpty()) continue
                        channelMap[id] = ChannelEntry(
                            id = id,
                            name = name,
                            handle = o.optString("handle").trim(),
                            avatarUrl = o.optString("avatar").trim(),
                            subscribed = o.optBoolean("sub", false),
                        )
                    }
                }
            }
            channelDirLoaded = true
        }
    }

    @JvmStatic
    fun recordChannel(id: String?, name: String?, handle: String?, avatarUrl: String?, subscribed: Boolean) {
        val cleanId = id?.trim().orEmpty()
        val cleanName = name?.trim().orEmpty()
        if (cleanId.isEmpty() || cleanName.isEmpty()) return
        val cleanHandle = handle?.trim().orEmpty().let {
            if (it.isNotEmpty() && !it.startsWith("@")) "@$it" else it
        }
        val cleanAvatar = avatarUrl?.trim().orEmpty().let {
            if (it.startsWith("//")) "https:$it" else it
        }
        var changed = false
        synchronized(channelLock) {
            val prev = channelMap[cleanId]
            val merged = ChannelEntry(
                id = cleanId,
                name = cleanName.ifEmpty { prev?.name.orEmpty() },
                handle = cleanHandle.ifEmpty { prev?.handle.orEmpty() },
                avatarUrl = cleanAvatar.ifEmpty { prev?.avatarUrl.orEmpty() },
                subscribed = subscribed || (prev?.subscribed == true),
            )
            if (prev == null ||
                prev.name != merged.name ||
                prev.handle != merged.handle ||
                prev.avatarUrl != merged.avatarUrl ||
                prev.subscribed != merged.subscribed
            ) {
                channelMap[cleanId] = merged
                trimNormalChannelsLocked()
                changed = true
            }
        }
        if (changed) scheduleChannelSave()
    }

    fun replaceSubscribedChannels(list: List<ChannelEntry>) {
        val freshIds = list.map { it.id }.toSet()
        var changed = false
        synchronized(channelLock) {
            for ((k, v) in channelMap.entries.toList()) {
                if (v.subscribed && k !in freshIds) {
                    channelMap[k] = ChannelEntry(v.id, v.name, v.handle, v.avatarUrl, false)
                    changed = true
                }
            }
            for (c in list) {
                if (c.id.isBlank() || c.name.isBlank()) continue
                val prev = channelMap[c.id]
                val handle = c.handle.ifBlank { prev?.handle.orEmpty() }
                val avatar = c.avatarUrl.ifBlank { prev?.avatarUrl.orEmpty() }
                val merged = ChannelEntry(c.id, c.name, handle, avatar, true)
                if (prev == null ||
                    prev.name != merged.name ||
                    prev.handle != merged.handle ||
                    prev.avatarUrl != merged.avatarUrl ||
                    !prev.subscribed
                ) {
                    channelMap[c.id] = merged
                    changed = true
                }
            }
            trimNormalChannelsLocked()
        }
        if (changed) scheduleChannelSave()
    }

    private fun trimNormalChannelsLocked() {
        val normals = channelMap.values.filter { !it.subscribed }
        if (normals.size <= MAX_NORMAL_CHANNELS) return
        val drop = normals.size - MAX_NORMAL_CHANNELS
        var removed = 0
        val it = channelMap.entries.iterator()
        while (it.hasNext() && removed < drop) {
            if (!it.next().value.subscribed) {
                it.remove()
                removed++
            }
        }
    }

    private fun scheduleChannelSave() {
        val sp = channelPrefs ?: return
        if (savePending) return
        savePending = true
        mainHandler.postDelayed({
            savePending = false
            val snapshot = synchronized(channelLock) { channelMap.values.toList() }
            ioScope.launch {
                runCatching {
                    val arr = JSONArray()
                    for (c in snapshot) {
                        arr.put(
                            JSONObject()
                                .put("id", c.id)
                                .put("name", c.name)
                                .put("handle", c.handle)
                                .put("avatar", c.avatarUrl)
                                .put("sub", c.subscribed),
                        )
                    }
                    sp.edit().putString(CHANNELS_KEY, arr.toString()).apply()
                }
            }
        }, 1200L)
    }

    @JvmStatic
    fun knownChannels(): List<ChannelEntry> = synchronized(channelLock) {
        channelMap.values.sortedWith(compareByDescending<ChannelEntry> { it.subscribed }.thenBy { it.name.lowercase() })
    }

    @JvmStatic
    fun subscribedChannels(): List<ChannelEntry> = synchronized(channelLock) {
        channelMap.values.filter { it.subscribed }.sortedBy { it.name.lowercase() }
    }

    @JvmStatic
    fun normalChannels(): List<ChannelEntry> = synchronized(channelLock) {
        channelMap.values.filter { !it.subscribed }.sortedBy { it.name.lowercase() }
    }

    /** Refreshes subscribed channels (with @handles & avatars) from InnerTube off the main thread. */
    @JvmStatic
    fun refreshSubscribedChannelsAsync(onDone: Runnable?) {
        ioScope.launch {
            runCatching { InnerTubeClient.fetchSubscribedChannels() }
            if (onDone != null) mainHandler.post(onDone)
        }
    }

    @Volatile internal var activeChannelManagerTitle: String = "Channel BlackList"
    @Volatile internal var activeChannelManagerCallbacks: ChannelManagerCallbacks? = null
    private val avatarFetchAttempted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Opens SparkyTube's native Material 3 Compose channel-blacklist manager UI on behalf of a DEX plugin. */
    @JvmStatic
    fun openChannelManagerCompose(context: Context, title: String, callbacks: ChannelManagerCallbacks) {
        activeChannelManagerTitle = title.ifBlank { "Channel BlackList" }
        activeChannelManagerCallbacks = callbacks
        val intent = android.content.Intent(
            context,
            dev.sparkynox.sparkytube.plugins.ui.ChannelManagerActivity::class.java,
        )
        if (context !is android.app.Activity) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** Lazily fetches a missing channel avatar once per session, caches it in channelMap, and returns it on the main thread. */
    fun fetchMissingChannelAvatarAsync(channelId: String, onDone: ((String) -> Unit)?) {
        val cid = channelId.trim()
        if (!cid.startsWith("UC") || cid.length < 20) return
        val existing = synchronized(channelLock) { channelMap[cid]?.avatarUrl.orEmpty() }
        if (existing.isNotBlank()) {
            if (onDone != null) mainHandler.post { onDone(existing) }
            return
        }
        if (!avatarFetchAttempted.add(cid)) return
        ioScope.launch {
            val raw = runCatching { InnerTubeClient.fetchChannelAvatar(cid) }.getOrNull().orEmpty().trim()
            val clean = if (raw.startsWith("//")) "https:$raw" else raw
            if (clean.startsWith("http")) {
                var changed = false
                synchronized(channelLock) {
                    val prev = channelMap[cid]
                    if (prev != null && prev.avatarUrl.isBlank()) {
                        channelMap[cid] = ChannelEntry(prev.id, prev.name, prev.handle, clean, prev.subscribed)
                        changed = true
                    }
                }
                if (changed) scheduleChannelSave()
                if (onDone != null) mainHandler.post { onDone(clean) }
            }
        }
    }

    // ── Extractors (full add / remove / change) ──────────────────────────────
    fun addExtractor(pluginId: String, id: String, priority: Int = 0, extractor: CustomExtractor) {
        extractors.removeAll { it.id == id && it.pluginId == pluginId }
        extractors.add(Registered(pluginId, id, priority, extractor))
        sortByPriority(extractors)
    }

    fun removeExtractor(id: String) {
        extractors.removeAll { it.id == id }
    }

    fun clearExtractors() {
        extractors.clear()
    }

    fun registeredExtractorIds(): List<String> = extractors.map { "${it.pluginId}/${it.id}" }

    /** Enable/disable a built-in extractor ("lazyaria", "lazyaria_backup", "lazyluno", "newpipe"). */
    fun setBuiltInExtractorEnabled(pluginId: String, name: String, enabled: Boolean) {
        val key = name.lowercase()
        builtInFlags[key] = enabled
        builtInOwners[key] = pluginId
    }

    fun clearBuiltInExtractorOverrides() {
        builtInFlags.clear()
        builtInOwners.clear()
    }

    fun isBuiltInEnabled(name: String): Boolean = builtInFlags[name.lowercase()] ?: true

    fun addResolvedTransformer(pluginId: String, id: String, priority: Int = 0, transformer: ResolvedTransformer) {
        resolvedTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        resolvedTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(resolvedTransformers)
    }

    fun removeResolvedTransformer(id: String) {
        resolvedTransformers.removeAll { it.id == id }
    }

    fun addFeedTransformer(pluginId: String, id: String, priority: Int = 0, transformer: FeedTransformer) {
        feedTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        feedTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(feedTransformers)
    }

    fun removeFeedTransformer(id: String) {
        feedTransformers.removeAll { it.id == id }
    }

    fun hasFeedTransformers(): Boolean = feedTransformers.isNotEmpty()

    // ── Search & Watch transformers ──────────────────────────────────────────
    @JvmStatic
    fun addSearchTransformer(pluginId: String, id: String, priority: Int, transformer: SearchTransformer) {
        searchTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        searchTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(searchTransformers)
        notifyDataChanged()
    }

    @JvmStatic
    fun removeSearchTransformer(id: String) {
        searchTransformers.removeAll { it.id == id }
        notifyDataChanged()
    }

    @JvmStatic
    fun addWatchInfoTransformer(pluginId: String, id: String, priority: Int, transformer: WatchInfoTransformer) {
        watchInfoTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        watchInfoTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(watchInfoTransformers)
    }

    @JvmStatic
    fun removeWatchInfoTransformer(id: String) {
        watchInfoTransformers.removeAll { it.id == id }
    }

    // ── Universal channel filters (feeds + shorts + up next + search + posts) ──
    @JvmStatic
    fun addChannelFilter(pluginId: String, id: String, priority: Int, predicate: ChannelPredicate) {
        channelFilters.removeAll { it.id == id && it.pluginId == pluginId }
        channelFilters.add(Registered(pluginId, id, priority, predicate))
        sortByPriority(channelFilters)
        notifyDataChanged()
    }

    @JvmStatic
    fun removeChannelFilter(id: String) {
        channelFilters.removeAll { it.id == id }
        notifyDataChanged()
    }

    @JvmStatic
    fun hasChannelFilters(): Boolean = channelFilters.isNotEmpty()

    @JvmStatic
    fun isChannelBlocked(channelId: String?, channelName: String?, handle: String?): Boolean {
        if (channelFilters.isEmpty()) return false
        val id = channelId.orEmpty()
        val name = channelName.orEmpty()
        val h = handle.orEmpty()
        for (entry in channelFilters) {
            try {
                if (entry.value.shouldBlock(id, name, h)) return true
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "channel filter ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return false
    }

    fun addQualitySelector(pluginId: String, id: String, priority: Int = 0, selector: QualitySelector) {
        qualitySelectors.removeAll { it.id == id && it.pluginId == pluginId }
        qualitySelectors.add(Registered(pluginId, id, priority, selector))
        sortByPriority(qualitySelectors)
    }

    fun removeQualitySelector(id: String) {
        qualitySelectors.removeAll { it.id == id }
    }

    // ── Events & Video menu ──────────────────────────────────────────────────
    fun addEventInterceptor(pluginId: String, id: String, priority: Int = 0, interceptor: EventInterceptor) {
        eventInterceptors.removeAll { it.id == id && it.pluginId == pluginId }
        eventInterceptors.add(Registered(pluginId, id, priority, interceptor))
        sortByPriority(eventInterceptors)
    }

    fun addVideoMenuAction(pluginId: String, id: String, label: String, onClick: (Context, HomeFeedItem) -> Unit) {
        menuActions.removeAll { it.id == id && it.pluginId == pluginId }
        menuActions.add(VideoMenuAction(pluginId, id, label, onClick))
    }

    fun removeVideoMenuAction(id: String) {
        menuActions.removeAll { it.id == id }
    }

    fun videoMenuActions(): List<VideoMenuAction> = menuActions.toList()

    // ── UI Compose Slots (inject real Compose UI into screens) ───────────────
    fun addUiSlot(
        pluginId: String,
        id: String,
        slot: String,
        priority: Int = 0,
        content: @androidx.compose.runtime.Composable (Context) -> Unit,
    ) {
        uiSlots.removeAll { it.id == id && it.pluginId == pluginId }
        uiSlots.add(UiSlot(pluginId, id, slot, priority, content))
        val sorted = uiSlots.sortedByDescending { it.priority }
        uiSlots.clear()
        uiSlots.addAll(sorted)
    }

    fun removeUiSlot(id: String) {
        uiSlots.removeAll { it.id == id }
    }

    fun uiSlots(slot: String): List<UiSlot> = uiSlots.filter { it.slot == slot }

    // ── Settings (add / remove / change custom rows & read/write app prefs) ──
    fun addSetting(setting: PluginSetting) {
        settings.removeAll { it.id == setting.id && it.pluginId == setting.pluginId }
        settings.add(setting)
        notifyDataChanged()
    }

    /** Binary-safe helper for DEX plugins (no kotlin.Function* crossing ClassLoaders). */
    @JvmStatic
    fun addActionSetting(
        pluginId: String,
        id: String,
        title: String,
        subtitle: TextProvider,
        section: String,
        onClick: ContextAction,
    ) {
        addSetting(
            PluginSetting.Action(
                pluginId = pluginId,
                id = id,
                title = title,
                subtitle = { subtitle.get() },
                onClick = { ctx -> onClick.run(ctx) },
                section = section.trim().lowercase().ifEmpty { "plugin_settings" },
            ),
        )
    }

    /** Binary-safe helper for DEX plugins (no kotlin.Function* crossing ClassLoaders). */
    @JvmStatic
    fun addToggleSetting(
        pluginId: String,
        id: String,
        title: String,
        subtitle: TextProvider,
        section: String,
        getter: BoolGetter,
        setter: BoolSetter,
    ) {
        addSetting(
            PluginSetting.Toggle(
                pluginId = pluginId,
                id = id,
                title = title,
                subtitle = { subtitle.get() },
                get = { getter.get() },
                set = { v -> setter.set(v) },
                section = section.trim().lowercase().ifEmpty { "plugin_settings" },
            ),
        )
    }

    /** Binary-safe helper for DEX plugins (no kotlin.Function* crossing ClassLoaders). */
    @JvmStatic
    fun addInfoSetting(
        pluginId: String,
        id: String,
        title: String,
        subtitle: TextProvider,
        section: String,
    ) {
        addSetting(
            PluginSetting.Info(
                pluginId = pluginId,
                id = id,
                title = title,
                subtitle = { subtitle.get() },
                section = section.trim().lowercase().ifEmpty { "plugin_settings" },
            ),
        )
    }

    @JvmStatic
    fun removeSetting(id: String) {
        settings.removeAll { it.id == id }
        notifyDataChanged()
    }

    fun pluginSettings(): List<PluginSetting> = settings.toList()

    fun pluginSettingsForSection(section: String): List<PluginSetting> {
        val key = section.trim().lowercase()
        return settings.filter { it.section.trim().lowercase() == key }
    }

    @JvmStatic
    fun getAppPrefs(context: Context, name: String): SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    fun getAppPrefs(context: Context): SharedPreferences = getAppPrefs(context, "sparkytube_settings")

    // ── Feature toggles (add/disable/override built-in features) ─────────────
    @JvmStatic
    fun setFeatureEnabled(pluginId: String, feature: String, enabled: Boolean) {
        val key = feature.lowercase()
        featureFlags[key] = enabled
        featureOwners[key] = pluginId
        notifyDataChanged()
    }

    @JvmStatic
    fun isFeatureEnabled(feature: String): Boolean = featureFlags[feature.lowercase()] ?: true

    // ── UI Text overrides (any key used via UiText.get) ──────────────────────
    @JvmStatic
    fun setUiText(pluginId: String, key: String, value: String?) {
        if (value == null) {
            textOwners.remove(key)
        } else {
            textOwners[key] = pluginId
        }
        dev.sparkynox.sparkytube.ui.UiText.set(key, value)
    }

    // ── Full InnerTube access & request/response interceptors ────────────────
    fun addInnerTubeInterceptor(pluginId: String, id: String, priority: Int = 0, interceptor: InnerTubeInterceptor) {
        innerTubeInterceptors.removeAll { it.id == id && it.pluginId == pluginId }
        innerTubeInterceptors.add(Registered(pluginId, id, priority, interceptor))
        sortByPriority(innerTubeInterceptors)
    }

    fun removeInnerTubeInterceptor(id: String) {
        innerTubeInterceptors.removeAll { it.id == id }
    }

    fun interceptInnerTubeRequest(path: String, body: JSONObject, clientName: String): JSONObject {
        if (innerTubeInterceptors.isEmpty()) return body
        var current = body
        for (entry in innerTubeInterceptors) {
            try {
                entry.value.onRequest(path, current, clientName)?.let { current = it }
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "innertube onRequest ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun interceptInnerTubeResponse(path: String, response: JSONObject, clientName: String): JSONObject {
        if (innerTubeInterceptors.isEmpty()) return response
        var current = response
        for (entry in innerTubeInterceptors) {
            try {
                entry.value.onResponse(path, current, clientName)?.let { current = it }
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "innertube onResponse ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun innerTubePost(
        path: String,
        body: JSONObject,
        clientName: String = "WEB",
        clientNameId: String = "1",
        clientVersion: String? = null,
        userAgent: String? = null,
        apiKey: String? = null,
        extraClientFields: Map<String, Any> = emptyMap(),
        embedUrl: String? = null,
        clientScreen: String? = null,
        poToken: String? = null,
    ): JSONObject {
        return if (clientVersion != null && userAgent != null) {
            InnerTubeClient.postCustom(
                path = path, body = body, clientName = clientName, clientNameId = clientNameId,
                clientVersion = clientVersion, userAgent = userAgent, apiKey = apiKey,
                extraClientFields = extraClientFields, embedUrl = embedUrl,
                clientScreen = clientScreen, poToken = poToken,
            )
        } else {
            InnerTubeClient.post(
                path = path, body = body, clientName = clientName, clientNameId = clientNameId,
                clientVersionOverride = clientVersion, userAgentOverride = userAgent,
            )
        }
    }

    fun innerTubeGet(url: String, userAgent: String? = null): Int =
        InnerTubeClient.rawGet(url, userAgent)

    /** Called by NativePlugins when unloading/reloading a plugin. */
    @JvmStatic
    fun unregisterAll(pluginId: String) {
        extractors.removeAll { it.pluginId == pluginId }
        resolvedTransformers.removeAll { it.pluginId == pluginId }
        feedTransformers.removeAll { it.pluginId == pluginId }
        searchTransformers.removeAll { it.pluginId == pluginId }
        watchInfoTransformers.removeAll { it.pluginId == pluginId }
        channelFilters.removeAll { it.pluginId == pluginId }
        qualitySelectors.removeAll { it.pluginId == pluginId }
        eventInterceptors.removeAll { it.pluginId == pluginId }
        innerTubeInterceptors.removeAll { it.pluginId == pluginId }
        uiSlots.removeAll { it.pluginId == pluginId }
        settings.removeAll { it.pluginId == pluginId }
        menuActions.removeAll { it.pluginId == pluginId }
        synchronized(builtInOwners) {
            builtInOwners.filterValues { it == pluginId }.keys.toList().forEach { k ->
                builtInOwners.remove(k)
                builtInFlags.remove(k)
            }
        }
        synchronized(featureOwners) {
            featureOwners.filterValues { it == pluginId }.keys.toList().forEach { k ->
                featureOwners.remove(k)
                featureFlags.remove(k)
            }
        }
        synchronized(textOwners) {
            textOwners.filterValues { it == pluginId }.keys.toList().forEach { k ->
                textOwners.remove(k)
                dev.sparkynox.sparkytube.ui.UiText.set(k, null)
            }
        }
        notifyDataChanged()
    }

    /** Clears every plugin hook and restores all built-in extractors, features, and UI text. */
    fun clearAll() {
        extractors.clear()
        resolvedTransformers.clear()
        feedTransformers.clear()
        searchTransformers.clear()
        watchInfoTransformers.clear()
        channelFilters.clear()
        qualitySelectors.clear()
        eventInterceptors.clear()
        innerTubeInterceptors.clear()
        uiSlots.clear()
        settings.clear()
        menuActions.clear()
        builtInOwners.clear()
        builtInFlags.clear()
        featureOwners.clear()
        featureFlags.clear()
        textOwners.clear()
        dev.sparkynox.sparkytube.ui.UiText.clearAll()
        notifyDataChanged()
    }

    suspend fun resolveCustom(context: Context, videoId: String): StreamExtractor.ResolvedStream? {
        for (entry in extractors) {
            try {
                entry.value.resolve(context, videoId)?.let {
                    LogRecorder.i(TAG, "extractor ${entry.pluginId}/${entry.id} resolved $videoId")
                    return it
                }
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "extractor ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return null
    }

    fun transformResolved(videoId: String, initial: StreamExtractor.ResolvedStream?): StreamExtractor.ResolvedStream? {
        var current = initial ?: return null
        for (entry in resolvedTransformers) {
            try {
                current = entry.value.transform(videoId, current) ?: return null
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "resolved transformer ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun transformFeed(items: List<HomeFeedItem>): List<HomeFeedItem> {
        if (feedTransformers.isEmpty()) return items
        var current = items
        for (entry in feedTransformers) {
            try {
                current = entry.value.transform(current)
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "feed transformer ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun transformSearch(hits: List<SearchHit>): List<SearchHit> {
        if (channelFilters.isEmpty() && searchTransformers.isEmpty()) return hits
        var current = if (channelFilters.isEmpty()) hits else hits.filterNot { hit ->
            when (hit) {
                is SearchHit.Video -> isChannelBlocked(hit.item.channelId, hit.item.channelName, null)
                is SearchHit.Playlist -> isChannelBlocked(hit.item.channelId, hit.item.channelName, null)
                is SearchHit.Channel -> isChannelBlocked(hit.id, hit.name, hit.handle)
            }
        }
        for (entry in searchTransformers) {
            try {
                current = entry.value.transform(current)
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "search transformer ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun transformWatchInfo(videoId: String, info: InnerTubeClient.WatchInfo): InnerTubeClient.WatchInfo {
        if (watchInfoTransformers.isEmpty()) return info
        var current = info
        for (entry in watchInfoTransformers) {
            try {
                current = entry.value.transform(videoId, current)
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "watch transformer ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    fun pickQuality(qualities: List<StreamExtractor.QualityOption>, dataSaver: Boolean): StreamExtractor.QualityOption? {
        for (entry in qualitySelectors) {
            try {
                entry.value.pick(qualities, dataSaver)?.let { return it }
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "quality selector ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return null
    }

    fun interceptEvent(name: String, dataJson: String): String? {
        var current = dataJson
        for (entry in eventInterceptors) {
            try {
                current = entry.value.intercept(name, current) ?: return null
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "event interceptor ${entry.pluginId}/${entry.id} threw", t)
            }
        }
        return current
    }

    private fun <T> sortByPriority(list: CopyOnWriteArrayList<Registered<T>>) {
        val sorted = list.sortedByDescending { it.priority }
        list.clear()
        list.addAll(sorted)
    }
}
