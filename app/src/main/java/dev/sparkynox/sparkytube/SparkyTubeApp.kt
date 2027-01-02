package dev.sparkynox.sparkytube

import android.app.Application
import android.content.ComponentCallbacks2
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import com.google.android.material.color.DynamicColors
import dev.sparkynox.sparkytube.extractor.PoTokenService
import dev.sparkynox.sparkytube.net.SharedHttp
import dev.sparkynox.sparkytube.settings.SettingsPrefs

class SparkyTubeApp : Application(), ImageLoaderFactory {

    @Volatile private var coilLoader: ImageLoader? = null

    override fun newImageLoader(): ImageLoader {
        val lite = SettingsPrefs.isLiteMotionEnabled(this)
        return ImageLoader.Builder(this)
            // Share SparkyTube's single OkHttp pool instead of letting Coil allocate a separate one.
            .okHttpClient { SharedHttp.base }
            .memoryCache {
                MemoryCache.Builder(this)
                    // Tighter thumbnail cache than Coil's 25% heap default so 2 GB devices keep headroom.
                    .maxSizePercent(if (lite) 0.10 else 0.18)
                    .build()
            }
            // RGB_565 cuts decoded thumbnail bitmap RAM in half on Lite-mode / low-RAM devices.
            .allowRgb565(lite)
            .respectCacheHeaders(false)
            .build()
            .also { coilLoader = it }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        ) {
            coilLoader?.memoryCache?.trimMemory(level)
            SharedHttp.evictIdle()
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
                PoTokenService.trimIdle()
            }
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            coilLoader?.memoryCache?.clear()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // the helper process of the panic wipe must stay empty, it deletes the app data
        val proc = if (android.os.Build.VERSION.SDK_INT >= 28) getProcessName() else
            runCatching { java.io.File("/proc/self/cmdline").readText().trim('\u0000') }.getOrDefault("")
        if (proc.endsWith(":phoenix")) return
        dev.sparkynox.sparkytube.privacy.Privacy.install(this)

        // Logs (Settings > Logs): starts recording a fresh session log
        // immediately, and installs the crash handler so any uncaught
        // exception anywhere in the app gets a proper "App Crashed —
        // Check Logs" screen instead of the bare system dialog. Both
        // need to happen before anything else below has a chance to
        // throw, so this is first.
        // a native crash from last time gets turned into a normal crash report first
        dev.sparkynox.sparkytube.logs.NativeCrash.consume(this)
        dev.sparkynox.sparkytube.logs.LogRecorder.init(this)
        Thread.setDefaultUncaughtExceptionHandler(dev.sparkynox.sparkytube.logs.CrashHandler(this))
        dev.sparkynox.sparkytube.logs.NativeCrash.install(this)

        // empty temporary cache folders on start (media_cache + cronet are preserved)
        dev.sparkynox.sparkytube.net.CacheCleaner.start(this)
        // On Lite devices, avoid spawning a second hidden BotGuard WebView on cold start.
        val lite = SettingsPrefs.isLiteMotionEnabled(this)
        if (!lite) {
            android.os.Handler(mainLooper).postDelayed({ dev.sparkynox.sparkytube.extractor.LazyLunoResolver.prewarm(this) }, 2000L)
        }

        // YouTube login state (cookie + visitor data), initialized before RemoteConfig reads Session.accountHandle.
        dev.sparkynox.sparkytube.auth.Session.init(this)
        dev.sparkynox.sparkytube.auth.AccountStore.init(this)
        PoTokenService.hydrate(this)
        dev.sparkynox.sparkytube.net.RemoteConfig.init(this)
        dev.sparkynox.sparkytube.net.PanelClient.sync(this)
        dev.sparkynox.sparkytube.net.NetCache.init(this)
        dev.sparkynox.sparkytube.net.NetCache.prewarmEngine(this)
        dev.sparkynox.sparkytube.fx.LunoFx.init(this)
        dev.sparkynox.sparkytube.settings.ContentRegion.init(this)
        dev.sparkynox.sparkytube.homefeed.InnerTubeClient.prewarm()
        dev.sparkynox.sparkytube.homefeed.HiddenVideos.init(this)
        dev.sparkynox.sparkytube.settings.UiPrefs.load(this)
        dev.sparkynox.sparkytube.lunokit.lyrics.LyricsPrefs.load(this)
        if (dev.sparkynox.sparkytube.homefeed.HiddenVideos.brainrotFilterEnabled) {
            dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.scheduleRefresh(this)
        }
        dev.sparkynox.sparkytube.lunokit.glass.LunoGlass.init(this)
        dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs.init(this)

        // before any activity exists, so the very first screen already has the right colors
        SettingsPrefs.applyThemeMode(this)

        // background check for new versions + developer messages (every ~6h, only on network)
        dev.sparkynox.sparkytube.update.UpdateManager.schedule(this)
        // optional YouTube inbox polling (runs only if toggled ON from Quick Actions)
        dev.sparkynox.sparkytube.notifications.YtNotifications.scheduleIfEnabled(this)

        // refresh the ad/tracker lists in the background on app start (version.json check, tiny when unchanged)
        if (SettingsPrefs.isBlocklistAutoUpdateEnabled(this)) {
            dev.sparkynox.sparkytube.adblock.BlocklistUpdater.schedule(this)
        }

        // Nothing else heavy here on purpose — AdBlockEngine loads native rules lazily on first WebView check.

        if (SettingsPrefs.isDynamicColorEnabled(this)) {
            DynamicColors.applyToActivitiesIfAvailable(this)
        }

        // Only pre-warm InnerTubeX (Ktor + QuickJS) when it is the selected primary extractor;
        // fallback mode initializes lazily only if LazyLuno ever needs it.
        val itxSelected = SettingsPrefs.getExtractorMethod(this) == SettingsPrefs.ExtractorMethod.INNERTUBEX
        if (itxSelected) {
            Thread { dev.sparkynox.sparkytube.extractor.InnerTubeXResolver.init(this) }.start()
        }
    }
}
