package dev.sparkynox.sparkytube.extractor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Resolves a YouTube video ID into a real, directly-playable media URL that
 * ExoPlayer can load. Uses NewPipeExtractor (TeamNewPipe) instead of a
 * hand-rolled cipher/n-param solver, because YouTube changes those
 * obfuscation routines often — NewPipe is actively maintained against
 * exactly that churn, a boilerplate-local solution would break constantly.
 *
 * NewPipeExtractor needs a Downloader implementation wired in once per
 * process (init() below) — backed by a shared OkHttp client for connection
 * pooling/HTTP2 (see SparkyDownloader further down),
 * no third-party HTTP client required.
 */
object StreamExtractor {

    private var initialized = false

    // Short-lived cache: avoids a full re-extraction (which involves an HTTP
    // round-trip + page parsing) when the same video is opened again within
    // a few minutes (e.g. going back then forward, or the URL poller firing
    // twice for the same video during a fast page transition). Stream URLs
    // YouTube issues are signed and expire, so this is intentionally short —
    // NOT a permanent cache.
    private val cache: MutableMap<String, Pair<Long, ResolvedStream>> =
        java.util.Collections.synchronizedMap(LinkedHashMap<String, Pair<Long, ResolvedStream>>())
    // shared lookups live here, so one caller giving up doesn't cancel the others
    private val resolveScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private const val CACHE_TTL_MS = 5 * 60 * 1000L
    private const val CACHE_MAX_ENTRIES = 20

    // Tracks extractions currently in progress so a pre-cache call and a
    // real "play this now" call for the same video ID share one network
    // round-trip instead of firing two concurrent extractions.
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Deferred<ResolvedStream?>>()

    fun init() {
        if (initialized) return
        val gl = dev.sparkynox.sparkytube.settings.ContentRegion.code()
        NewPipe.init(
            SparkyDownloader,
            org.schabi.newpipe.extractor.localization.Localization("en", gl),
            org.schabi.newpipe.extractor.localization.ContentCountry(gl),
        )
        initialized = true
    }

    /**
     * @param videoId the 11-char YouTube video id (parsed out of the
     *                m.youtube.com URL / JsBridge payload on the Kotlin side)
     * @return best-available stream by default, PLUS the full list of
     *         available qualities so the UI can offer a picker. Null if
     *         extraction failed entirely (network issue, extractor needs
     *         updating for a YouTube-side change, private/region-locked video, etc.)
     */
    suspend fun resolvePlayableUrl(videoId: String): ResolvedStream? = coroutineScope {
        cache[videoId]?.let { (timestamp, cached) ->
            if (System.currentTimeMillis() - timestamp < CACHE_TTL_MS) {
                return@coroutineScope cached
            } else {
                cache.remove(videoId)
            }
        }

        // Join an already-running extraction for this exact video instead
        // of starting a second one (this is what makes pre-caching safe to
        // call speculatively without wasting a duplicate network request
        // if playback catches up to it).
        val mine = resolveScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { doResolve(videoId) }
        val running = inFlight.putIfAbsent(videoId, mine)
        if (running == null) mine.invokeOnCompletion { inFlight.remove(videoId, mine) } else mine.cancel()
        (running ?: mine).await()
    }

    /**
     * Speculatively resolves a video in the background without anyone
     * waiting on the result — the point is purely to warm the cache so
     * that when resolvePlayableUrl() is called "for real" later (once the
     * current video actually ends), it's a cache hit instead of a fresh
     * network round-trip. That round-trip was the source of the 1-3s
     * autoplay stall Sparky reported.
     *
     * Safe to call repeatedly with a changing predicted video ID — if the
     * prediction changes (e.g. the related-videos list reshuffles) before
     * the old one finishes, both just populate the cache; the short TTL
     * means an unused pre-cached entry simply expires on its own rather
     * than needing explicit cleanup.
     */
    fun prefetch(videoId: String, scope: kotlinx.coroutines.CoroutineScope) {
        if (cache.containsKey(videoId) || inFlight.containsKey(videoId)) return
        scope.launch(Dispatchers.IO) {
            resolvePlayableUrl(videoId)?.let { dev.sparkynox.sparkytube.net.NetCache.prefetch(it) }
        }
    }

    /**
     * Drops a cached entry even though it's still within TTL — used when
     * ExoPlayer reports a playback error for a stream that resolvePlayableUrl
     * just handed back, since that means the cached URL itself has gone bad
     * (throttled/expired signature) despite looking fresh by the clock.
     * Without this, retrying resolvePlayableUrl for the same video within
     * the 5-minute window would just serve the identical broken URL back
     * out of cache instead of doing a real re-extraction.
     */
    fun invalidate(videoId: String) {
        cache.remove(videoId)
    }

