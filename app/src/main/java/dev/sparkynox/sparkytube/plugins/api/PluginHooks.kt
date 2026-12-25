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
    private val menuActions = CopyOnWriteArrayList<VideoMenuAction>()

    // Built-in extractor overrides (absent key = default enabled).
    private val builtInFlags = Collections.synchronizedMap(HashMap<String, Boolean>())
    private val builtInOwners = Collections.synchronizedMap(HashMap<String, String>())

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

    /** Enable/disable a built-in extractor ("lazyaria", "lazyaria_backup", "lazyluno", "newpipe"). */
    fun setBuiltInExtractorEnabled(pluginId: String, name: String, enabled: Boolean) {
        val key = name.lowercase()
        builtInFlags[key] = enabled
        builtInOwners[key] = pluginId
    }

    fun isBuiltInEnabled(name: String): Boolean = builtInFlags[name.lowercase()] ?: true

    fun addResolvedTransformer(pluginId: String, id: String, priority: Int = 0, transformer: ResolvedTransformer) {
        resolvedTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        resolvedTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(resolvedTransformers)
    }

    fun addFeedTransformer(pluginId: String, id: String, priority: Int = 0, transformer: FeedTransformer) {
        feedTransformers.removeAll { it.id == id && it.pluginId == pluginId }
        feedTransformers.add(Registered(pluginId, id, priority, transformer))
        sortByPriority(feedTransformers)
    }

    fun hasFeedTransformers(): Boolean = feedTransformers.isNotEmpty()

    fun addQualitySelector(pluginId: String, id: String, priority: Int = 0, selector: QualitySelector) {
        qualitySelectors.removeAll { it.id == id && it.pluginId == pluginId }
        qualitySelectors.add(Registered(pluginId, id, priority, selector))
        sortByPriority(qualitySelectors)
    }

    fun addEventInterceptor(pluginId: String, id: String, priority: Int = 0, interceptor: EventInterceptor) {
        eventInterceptors.removeAll { it.id == id && it.pluginId == pluginId }
        eventInterceptors.add(Registered(pluginId, id, priority, interceptor))
        sortByPriority(eventInterceptors)
    }

    fun addVideoMenuAction(pluginId: String, id: String, label: String, onClick: (Context, HomeFeedItem) -> Unit) {
        menuActions.removeAll { it.id == id && it.pluginId == pluginId }
        menuActions.add(VideoMenuAction(pluginId, id, label, onClick))
    }

    fun videoMenuActions(): List<VideoMenuAction> = menuActions.toList()

    /** Called by NativePlugins when unloading/reloading a plugin. */
    fun unregisterAll(pluginId: String) {
        extractors.removeAll { it.pluginId == pluginId }
        resolvedTransformers.removeAll { it.pluginId == pluginId }
        feedTransformers.removeAll { it.pluginId == pluginId }
        qualitySelectors.removeAll { it.pluginId == pluginId }
        eventInterceptors.removeAll { it.pluginId == pluginId }
        menuActions.removeAll { it.pluginId == pluginId }
        synchronized(builtInOwners) {
            val keys = builtInOwners.filterValues { it == pluginId }.keys.toList()
            keys.forEach { k ->
                builtInOwners.remove(k)
                builtInFlags.remove(k)
            }
        }
    }

    /** Clears every plugin hook and restores all built-in extractors. */
    fun clearAll() {
        extractors.clear()
        resolvedTransformers.clear()
        feedTransformers.clear()
        qualitySelectors.clear()
        eventInterceptors.clear()
        menuActions.clear()
        builtInOwners.clear()
        builtInFlags.clear()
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
