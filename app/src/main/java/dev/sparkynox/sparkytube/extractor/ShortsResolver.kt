package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Stream urls for the native Shorts player.
 * Uses a fast hedged race: starts LazyLuno (health-ranked direct clients) at t=0,
 * and if it hasn't returned within 1.5s launches NewPipe in parallel so Shorts start fast
 * even when direct clients stall or need fallback.
 */
object ShortsResolver {
    class Clip(val videoUrl: String, val audioUrl: String?, val height: Int)

    private const val TTL_MS = 4 * 60 * 1000L
    private const val HEDGE_DELAY_MS = 1_500L
    private const val TOTAL_TIMEOUT_MS = 10_000L
    private val pool = Executors.newCachedThreadPool()

    private val cache = object : LinkedHashMap<String, Pair<Long, Clip>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Clip>>?) = size > 24
    }

    fun cached(videoId: String): Clip? = synchronized(cache) {
        cache[videoId]?.takeIf { System.currentTimeMillis() - it.first < TTL_MS }?.second
    }

    /** Blocking, call from a background thread. Null = nothing playable. */
    fun resolve(ctx: Context, videoId: String): Clip? {
        cached(videoId)?.let { return it }
        val app = ctx.applicationContext
        val t0 = System.currentTimeMillis()
        val winner = AtomicReference<Pair<String, Clip>?>(null)
        val cancelled = AtomicBoolean(false)
        val pipeStarted = AtomicBoolean(false)
        val done = CountDownLatch(1)
        val remaining = java.util.concurrent.atomic.AtomicInteger(2)

        fun finish(tag: String, clip: Clip?) {
            if (clip != null && winner.compareAndSet(null, tag to clip)) {
                cancelled.set(true)
                done.countDown()
            } else if (remaining.decrementAndGet() <= 0) {
                done.countDown()
            }
        }

        fun startNewPipe() {
            if (cancelled.get() || !pipeStarted.compareAndSet(false, true)) return
            pool.execute {
                val clip = try {
                    val np = kotlinx.coroutines.runBlocking { StreamExtractor.resolvePlayableUrl(videoId) }
                    np?.let { pick(app, it) }
                } catch (_: Throwable) {
                    null
                }
                finish("NewPipe", clip)
            }
        }

        pool.execute {
            val clip = try {
                val ranked = ClientHealth.rank(app, listOf("ANDROID_APP", "ANDROID_VR"), emptySet())
                val fast = if (ranked.isNotEmpty()) {
                    LazyLunoResolver.race(app, videoId, ranked, isCancelled = { cancelled.get() })
                } else null
                val chosen = fast ?: if (!cancelled.get()) {
                    LazyLunoResolver.resolve(app, videoId, "")
                } else null
                chosen?.let { pick(app, it) }
            } catch (_: Throwable) {
                null
            }
            if (clip == null && !cancelled.get()) startNewPipe()
            finish("LazyLuno", clip)
        }

        if (!done.await(HEDGE_DELAY_MS, TimeUnit.MILLISECONDS)) {
            startNewPipe()
            done.await(TOTAL_TIMEOUT_MS - HEDGE_DELAY_MS, TimeUnit.MILLISECONDS)
        }
        cancelled.set(true)

        val picked = winner.get()
        if (picked == null) {
            LogRecorder.w("Shorts", "nothing playable for $videoId in ${System.currentTimeMillis() - t0} ms: ${LazyLunoResolver.lastErrorMessage}")
            return null
        }
        val (src, clip) = picked
        synchronized(cache) { cache[videoId] = System.currentTimeMillis() to clip }
        LogRecorder.d("Shorts", "$videoId -> ${clip.height}p via $src in ${System.currentTimeMillis() - t0} ms (merge=${clip.audioUrl != null})")
        return clip
    }

    private fun targetMaxHeight(ctx: Context): Int {
        val dataSaver = dev.sparkynox.sparkytube.settings.SettingsPrefs.isDataSaverEnabled(ctx)
        val slow = LazyLunoResolver.isSlowNetwork(ctx)
        val metered = runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            cm?.isActiveNetworkMetered == true
        }.getOrDefault(false)
        val lowRam = dev.sparkynox.sparkytube.settings.SettingsPrefs.isLowRamHardware(ctx)
        return when {
            dataSaver || slow || (metered && lowRam) -> 360
            metered -> 480
            else -> 720
        }
    }

    // Muxed first (starts fastest, single connection); height capped by data/network tier so Shorts don't burn 3x data.
    private fun pick(ctx: Context, r: StreamExtractor.ResolvedStream): Clip? {
        if (r.isHls) return Clip(r.url, null, 0)
        val maxH = targetMaxHeight(ctx)
        val q = r.availableQualities.filter { it.resolutionValue in 1..maxH }
            .ifEmpty { r.availableQualities.minByOrNull { it.resolutionValue }?.let(::listOf) ?: r.availableQualities }
        if (q.isEmpty()) return null
        val muxed = q.filter { it.audioUrl == null }.maxByOrNull { it.resolutionValue }
        val best = muxed ?: q.maxByOrNull { it.resolutionValue } ?: return null
        return Clip(best.url, best.audioUrl, best.resolutionValue)
    }
}
