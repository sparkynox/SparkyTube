package dev.sparkynox.sparkytube.history

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.privacy.IncognitoMode

/**
 * Last-resort watch history fallback when InnerTubeHistory fails all attempts for a video.
 * Loads a tiny muted hidden WebView on m.youtube.com/watch?v=<id> briefly so YouTube records
 * the watch natively, then destroys the WebView immediately to release RAM.
 */
object WebViewHistoryFallback {
    private const val TAG = "History"
    private const val MAX_DWELL_MS = 8_000L

    private val main = Handler(Looper.getMainLooper())
    private val triedIds = LinkedHashSet<String>()
    private var activeWebView: WebView? = null
    private var activeVideoId: String? = null

    private val cleanupRunnable = Runnable { destroyActive("done") }

    @SuppressLint("SetJavaScriptEnabled")
    fun record(context: Context, videoId: String, isShort: Boolean = false) {
        if (videoId.isBlank() || !Session.loggedIn || IncognitoMode.enabled) return
        val app = context.applicationContext
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(app)) {
            LogRecorder.d(TAG, "WebView fallback skipped for $videoId (Data Saver)")
            return
        }
        synchronized(triedIds) {
            if (!triedIds.add(videoId)) return
            if (triedIds.size > 200) triedIds.remove(triedIds.first())
        }
        main.post {
            if (IncognitoMode.enabled || !Session.loggedIn) return@post
            destroyActive("replaced")
            try {
                val wv = WebView(app)
                wv.settings.apply {
                    javaScriptEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    domStorageEnabled = true
                    loadsImagesAutomatically = false
                    blockNetworkImage = true
                    cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                }
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        // Start muted briefly so watch tracking registers, then pause fast so it doesn't stream the whole video.
                        view?.evaluateJavascript(
                            "(function(){var v=document.querySelector('video');if(v){v.muted=true;v.volume=0;v.preload='metadata';v.play().catch(function(){});setTimeout(function(){try{v.pause();v.removeAttribute('src');v.load();}catch(e){}},1500);}})();",
                            null,
                        )
                    }
                }
                activeWebView = wv
                activeVideoId = videoId
                LogRecorder.i(TAG, "WebView fallback started for $videoId (data-light, short=$isShort)")
                val url = if (isShort) "https://m.youtube.com/shorts/$videoId" else "https://m.youtube.com/watch?v=$videoId"
                wv.loadUrl(url)
                main.postDelayed(cleanupRunnable, MAX_DWELL_MS)
            } catch (e: Throwable) {
                LogRecorder.w(TAG, "WebView fallback failed for $videoId: ${e.javaClass.simpleName}")
                destroyActive("error")
            }
        }
    }

    fun cancel() {
        main.post { destroyActive("cancelled") }
    }

    private fun destroyActive(reason: String) {
        main.removeCallbacks(cleanupRunnable)
        val wv = activeWebView ?: return
        val vid = activeVideoId
        activeWebView = null
        activeVideoId = null
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.destroy()
            LogRecorder.d(TAG, "WebView fallback released ($vid, $reason)")
        } catch (_: Throwable) {
        }
    }
}
