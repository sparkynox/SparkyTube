package dev.sparkynox.sparkytube.net

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.logs.LogRecorder
import okhttp3.ConnectionPool
import org.chromium.net.CronetEngine
import org.chromium.net.CronetProvider
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@UnstableApi
object NetCache {

    private const val TAG = "NetCache"
    private const val UA = "Mozilla/5.0 (Linux; Android 13) SparkyTube"
    private const val MAX_CACHE_BYTES = 384L * 1024 * 1024
    private const val MAX_CACHE_BYTES_LITE = 160L * 1024 * 1024

    @Volatile private var appContext: Context? = null
    @Volatile private var cache: SimpleCache? = null
    private val cacheLock = Any()

    // Shares SharedHttp's pool/dispatcher so playback and API calls reuse warm HTTP/2 sockets with fewer threads.
    private val client: OkHttpClient by lazy {
        SharedHttp.builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val worker = Executors.newFixedThreadPool(3)
    private val cronetExecutor = Executors.newFixedThreadPool(4)
    private val prewarmStarted = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var cronet: CronetEngine? = null
    @Volatile private var cronetTried = false

    fun isCronetEnabled(c: Context): Boolean = c.getSharedPreferences("sparky_net", Context.MODE_PRIVATE).getBoolean("cronet", true)
    fun setCronetEnabled(c: Context, on: Boolean) = c.getSharedPreferences("sparky_net", Context.MODE_PRIVATE).edit().putBoolean("cronet", on).apply()

    // Chromium's network stack (HTTP/2 and HTTP/3 over QUIC, which googlevideo speaks). it comes from
    // Google Play services, so on phones without it this stays null and OkHttp is used instead
    private fun cronetEngine(): CronetEngine? {
        if (cronetTried) return cronet
        synchronized(cacheLock) {
            if (cronetTried) return cronet
            val ctx = appContext ?: return null
            if (!isCronetEnabled(ctx)) {
                cronetTried = true
                return null
            }
            cronet = try {
                val real = CronetProvider.getAllProviders(ctx).any { it.isEnabled && it.name != CronetProvider.PROVIDER_NAME_FALLBACK }
                if (!real) null else CronetEngine.Builder(ctx)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .enableBrotli(true)
                    .addQuicHint("youtubei.googleapis.com", 443, 443)
                    .addQuicHint("www.youtube.com", 443, 443)
                    .addQuicHint("m.youtube.com", 443, 443)
                    .addQuicHint("i.ytimg.com", 443, 443)
                    .setStoragePath(File(ctx.cacheDir, "cronet").apply { mkdirs() }.absolutePath)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, 10L * 1024 * 1024)
                    .build()
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "Cronet failed to start", t)
                null
            }
            cronetTried = true
            LogRecorder.i(TAG, if (cronet != null) "network: Cronet (HTTP/3 ready)" else "network: OkHttp")
            return cronet
        }
    }
    private val warmedHosts = HashMap<String, Long>()

    // counts bytes in ~300ms windows and feeds the native estimator
    private val meter = object : TransferListener {
        private var windowStart = 0L
        private var windowBytes = 0L
        private var lastLog = 0L
        private var logBytes = 0L

        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}

        @Synchronized
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (!isNetwork) return
            val now = System.nanoTime()
            if (windowStart == 0L) windowStart = now
            windowBytes += bytesTransferred
            logBytes += bytesTransferred
            if (now - lastLog > 5_000_000_000L) {
                if (lastLog != 0L) {
                    val kbs = logBytes * 1_000_000_000L / (now - lastLog) / 1024
                    LogRecorder.i(TAG, "speed ${kbs} KB/s via ${if (cronet != null) "Cronet" else "OkHttp"}")
                }
                lastLog = now
                logBytes = 0
            }
            val elapsed = now - windowStart
            if (elapsed >= 300_000_000L) {
                NativeNet.record(windowBytes, elapsed)
                windowStart = now
                windowBytes = 0
            }
        }
    }

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        onGoogleVideoRefused = { client, code ->
            dev.sparkynox.sparkytube.extractor.ClientHealth.recordRefused(appContext, client, code)
        }
    }

    /** Warms CronetEngine and SimpleCache off the main thread so PlaybackService.onCreate() doesn't block first play. */
    fun prewarmEngine(context: Context) {
        init(context)
        if (!prewarmStarted.compareAndSet(false, true)) return
        Thread {
            try {
                // Prewarm core YouTube + CDN hosts alongside Cronet & SimpleCache so first browse/play skips cold DNS.
                NativeNet.prewarmDns("youtubei.googleapis.com")
                NativeNet.prewarmDns("i.ytimg.com")
                NativeNet.prewarmDns("googlevideo.com")
                cronetEngine()
                getCache()
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "prewarmEngine failed", t)
            }
        }.apply {
            name = "net-prewarm"
            isDaemon = true
            start()
        }
    }

    private fun getCache(): SimpleCache? {
        cache?.let { return it }
        val ctx = appContext ?: return null
        synchronized(cacheLock) {
            cache?.let { return it }
            return try {
                // CacheCleaner preserves media_cache, so SimpleCache can open immediately without blocking cold start.
                val dir = File(ctx.cacheDir, "media_cache")
                val limit = if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isLiteMotionEnabled(ctx)) {
                    MAX_CACHE_BYTES_LITE
                } else {
                    MAX_CACHE_BYTES
                }
                SimpleCache(dir, LeastRecentlyUsedCacheEvictor(limit), StandaloneDatabaseProvider(ctx)).also { cache = it }
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "cache init failed, playing without it", t)
                null
            }
        }
    }

    // googlevideo urls change on every resolve (expire/sig/ip...), so the default
    // url key would never hit twice. build the key from what identifies the file
    private fun keyFor(spec: DataSpec): String {
        spec.key?.let { return it }
        val u: Uri = spec.uri
        val host = u.host ?: return u.toString()
        if (!host.endsWith("googlevideo.com")) return u.toString()
        val id = u.getQueryParameter("id")
        val itag = u.getQueryParameter("itag")
        if (id == null || itag == null) return u.toString()
        return buildString {
            append("gv:").append(id).append(':').append(itag)
            append(':').append(u.getQueryParameter("mime") ?: "")
            append(':').append(u.getQueryParameter("lmt") ?: "")
            append(':').append(u.getQueryParameter("clen") ?: "")
            append(':').append(u.getQueryParameter("xtags") ?: "")
            append(':').append(u.getQueryParameter("range") ?: "")
        }
    }

    private fun networkFactory(context: Context): DataSource.Factory {
        val okHttp = OkHttpDataSource.Factory(client)
            .setUserAgent(UA)
            .setTransferListener(meter)
        val engine = cronetEngine()
        val http: HttpDataSource.Factory = if (engine != null) {
            CronetDataSource.Factory(engine, cronetExecutor)
                .setUserAgent(UA)
                .setTransferListener(meter)
                .setFallbackFactory(okHttp)
        } else okHttp
        return DefaultDataSource.Factory(context, http)
    }

    /** no disk cache, used for HLS where manifests must stay fresh */
    fun plainFactory(context: Context): DataSource.Factory {
        init(context)
        return networkFactory(context.applicationContext)
    }

    /** disk cached, used for progressive/adaptive files */
    fun cachedFactory(context: Context): DataSource.Factory {
        init(context)
        val appCtx = context.applicationContext
        val net = networkFactory(appCtx)
        // Plain OkHttp fallback (no generic setUserAgent) so Cronet 403s on googlevideo retry once with exact client UA over TCP/H2.
        val gvOkHttp = if (cronetEngine() != null) OkHttpDataSource.Factory(client) else null
        val chunked = DataSource.Factory {
            ChunkedDataSource(net.createDataSource(), gvOkHttp?.let { f -> { f.createDataSource() } })
        }
        val c = getCache() ?: return chunked
        return CacheDataSource.Factory()
            .setCache(c)
            .setUpstreamDataSourceFactory(chunked)
            .setCacheKeyFactory { spec -> keyFor(spec) }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** resolve the stream host ahead of time, cheap and safe to call often */
    fun warm(url: String?) {
        val host = try { Uri.parse(url ?: return).host } catch (_: Throwable) { null } ?: return
        val now = System.currentTimeMillis()
        synchronized(warmedHosts) {
            val last = warmedHosts[host]
            if (last != null && now - last < 60_000) return
            warmedHosts[host] = now
        }
        worker.execute { NativeNet.prewarmDns(host) }
    }

    private fun isMeteredNetwork(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        cm?.isActiveNetworkMetered == true
    }.getOrDefault(true)

    // Keep prefetch lean so unused "next" videos don't burn megabytes on mobile data.
    private fun prefetchBytes(ctx: Context): Long {
        val metered = isMeteredNetwork(ctx)
        val bps = NativeNet.bytesPerSecond()
        if (metered) {
            return if (bps in 1..200_000L) 128L * 1024 else 256L * 1024
        }
        if (bps <= 0) return 384L * 1024
        if (bps <= 200_000L) return 192L * 1024
        return (bps * 2).coerceIn(256L * 1024, 512L * 1024)
    }

    /** downloads a tiny starting header of the next video (and its audio) into the disk cache */
    fun prefetch(stream: StreamExtractor.ResolvedStream) {
        val ctx = appContext ?: return
        if (stream.isHls || stream.isLive) return
        val musicOnly = dev.sparkynox.sparkytube.settings.SettingsPrefs.isMusicModeActive(ctx)
        val musicAudio = if (musicOnly) {
            stream.defaultAudioUrl
                ?: stream.availableQualities.firstNotNullOfOrNull { q -> q.audioUrl?.takeIf { it.isNotBlank() } }
                ?: stream.downloadAudios.firstOrNull { it.url.isNotBlank() }?.url
        } else null
        val urls = if (musicAudio != null) listOf(musicAudio) else listOfNotNull(stream.url, stream.defaultAudioUrl)
        val dataSaver = dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(ctx)
        val meteredLowRam = isMeteredNetwork(ctx) && dev.sparkynox.sparkytube.settings.SettingsPrefs.isLowRamHardware(ctx)
        val bps = NativeNet.bytesPerSecond()
        if (dataSaver || meteredLowRam || bps in 1..100_000L) {
            for (u in urls) if (u.startsWith("http") && !u.contains(".m3u8")) warm(u)
            LogRecorder.d(TAG, "prefetch bytes skipped (dataSaver=$dataSaver meteredLowRam=$meteredLowRam net=${bps / 1024} KB/s)")
            return
        }
        val len = prefetchBytes(ctx)
        for (u in urls) {
            if (!u.startsWith("http") || u.contains(".m3u8")) continue
            warm(u)
            worker.execute {
                val ds = (cachedFactory(ctx) as? CacheDataSource.Factory)?.createDataSource() ?: return@execute
                try {
                    val spec = DataSpec.Builder().setUri(u).setPosition(0).setLength(len).build()
                    CacheWriter(ds, spec, ByteArray(64 * 1024), null).cache()
                } catch (t: Throwable) {
                    // partial data stays in the cache, nothing to do
                    val detail = t.message?.take(120)?.let { ": $it" } ?: ""
                    LogRecorder.d(TAG, "prefetch stopped: ${t.javaClass.simpleName}$detail")
                } finally {
                    // Media3 CacheWriter (1.4.1) can leave cache areas locked on non-IOException (#9760).
                    runCatching { ds.close() }
                }
            }
        }
        LogRecorder.d(TAG, "prefetch ${len / 1024} KB x${urls.size} (net ${bps / 1024} KB/s)")
    }

    /**
     * Blocking (call on IO). Pre-warms DNS/connection and caches the initial header/chunk of a target
     * quality BEFORE swapping ExoPlayer's MediaItem so playback doesn't flash black or restart.
     * Returns false ONLY when the remote server explicitly refuses the new quality (403/410/429).
     */
    fun warmForSwitch(videoUrl: String, audioUrl: String?): Boolean {
        val ctx = appContext ?: return true
        val urls = listOfNotNull(videoUrl, audioUrl).distinct()
        val bps = NativeNet.bytesPerSecond()
        val len = if (bps in 1..200_000L) 192L * 1024L else 384L * 1024L
        for (u in urls) {
            if (Thread.currentThread().isInterrupted) return true
            if (!u.startsWith("http") || u.contains(".m3u8")) continue
            warm(u)
            val ds = (cachedFactory(ctx) as? CacheDataSource.Factory)?.createDataSource() ?: continue
            try {
                val spec = DataSpec.Builder().setUri(u).setPosition(0).setLength(len).build()
                CacheWriter(ds, spec, ByteArray(64 * 1024), null).cache()
            } catch (t: Throwable) {
                val httpErr = generateSequence(t) { it.cause }
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                    .firstOrNull()
                if (httpErr != null && httpErr.responseCode in intArrayOf(403, 410, 429)) {
                    LogRecorder.w(TAG, "quality switch prewarm refused (HTTP ${httpErr.responseCode})")
                    return false
                }
                val topFrame = t.stackTrace.firstOrNull {
                    it.className.startsWith("dev.sparkynox") || it.className.contains("media3") || it.className.contains("cronet")
                } ?: t.stackTrace.firstOrNull()
                val detail = t.message?.take(120)?.let { ": $it" } ?: ""
                if (t is IllegalStateException) {
                    LogRecorder.w(TAG, "quality switch prewarm stopped: ${t.javaClass.simpleName}$detail ($topFrame)", t)
                } else {
                    LogRecorder.d(TAG, "quality switch prewarm stopped: ${t.javaClass.simpleName}$detail ($topFrame)")
                }
            } finally {
                // Ensure SimpleCache hole span lock is always released even on non-IOException (Media3 #9760).
                runCatching { ds.close() }
            }
        }
        return true
    }

    fun clear() {
        worker.execute {
            try {
                val c = getCache() ?: return@execute
                for (k in c.keys.toList()) c.removeResource(k)
            } catch (_: Throwable) {}
        }
    }

    fun sizeBytes(): Long = cache?.cacheSpace ?: 0L
}
