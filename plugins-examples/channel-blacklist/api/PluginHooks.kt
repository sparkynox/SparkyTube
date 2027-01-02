package dev.sparkynox.sparkytube.plugins.api

import android.content.Context

// Compile-only stub matching the @JvmStatic binary-safe hooks in the host app's PluginHooks.
// Not packaged into the plugin DEX; resolved against SparkyTube's real PluginHooks at runtime.
object PluginHooks {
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

    @JvmStatic
    fun openChannelManagerCompose(context: Context, title: String, callbacks: ChannelManagerCallbacks) {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun notifyDataChanged() {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun knownChannels(): List<ChannelEntry> {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun subscribedChannels(): List<ChannelEntry> {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun normalChannels(): List<ChannelEntry> {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun refreshSubscribedChannelsAsync(onDone: Runnable?) {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun addChannelFilter(pluginId: String, id: String, priority: Int, predicate: ChannelPredicate) {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun addActionSetting(
        pluginId: String,
        id: String,
        title: String,
        subtitle: TextProvider,
        section: String,
        onClick: ContextAction,
    ) {
        throw RuntimeException("Stub!")
    }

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
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun addInfoSetting(
        pluginId: String,
        id: String,
        title: String,
        subtitle: TextProvider,
        section: String,
    ) {
        throw RuntimeException("Stub!")
    }

    @JvmStatic
    fun unregisterAll(pluginId: String) {
        throw RuntimeException("Stub!")
    }
}
