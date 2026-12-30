package dev.sparkynox.sparkytube.plugins.api

import android.content.Context

// Compile-only stub matching app/src/main/java/dev/sparkynox/sparkytube/plugins/api/SparkyPlugin.kt
abstract class SparkyPlugin {
    abstract fun onLoad(host: PluginHost)
    open fun onEvent(name: String, dataJson: String) {}
    open fun onUnload() {}
}

interface PluginHost {
    fun context(): Context
    fun toast(message: String)
    fun videoInfoJson(): String
    fun downloadCurrent()
    fun openUrl(url: String)
    fun runOnUi(r: Runnable)
    fun evaluateJs(js: String)
    fun setUiText(key: String, value: String?)
    fun activity(): android.app.Activity
    fun webView(): android.webkit.WebView
    fun log(message: String)
    fun storageGet(key: String): String?
    fun storageSet(key: String, value: String): Boolean
}