    /**
     * Builds a ResolvedStream straight from the JSON __sparkyGetFastStreamData
     * (injected.js) hands back -- no NewPipe involved at all. Caller
     * (MainActivity) still owns the cache write since this function doesn't
     * know the videoId; caching happens the same way as the NewPipe path.
     * Returns null on any parse issue, which the caller treats exactly like
     * "fast path didn't have it" and falls through to doResolve().
     */
    fun parseFastStreamData(json: String): ResolvedStream? {
        return try {
            val obj = org.json.JSONObject(json)
            val qualitiesJson = obj.optJSONArray("qualities") ?: return null
            val qualities = (0 until qualitiesJson.length()).mapNotNull { i ->
                val q = qualitiesJson.optJSONObject(i) ?: return@mapNotNull null
                val url = q.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                QualityOption(
                    label = q.optString("label"),
                    url = url,
                    resolutionValue = q.optInt("resolutionValue"),
                    audioUrl = q.optString("audioUrl").takeIf { it.isNotBlank() && it != "null" }
                )
            }
            if (qualities.isEmpty()) return null

            val defaultQuality = qualities.minByOrNull { kotlin.math.abs(it.resolutionValue - preferredQualityTarget()) }
                ?: qualities.first()

            ResolvedStream(
                url = defaultQuality.url,
                title = obj.optString("title"),
                isHls = false,
                durationSeconds = obj.optLong("durationSeconds"),
                availableQualities = qualities,
                isLive = false,
                defaultAudioUrl = defaultQuality.audioUrl,
                defaultQualityLabel = defaultQuality.label
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Stores a stream in the same short-lived cache doResolve() uses, so a
     * fast-path result behaves identically to a NewPipe-resolved one for
     * things like the 5-minute reuse window on back/forward navigation.
     */
    /** Skips the cache and runs the whole NewPipe chain. Used to get a full quality list when a fast pass only had 360p. */
    suspend fun resolveFresh(videoId: String): ResolvedStream? = withContext(Dispatchers.IO) { doResolve(videoId) }

    /** Runs ONLY on-device NewPipe extraction (zero server load). Used in the background when LazyAria resolved playback. */
    suspend fun resolveNewPipeOnly(videoId: String): ResolvedStream? = withContext(Dispatchers.IO) {
        if (newPipeBreaker.open) return@withContext null
        val t0 = System.currentTimeMillis()
        val res = tryNewPipe(videoId, maxAttempts = 2)
        if (res != null) {
            newPipeBreaker.ok()
            xlog("NewPipe (download) ok in ${System.currentTimeMillis() - t0} ms ($videoId)")
        } else {
            xlog("NewPipe (download) failed after ${System.currentTimeMillis() - t0} ms ($videoId): $lastNewPipeError")
        }
        res
    }

    fun cached(videoId: String): ResolvedStream? {
        val entry = cache[videoId] ?: return null
        return if (System.currentTimeMillis() - entry.first < CACHE_TTL_MS) {
            entry.second
        } else {
            cache.remove(videoId)
            null
        }
    }

    fun clearCache() {
        cache.clear()
    }

    fun cacheResolved(videoId: String, resolved: ResolvedStream) {
        synchronized(cache) {
            if (cache.size >= CACHE_MAX_ENTRIES) cache.remove(cache.keys.first())
        }
        cache[videoId] = System.currentTimeMillis() to resolved
        dev.sparkynox.sparkytube.net.NetCache.warm(resolved.url)
    }

    /**
     * Resolves via a local server (Lumi Fetcher, or a future
     * SparkyTube-Server backend) instead of NewPipeExtractor or the
     * in-app JS fast path. Hits GET {baseUrl}/extract/{videoId} — see
     * /sparkytube-server/server.js for the response shape this parses.
     * Same short timeout philosophy as the rest of this file: a local
     * server that isn't actually running should fail fast so the caller
     * falls through to NewPipe rather than hanging.
     *
     * Only handles non-live videos, same as parseFastStreamData -- a
     * live isLive:true response has no qualities to build a
     * ResolvedStream from, so it's treated as a miss here and the caller
     * falls back to NewPipeExtractor, which already has real live-stream
     * handling (HLS manifest path in doResolve()).
     */
    suspend fun resolveViaLocalServer(videoId: String, baseUrl: String, apiKey: String): ResolvedStream? = withContext(Dispatchers.IO) {
        val tag = "SparkyLocalServer"
        try {
            val trimmedBase = baseUrl.trim().trimEnd('/')
            if (trimmedBase.isEmpty()) {
                android.util.Log.w(tag, "resolveViaLocalServer: baseUrl is empty, skipping")
                return@withContext null
            }

            val fullUrl = "$trimmedBase/extract/$videoId"
            android.util.Log.d(tag, "requesting $fullUrl (apiKey set: ${apiKey.isNotBlank()})")

            val conn = URL(fullUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 8000
            conn.requestMethod = "GET"
            if (apiKey.isNotBlank()) {
                conn.setRequestProperty("x-api-key", apiKey)
            }

            val code = conn.responseCode
            android.util.Log.d(tag, "response code: $code")
            if (code !in 200..299) {
                val errorBody = try { conn.errorStream?.bufferedReader()?.readText() } catch (e: Exception) { null }
                android.util.Log.w(tag, "non-2xx response: $code, body: $errorBody")
                conn.disconnect()
                return@withContext null
            }

            val body = conn.inputStream.use { it.bufferedReader().readText() }
            conn.disconnect()

            val obj = org.json.JSONObject(body)
            if (obj.optBoolean("isLive")) return@withContext null

            val qualitiesJson = obj.optJSONArray("qualities") ?: return@withContext null
            val qualities = (0 until qualitiesJson.length()).mapNotNull { i ->
                val q = qualitiesJson.optJSONObject(i) ?: return@mapNotNull null
                val url = q.optString("url").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                QualityOption(
                    label = q.optString("label"),
                    url = url,
                    resolutionValue = q.optInt("resolutionValue"),
                    audioUrl = q.optString("audioUrl").takeIf { it.isNotBlank() && it != "null" }
                )
            }
            if (qualities.isEmpty()) return@withContext null

            val defaultQuality = qualities.minByOrNull { kotlin.math.abs(it.resolutionValue - preferredQualityTarget()) }
                ?: qualities.first()

            val result = ResolvedStream(
                url = defaultQuality.url,
                title = obj.optString("title"),
                isHls = false,
                durationSeconds = obj.optLong("durationSeconds"),
                availableQualities = qualities,
                isLive = false,
                defaultAudioUrl = defaultQuality.audioUrl,
                defaultQualityLabel = defaultQuality.label
            )
            cacheResolved(videoId, result)
            result
        } catch (e: Exception) {
            android.util.Log.e(tag, "resolveViaLocalServer failed with exception", e)
            null
        }
    }

    /**
     * One entry in the related-videos/suggestions panel. Deliberately
     * lightweight — title, channel, duration, thumbnail URL, and the
     * video ID to resolve/play if tapped — not a full StreamInfoItem,
     * since the panel only ever needs to show a row and hand off a
     * video ID on tap.
     */
    data class RelatedVideo(
        val videoId: String,
        val title: String,
        val uploaderName: String,
        val durationSeconds: Long,
        val thumbnailUrl: String?
    )

    /**
     * Fetches related/suggested videos for the given video — this is the
     * getRelatedItems() call that tryNewPipe() deliberately skips (see the
     * comment there) to keep normal playback resolves fast. Only called
     * on demand when the user actually opens the suggestions panel, so it
     * doesn't cost anything for people who never open it.
     */
    suspend fun fetchRelatedVideos(videoId: String): List<RelatedVideo> = withContext(Dispatchers.IO) {
        try {
            init()
            val url = "https://www.youtube.com/watch?v=$videoId"
            val extractor = ServiceList.YouTube.getStreamExtractor(url)
            extractor.fetchPage()

            val related = extractor.relatedItems ?: return@withContext emptyList()
            related.getItems().mapNotNull { item ->
                val itemUrl = item.url
                if (itemUrl.isBlank()) return@mapNotNull null
                val relatedVideoId = extractRelatedVideoId(itemUrl) ?: return@mapNotNull null
                val duration = (item as? org.schabi.newpipe.extractor.stream.StreamInfoItem)?.duration ?: 0L
                val uploader = (item as? org.schabi.newpipe.extractor.stream.StreamInfoItem)?.uploaderName ?: ""
                RelatedVideo(
                    videoId = relatedVideoId,
                    title = item.name,
                    uploaderName = uploader,
                    durationSeconds = duration,
                    thumbnailUrl = item.thumbnails.firstOrNull()?.url
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun extractRelatedVideoId(url: String): String? {
        val match = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""").find(url)
        return match?.groupValues?.get(1)
    }

    // A stage that keeps failing gets skipped for a while, otherwise every single video pays for
    // its failed retries (about 16s in the logs) before the stage that works even starts.
    private class Breaker(private val name: String, private val limit: Int = 3, private val pauseMs: Long = 10 * 60_000L) {
        private var fails = 0
        private var until = 0L
        val open: Boolean get() = System.currentTimeMillis() < until
        val streak: Int get() = fails
        fun ok() { fails = 0 }
        fun fail() {
            fails++
            if (fails >= limit) {
                until = System.currentTimeMillis() + pauseMs
                fails = limit - 1 // one more miss after the pause and it closes again right away
                xlog("$name failed $limit times in a row, skipping it for ${pauseMs / 60_000} min")
            }
        }
    }

    private val newPipeBreaker = Breaker("NewPipe")
    private val pipedBreaker = Breaker("Piped")

    @Volatile private var lastNewPipeError: String? = null

    private fun xlog(msg: String) = dev.sparkynox.sparkytube.logs.LogRecorder.i("Extract", msg)

    private suspend fun doResolve(videoId: String): ResolvedStream? {
        val t0 = System.currentTimeMillis()
        if (!newPipeBreaker.open) {
            // after a miss one try is enough, the 5 tries are for network blips
            val newPipeResult = tryNewPipe(videoId, if (newPipeBreaker.streak == 0) 5 else 1)
            if (newPipeResult != null) {
                newPipeBreaker.ok()
                xlog("NewPipe ok in ${System.currentTimeMillis() - t0} ms")
                return newPipeResult
            }
            xlog("NewPipe failed after ${System.currentTimeMillis() - t0} ms: $lastNewPipeError")
            newPipeBreaker.fail()
        }

        // NewPipeExtractor failed -- most commonly because it scrapes
        // YouTube anonymously (no auth cookies), which is exactly what
        // trips age-restricted/gated videos. Try the fallback chain, in
        // order: Piped public instances first (fast, server-side auth
        // handling, no local heavy lifting), then the personal
        // yt-dlp-backed Render server if configured, then InnerTubeX
        // (pure Kotlin, in-app) as the last resort. Each stage is a no-op miss (not a crash) if
        // unavailable/unconfigured, so this chain degrades gracefully.
        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isPipedFallbackEnabled(appContextRef) && !pipedBreaker.open) {
            val t1 = System.currentTimeMillis()
            val pipedResult = PipedResolver.resolve(videoId)
            if (pipedResult != null) {
                pipedBreaker.ok()
                xlog("Piped ok in ${System.currentTimeMillis() - t1} ms")
                cacheResolved(videoId, pipedResult)
                return pipedResult
            }
            xlog("Piped failed after ${System.currentTimeMillis() - t1} ms")
            pipedBreaker.fail()
        }

        val serverFallback = ServerFallbackResolver.resolve(videoId)
        if (serverFallback != null) {
            cacheResolved(videoId, serverFallback)
            return serverFallback
        }

        if (dev.sparkynox.sparkytube.settings.SettingsPrefs.isInnerTubeXFallbackEnabled(appContextRef)) {
            InnerTubeXResolver.init(appContextRef)
            val itx = InnerTubeXResolver.resolve(videoId)
            if (itx != null) {
                xlog("InnerTubeX ok, ${System.currentTimeMillis() - t0} ms since the start")
                cacheResolved(videoId, itx)
                return itx
            }
        }

        return null
    }

    // Set once from MainActivity/Application on startup so the fallback
    // chain above can read settings toggles without every call site
    // needing to thread a Context through resolvePlayableUrl(). Safe as
    // an application-scoped context (never an Activity context, so no
    // leak risk).
    private lateinit var appContextRef: android.content.Context

    fun attachContext(context: android.content.Context) {
        appContextRef = context.applicationContext
    }

    /**
     * Target resolution every resolver's "pick a default quality" logic
     * closest-matches against (see PipedResolver, ServerFallbackResolver,
     * and the closest-match spots below) -- reads the user's Settings
     * choice via SettingsPrefs, falling back to 360 if attachContext()
     * hasn't run yet for some reason (shouldn't normally happen, since
     * MainActivity.onCreate calls it before any resolve can happen, but
     * this keeps every call site crash-safe regardless).
     */
    /** Display-friendly label for quality pickers without changing internal QualityOption.label / download filenames. */
    fun formatQualityLabel(rawLabel: String, resolutionValue: Int = 0): String {
        val h = if (resolutionValue > 0) resolutionValue
            else Regex("""(\d{3,4})p""").find(rawLabel)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val clean = rawLabel.trim()
        if (clean.contains("(2K)", ignoreCase = true) ||
            clean.contains("(4K)", ignoreCase = true) ||
            clean.contains("(8K)", ignoreCase = true)
        ) {
            return clean
        }
        return when {
            h >= 4320 -> "${clean.ifBlank { "${h}p" }} (8K)"
            h >= 2160 -> "${clean.ifBlank { "${h}p" }} (4K)"
            h >= 1440 -> "${clean.ifBlank { "${h}p" }} (2K)"
            else -> clean.ifBlank { if (h > 0) "${h}p" else "Auto" }
        }
    }

    fun preferredQualityTarget(): Int {
        if (!::appContextRef.isInitialized) return 360
        // Smart Auto: real measured throughput wins, capped at 360p so auto-switching stays smooth
        // and prefers single-stream progressive mp4 over 480p adaptive streams that stall/403 on slow links.
        // Users can still pick higher qualities (480p–4K) manually.
        val measured = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
        if (measured > 0) {
            val kbps = measured * 8 / 1000
            return when {
                kbps >= 1_200 -> 360     // >= 150 KB/s (Smart Auto cap)
                kbps >= 600 -> 240       // >= 75 KB/s
                else -> 144              // < 75 KB/s (50 KB/s range)
            }
        }
        val est = linkKbps()
        return when {
            est in 1..600 -> 144
            est in 601..1_200 -> 240
            else -> 360
        }
    }

    /** Picks the highest quality at or below target (or lowest available if none fit).
     *  On slow networks or Data Saver, prefers lower resolutions (360 -> 240 -> 144p). */
    fun pickSmartQuality(qualities: List<QualityOption>, dataSaver: Boolean): QualityOption? {
        if (qualities.isEmpty()) return null
        dev.sparkynox.sparkytube.plugins.api.PluginHooks.pickQuality(qualities, dataSaver)?.let { return it }
        if (dataSaver) return qualities.minByOrNull { it.resolutionValue }
        val target = preferredQualityTarget()
        val atOrBelow = qualities.filter { it.resolutionValue > 0 && it.resolutionValue <= target }
        return if (atOrBelow.isNotEmpty()) {
            // prefer progressive (single HTTP request) when bitrate/resolution is <= 360p
            atOrBelow.maxWithOrNull(compareBy<QualityOption> { it.resolutionValue }.thenBy { it.audioUrl == null })
        } else {
            qualities.minByOrNull { if (it.resolutionValue > 0) it.resolutionValue else Int.MAX_VALUE }
        }
    }

    /** Required measured bytes/sec before a resolution is considered safe without stalling. */
    fun minBytesPerSecFor(resolutionValue: Int): Long = when {
        resolutionValue >= 1080 -> 900_000L
        resolutionValue >= 720 -> 450_000L
        resolutionValue >= 480 -> 220_000L
        resolutionValue >= 360 -> 110_000L
        resolutionValue >= 240 -> 55_000L
        else -> 0L
    }

    private fun linkKbps(): Long {
        val cm = appContextRef.getSystemService(android.net.ConnectivityManager::class.java) ?: return 0
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return 0
        return caps.linkDownstreamBandwidthKbps.toLong()
    }

    private suspend fun tryNewPipe(videoId: String, maxAttempts: Int = 5): ResolvedStream? {
        init()
        repeat(maxAttempts) { attempt ->
            try {
                val url = "https://www.youtube.com/watch?v=$videoId"
                // Lower-level API instead of StreamInfo.getInfo(): that
                // convenience wrapper does THREE extraction passes
                // (extractImportantData -> extractStreams ->
                // extractOptionalData), and the third pass fetches related
                // videos, comment-panel meta-info, etc. that this app never
                // uses. Going straight to the StreamExtractor and calling
                // fetchPage() + the specific getters we need skips that
                // whole third pass — same stream URLs, less network/parse
                // work, faster perceived load time.
                val extractor = ServiceList.YouTube.getStreamExtractor(url)
                extractor.fetchPage()

                val streamName = extractor.name
                // Just the raw text -- used only for chapter timestamp
                // parsing. Wrapped in runCatching since a missing/blocked
                // description shouldn't fail the whole resolve, chapters
                // are a nice-to-have.
                val streamDescription = runCatching { extractor.description?.content }.getOrNull()
                val streamDuration = extractor.length
                val streamType = extractor.streamType
                val streamHlsUrl = extractor.hlsUrl

                // Pick the original-language audio track by default (not
                // just the highest bitrate one) — multi-dub videos can have
                // a dub encoded at a higher bitrate than the original,
                // which was causing the wrong language to auto-play.
                // AudioTrackType.ORIGINAL is NewPipeExtractor's own signal
                // for "this is the video's native audio track, not a dub."
                val ctxOrNull = if (::appContextRef.isInitialized) appContextRef else null
                fun isBlockedOrCooled(url: String): Boolean {
                    val c = ClientHealth.clientFromUrl(url) ?: return false
                    return LazyLunoResolver.isClientDisabled(c) || ClientHealth.isCoolingDown(ctxOrNull, c)
                }
                fun <T> preferHealthy(list: List<T>, urlOf: (T) -> String): List<T> {
                    val preferred = list.filterNot {
                        val c = ClientHealth.clientFromUrl(urlOf(it))
                        c == "VISIONOS" || (c != null && (LazyLunoResolver.isClientDisabled(c) || ClientHealth.isCoolingDown(ctxOrNull, c)))
                    }
                    if (preferred.isNotEmpty()) return preferred
                    return list.filterNot { isBlockedOrCooled(urlOf(it)) }
                }

                val allAudioStreams = extractor.audioStreams ?: emptyList()
                val rawUrlAudioStreams = allAudioStreams.filter { it.isUrl }
                val urlAudioStreams = preferHealthy(rawUrlAudioStreams) { it.content }
                val originalAudioStreams = urlAudioStreams.filter {
                    it.audioTrackType == org.schabi.newpipe.extractor.stream.AudioTrackType.ORIGINAL
                }
                val bestAudioUrl = (originalAudioStreams.ifEmpty { urlAudioStreams })
                    .maxByOrNull { it.averageBitrate }
                    ?.content

                // .content + isUrl() is the current NewPipeExtractor API
                // (.url is deprecated and only wraps this same check).
                // Progressive streams (video+audio combined) exist, but
                // YouTube has capped these at 360p since ~2015 — anything
                // above that only comes from adaptive/DASH video-only
                // streams, which is why 480p-1080p+ never showed up when
                // only progressive streams were considered.
                val rawVideoStreams = extractor.videoStreams.filter { it.isUrl }
                val lowRam = dev.sparkynox.sparkytube.player.VideoCodecHelper.preferSmoothLowRam(ctxOrNull)
                val progressiveOptions = preferHealthy(rawVideoStreams) { it.content }
                    .sortedWith(
                        compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> {
                            dev.sparkynox.sparkytube.player.VideoCodecHelper.codecScore(ctxOrNull, it.format?.mimeType, it.itagItem?.codec)
                        }
                            .thenByDescending { !lowRam || (it.itagItem?.fps ?: 0) <= 30 }
                            .thenByDescending { it.itagItem?.bitrate ?: 0 }
                    )
                    .mapNotNull { stream ->
                        val res = stream.getResolution() ?: return@mapNotNull null
                        val resNum = Regex("""^(\d+)p""").find(res)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        QualityOption(label = res, url = stream.content, resolutionValue = resNum, audioUrl = null)
                    }

                val allVideoOnlyStreams = extractor.videoOnlyStreams ?: emptyList()
                val adaptiveOptions = if (bestAudioUrl != null) {
                    // Only build adaptive options when we actually have an
                    // audio track to mux — an adaptive stream with a null
                    // audioUrl would get misread downstream as "already has
                    // audio" (that's what null means for progressive
                    // streams), silently producing a silent video.
                    val rawVideoOnly = allVideoOnlyStreams.filter { it.isUrl }
                    preferHealthy(rawVideoOnly) { it.content }
                        .sortedWith(
                            compareByDescending<org.schabi.newpipe.extractor.stream.VideoStream> {
                                dev.sparkynox.sparkytube.player.VideoCodecHelper.codecScore(ctxOrNull, it.format?.mimeType, it.itagItem?.codec)
                            }
                                .thenByDescending { !lowRam || (it.itagItem?.fps ?: 0) <= 30 }
                                .thenByDescending { it.itagItem?.bitrate ?: 0 }
                        )
                        .mapNotNull { stream ->
                            val res = stream.getResolution() ?: return@mapNotNull null
                            val resNum = Regex("""^(\d+)p""").find(res)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            QualityOption(label = res, url = stream.content, resolutionValue = resNum, audioUrl = bestAudioUrl)
                        }
                } else {
                    emptyList()
                }

                android.util.Log.d(
                    "StreamExtractor",
                    "videoId=$videoId progressiveStreams=${progressiveOptions.size} " +
                    "videoOnlyStreams=${allVideoOnlyStreams.size} audioStreams=${allAudioStreams.size} " +
                    "bestAudioUrl=${bestAudioUrl != null} -> progressiveOptions=${progressiveOptions.size} adaptiveOptions=${adaptiveOptions.size}"
                )

                // One entry per distinct language track (picking the best
                // bitrate variant of each), for the manual audio-track
                // picker. Only meaningful for adaptive/multi-dub videos —
                // progressive streams have audio baked into the video
                // itself with nothing separate to switch.
                val audioTrackOptions = urlAudioStreams
                    .groupBy { it.audioLocale?.displayName ?: it.audioTrackId ?: "default" }
                    .map { (label, streams) ->
                        val best = streams.maxByOrNull { it.averageBitrate }!!
                        val isOriginal = best.audioTrackType == org.schabi.newpipe.extractor.stream.AudioTrackType.ORIGINAL
                        AudioTrackOption(
                            label = if (isOriginal) "$label (original)" else label,
                            url = best.content,
                            isOriginal = isOriginal
                        )
                    }
                    .sortedByDescending { it.isOriginal }

                val qualities = (progressiveOptions + adaptiveOptions)
                    // Prefer the adaptive version of a resolution when both
                    // exist (adaptive is almost always better encoded), so
                    // sort adaptive first within the same label before
                    // distinctBy keeps the first occurrence.
                    .sortedByDescending { it.audioUrl != null }
                    .distinctBy { it.label }
                    .sortedByDescending { it.resolutionValue }

                val isLiveStream = streamType == org.schabi.newpipe.extractor.stream.StreamType.LIVE_STREAM ||
                    streamType == org.schabi.newpipe.extractor.stream.StreamType.AUDIO_LIVE_STREAM

                val result = if (qualities.isNotEmpty()) {
                    // Default playback quality is 360p specifically (not the
                    // highest available, which could be 4K/8K on adaptive
                    // streams and burn a lot of data by default) — the full
                    // quality list is untouched, this only picks which entry
                    // auto-plays first. Falls back to the closest available
                    // resolution if this particular video doesn't have 360p.
                    val defaultQuality = qualities.minByOrNull { kotlin.math.abs(it.resolutionValue - preferredQualityTarget()) }
                        ?: qualities.first()
                    ResolvedStream(
                        url = defaultQuality.url,
                        title = streamName ?: "",
                        isHls = false,
                        durationSeconds = streamDuration,
                        availableQualities = qualities,
                        isLive = isLiveStream,
                        defaultAudioUrl = defaultQuality.audioUrl,
                        defaultQualityLabel = defaultQuality.label,
                        availableAudioTracks = if (audioTrackOptions.size > 1) audioTrackOptions else emptyList(),
                        description = streamDescription
                    )
                } else {
                    // Fallback: HLS manifest if YouTube only offered adaptive/live
                    // streams (no per-quality picker possible here — HLS master
                    // playlist handles adaptive switching internally, which
                    // ExoPlayer follows automatically). This is also where actual
                    // live broadcasts land, since NewPipeExtractor exposes no
                    // progressive/adaptive video streams for those, only the HLS
                    // manifest.
                    val hlsUrl = streamHlsUrl
                    if (!hlsUrl.isNullOrEmpty()) {
                        ResolvedStream(
                            url = hlsUrl,
                            title = streamName ?: "",
                            isHls = true,
                            durationSeconds = streamDuration,
                            availableQualities = emptyList(),
                            isLive = isLiveStream
                        )
                    } else {
                        null
                    }
                }

                if (result != null) {
                    synchronized(cache) {
                        if (cache.size >= CACHE_MAX_ENTRIES) cache.remove(cache.keys.first())
                    }
                    cache[videoId] = System.currentTimeMillis() to result
                    return result
                }
                // NewPipe parsed the page but found no usable streams at
                // all — rare, and retrying won't change that.
                return null
            } catch (e: Exception) {
                lastNewPipeError = "${e.javaClass.simpleName}: ${e.message?.take(120)}"
                // Exponential backoff across up to 5 attempts — covers
                // transient mobile-network hiccups (timeout, connection
                // reset, brief connectivity loss) that a single short retry
                // wouldn't survive. Only the final attempt failing surfaces
                // as a real error to the user (age-gated, extractor needs
                // updating, etc.).
                if (attempt < maxAttempts - 1) {
                    val backoffMs = 200L * (attempt + 1)
                    kotlinx.coroutines.delay(backoffMs)
                }
            }
        }
        return null
    }

    data class ResolvedStream(
        val url: String,
        val title: String,
        val isHls: Boolean,
        val durationSeconds: Long,
        val availableQualities: List<QualityOption> = emptyList(),
        // True for an actual live broadcast (info.streamType == LIVE_STREAM),
        // not just "happens to be HLS" -- YouTube also serves HLS for some
        // ended/VOD content. Live streams skip native ExoPlayer takeover
        // entirely and stay on the WebView's own player (see MainActivity),
        // since the muted-background-WebView + visible-ExoPlayer trick used
        // for regular videos doesn't make sense for a live broadcast.
        val isLive: Boolean = false,
        // Audio URL to mux alongside the default quality's video-only URL.
        // Null when `url` is already a progressive (video+audio combined)
        // stream or an HLS manifest — only set when the default pick
        // is an adaptive video-only stream.
        val defaultAudioUrl: String? = null,
        // Which entry in availableQualities was actually picked as default
        // (360p when available — see doResolve) — MainActivity uses this to
        // correctly highlight the current selection in the quality picker
        // instead of assuming it's always the first/highest entry.
        val defaultQualityLabel: String? = null,
        // All available audio tracks for videos with multiple language
        // dubs, so the user can manually switch away from the
        // originally-selected (default: original-language) track.
        // Empty for progressive-only videos, since those bundle audio
        // into the video stream itself with no separate track to pick.
        val availableAudioTracks: List<AudioTrackOption> = emptyList(),
        // Raw description text -- only used to pull chapter timestamps out
        // of it (see ChapterParser). Null on resolvers that don't expose
        // it, in which case chapters just don't show for that video.
        val description: String? = null,
        // audio-only streams with their bitrate, only used by the download dialogs
        val downloadAudios: List<DownloadAudioOption> = emptyList(),
        // true when a fast first pass was returned and better qualities may still arrive (LazyLuno)
        val partial: Boolean = false,
        // true when resolved via a LazyAria server so MainActivity can fetch direct NewPipe links in background for downloads
        val fromLazyAria: Boolean = false,
    )

    data class QualityOption(
        val label: String,      // e.g. "1080p", "720p", "360p"
        val url: String,
        val resolutionValue: Int, // numeric part, for sorting
        // Progressive streams (YouTube caps these at 360p) already contain
        // audio, so this is null for those. Adaptive/DASH streams (the only
        // way to get 480p and above) are video-only and need this audio
        // track muxed in separately by ExoPlayer at playback time.
        val audioUrl: String? = null
    )

    data class DownloadAudioOption(
        val label: String,   // e.g. "129 kbps (m4a)"
        val url: String,
        val ext: String,
        val kbps: Int
    )

    data class AudioTrackOption(
        val label: String,   // e.g. "English (original)", "Hindi", or "Track 1" if unnamed
        val url: String,
        val isOriginal: Boolean
    )
}

/**
 * NewPipeExtractor fires several HTTP calls per video resolve (player
 * response, config, sometimes an innertube call or two) -- the old
 * HttpURLConnection version opened a fresh TCP+TLS connection every
 * single time since there's no pooling/keep-alive with that API, which
 * was the actual bottleneck (not NewPipe's parsing itself). OkHttp
 * reuses connections to the same host automatically and speaks HTTP/2,
 * so back-to-back calls to googlevideo/youtube domains land way faster.
 */
private val sharedHttpClient = dev.sparkynox.sparkytube.net.SharedHttp.builder()
    .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
    .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
    .build()

/** Minimal blocking Downloader impl required by NewPipeExtractor. */
private object SparkyDownloader : Downloader() {
    override fun execute(request: Request): Response {
        val builder = okhttp3.Request.Builder().url(request.url())

        val headers = okhttp3.Headers.Builder()
        request.headers().forEach { (key, values) ->
            values.forEach { v -> headers.add(key, v) }
        }
        if (request.headers()["User-Agent"] == null) {
            headers.add("User-Agent", "Mozilla/5.0 (Linux; Android 13) SparkyTube")
        }
        builder.headers(headers.build())

        val body = request.dataToSend()
        val method = request.httpMethod()
        if (body != null) {
            builder.method(method, body.toRequestBody())
        } else if (method == "POST" || method == "PUT") {
            // some NewPipe calls are POST with no body -- OkHttp requires
            // a non-null body for those methods or it throws
            builder.method(method, ByteArray(0).toRequestBody())
        } else {
            builder.method(method, null)
        }

        sharedHttpClient.newCall(builder.build()).execute().use { resp ->
            val bodyString = resp.body?.string() ?: ""

            if (resp.code == 429) {
                throw IOException("Rate limited (429) while extracting stream info")
            }

            val respHeaders = mutableMapOf<String, MutableList<String>>()
            resp.headers.forEach { (k, v) ->
                respHeaders.getOrPut(k) { mutableListOf() }.add(v)
            }

            return Response(resp.code, resp.message, respHeaders, bodyString, resp.request.url.toString())
        }
    }
}
