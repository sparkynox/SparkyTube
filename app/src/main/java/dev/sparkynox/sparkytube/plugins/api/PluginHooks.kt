package dev.sparkynox.sparkytube.plugins.api

import android.content.Context
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.logs.LogRecorder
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

    const val EXTRACTOR_LAZYARIA = "lazyaria"
    const val EXTRACTOR_LAZYARIA_BACKUP = "lazyaria_backup"
    const val EXTRACTOR_LAZYLUNO = "lazyluno"
    const val EXTRACTOR_NEWPIPE = "newpipe"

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
        fun onRequest(path: String, body: org.json.JSONObject, clientName: String): org.json.JSONObject? = null
        /** Return modified response JSON, or null to keep original. */
        fun onResponse(path: String, response: org.json.JSONObject, clientName: String): org.json.JSONObject? = null
    }

    /** Declarative Compose UI slot content injected directly into SparkyTube screens. */
    class UiSlot(
        val pluginId: String,
        val id: String,
        val slot: String, // "home_top", "watch_below_player", "player_overlay", "settings_top", "library_top"
        val priority: Int,
        val content: @androidx.compose.runtime.Composable (Context) -> Unit,
    )

    /** Declarative custom setting row injected into Settings -> Plugin Settings. */
    sealed class PluginSetting(
        val pluginId: String,
        val id: String,
        val title: String,
        val subtitle: () -> String,
    ) {
        class Toggle(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
            val get: () -> Boolean, val set: (Boolean) -> Unit,
        ) : PluginSetting(pluginId, id, title, subtitle)

        class Action(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
            val onClick: (Context) -> Unit,
        ) : PluginSetting(pluginId, id, title, subtitle)

        class Info(
            pluginId: String, id: String, title: String, subtitle: () -> String = { "" },
        ) : PluginSetting(pluginId, id, title, subtitle)
    }

    data class VideoMenuAction(
        val pluginId: String,
        val id: String,
        val label: String,
        val onClick: (Context, HomeFeedItem) -> Unit,
    )

    private class Registered<T>(val pluginId: String, val id: String, val priority: Int, val value: T)

    private val extractors = CopyOnWriteArrayList<Registered<CustomExtractor>>()
    private val resolvedTransformers = CopyOnWriteArrayList<Registered<ResolvedTransformer>>()
    private val feedTransformers = CopyOnWriteArrayList<Registered<FeedTransformer>>()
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
    }

    fun removeSetting(id: String) {
        settings.removeAll { it.id == id }
    }

    fun pluginSettings(): List<PluginSetting> = settings.toList()

    fun getAppPrefs(context: Context, name: String = "sparkytube_settings"): android.content.SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    // ── Feature toggles (add/disable/override built-in features) ─────────────
    fun setFeatureEnabled(pluginId: String, feature: String, enabled: Boolean) {
        val key = feature.lowercase()
        featureFlags[key] = enabled
        featureOwners[key] = pluginId
    }

    fun isFeatureEnabled(feature: String): Boolean = featureFlags[feature.lowercase()] ?: true

    // ── UI Text overrides (any key used via UiText.get) ──────────────────────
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

    fun interceptInnerTubeRequest(path: String, body: org.json.JSONObject, clientName: String): org.json.JSONObject {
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

    fun interceptInnerTubeResponse(path: String, response: org.json.JSONObject, clientName: String): org.json.JSONObject {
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
        body: org.json.JSONObject,
        clientName: String = "WEB",
        clientNameId: String = "1",
        clientVersion: String? = null,
        userAgent: String? = null,
        apiKey: String? = null,
        extraClientFields: Map<String, Any> = emptyMap(),
        embedUrl: String? = null,
        clientScreen: String? = null,
        poToken: String? = null,
    ): org.json.JSONObject {
        return if (clientVersion != null && userAgent != null) {
            dev.sparkynox.sparkytube.homefeed.InnerTubeClient.postCustom(
                path = path, body = body, clientName = clientName, clientNameId = clientNameId,
                clientVersion = clientVersion, userAgent = userAgent, apiKey = apiKey,
                extraClientFields = extraClientFields, embedUrl = embedUrl,
                clientScreen = clientScreen, poToken = poToken,
            )
        } else {
            dev.sparkynox.sparkytube.homefeed.InnerTubeClient.post(
                path = path, body = body, clientName = clientName, clientNameId = clientNameId,
                clientVersionOverride = clientVersion, userAgentOverride = userAgent,
            )
        }
    }

    fun innerTubeGet(url: String, userAgent: String? = null): Int =
        dev.sparkynox.sparkytube.homefeed.InnerTubeClient.rawGet(url, userAgent)

    /** Called by NativePlugins when unloading/reloading a plugin. */
    fun unregisterAll(pluginId: String) {
        extractors.removeAll { it.pluginId == pluginId }
        resolvedTransformers.removeAll { it.pluginId == pluginId }
        feedTransformers.removeAll { it.pluginId == pluginId }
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
    }

    /** Clears every plugin hook and restores all built-in extractors, features, and UI text. */
    fun clearAll() {
        extractors.clear()
        resolvedTransformers.clear()
        feedTransformers.clear()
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
