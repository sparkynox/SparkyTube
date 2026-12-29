package dev.sparkynox.sparkytube.extractor

import android.content.Context
import android.webkit.CookieManager
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.Locale

// LazyLuno (beta) -> ResolvedStream. the json comes from lazyluno_jni.cpp
object LazyLunoResolver {

    private const val TAG = "LazyLuno"
    private const val HEDGE_DELAY_MS = 1_800L

    @Volatile private var appContext: Context? = null
    @Volatile private var remoteOrder: List<String> = emptyList()
    @Volatile private var remoteDisabled: Set<String> = emptySet()

    /** Called by ed25519-verified RemoteConfig to reorder or disable InnerTube clients without an APK update. */
    fun setRemoteRouting(order: List<String>, disabled: Set<String>) {
        remoteOrder = order.map { ClientHealth.normalizeClient(it) }.filter { it.isNotEmpty() }.distinct()
        remoteDisabled = disabled.map { ClientHealth.normalizeClient(it) }.filter { it.isNotEmpty() }.toSet()
    }

    fun isClientDisabled(client: String): Boolean =
        ClientHealth.normalizeClient(client) in remoteDisabled

    @Volatile
    var lastErrorMessage: String? = null
        private set

    // streams of the fast pass, kept for a few videos so the background upgrade can merge into them
    private val fastStreams = java.util.concurrent.ConcurrentHashMap<String, List<S>>()
    private val upgradePool = java.util.concurrent.Executors.newFixedThreadPool(4)
    // the TV clients always answered "no streams" without a PO token in testing, so only IOS is worth a try here
    // VISIONOS is excluded from defaults because googlevideo frequently returns HTTP 403 on it without PO tokens.
    // ANDROID_APP and ANDROID_VR run without login/PO token and can be reordered or re-enabled via RemoteConfig.
    private val UPGRADE_CLIENTS = listOf("ANDROID_VR", "ANDROID_APP")

    // googlevideo refused the streams of these videos: no direct clients for 10 minutes
    private val refused = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val signedInTried = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val signedInRefused = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun onRefused(videoId: String, failingUrl: String? = null) {
        val until = System.currentTimeMillis() + 10 * 60_000
        refused[videoId] = until
        fastStreams.remove(videoId)
        val hasPot = failingUrl?.contains("pot=") == true
        val client = failingUrl?.let { Regex("[?&]c=([^&]+)").find(it)?.groupValues?.get(1) } ?: "unknown"
        if (client != "unknown") ClientHealth.recordRefused(appContext, client, 403)
        if (hasPot || client.startsWith("TV")) {
            signedInRefused[videoId] = until
            val reason = if (hasPot) "with PO token" else "signed-in TV stream"
            LogRecorder.i(TAG, "googlevideo refused $client stream ($reason) of $videoId, skipping LazyLuno for 10 min")
        } else {
            LogRecorder.i(TAG, "googlevideo refused $client stream (pot=0) of $videoId, direct clients skipped for 10 min")
        }
    }

    private fun isRefused(videoId: String) = (refused[videoId] ?: 0L) > System.currentTimeMillis()
    private fun isSignedInTried(videoId: String) = (signedInTried[videoId] ?: 0L) > System.currentTimeMillis()
    private fun isSignedInRefused(videoId: String) = (signedInRefused[videoId] ?: 0L) > System.currentTimeMillis()

    private fun visitorFor(ctx: Context): String =
        dev.sparkynox.sparkytube.auth.Session.visitorData ?: PoTokenService.visitorDataBlocking(ctx) ?: ""

    /** Called a moment after app start: fetches visitorData and starts the PO token, so the first video does not wait for them. */
    fun prewarm(ctx: Context) {
        Thread {
            try { visitorFor(ctx) } catch (_: Throwable) { }
            PoTokenService.warm(ctx)
        }.start()
    }

    // live broadcasts only answer with an HLS manifest; race all candidate clients in parallel for fast start
    private val LIVE_CLIENT_LIST = listOf("IOS", "ANDROID_VR", "TVHTML5", "MWEB")
    private val liveIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    /** Called by the feed when a card says LIVE, so the resolve races the HLS clients right away. */
    fun markLive(videoId: String) {
        liveIds.add(videoId)
        if (liveIds.size > 200) synchronized(liveIds) { liveIds.remove(liveIds.first()) }
    }

    /** Called on tap of a known 18+ card so BotGuard mints the account-bound PO token while the watch page opens. */
    fun prewarmAge(ctx: Context, videoId: String) {
        val appCtx = ctx.applicationContext
        racePool.execute {
            try {
                val cookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull().orEmpty()
                if (cookie.isEmpty()) return@execute
                val accountId = dev.sparkynox.sparkytube.auth.Session.dataSyncId?.substringBefore("||")?.takeIf { it.isNotBlank() }
                PoTokenService.forVideo(appCtx, videoId, accountId)
            } catch (_: Throwable) { }
        }
    }

    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.FutureTask<StreamExtractor.ResolvedStream?>>()

    /** Blocking. Null = failed, see lastErrorMessage. A second caller for the same video waits for the first. */
    fun resolve(ctx: Context, videoId: String, clients: String = ""): StreamExtractor.ResolvedStream? {
        val key = "$videoId|$clients"
        val mine = java.util.concurrent.FutureTask { resolveNow(ctx, videoId, clients) }
        val running = inFlight.putIfAbsent(key, mine)
        if (running == null) {
            try { mine.run() } finally { inFlight.remove(key, mine) }
        }
        return try {
            val task = running ?: mine
            if (clients == "AGE") task.get(18L, java.util.concurrent.TimeUnit.SECONDS) else task.get()
        } catch (e: java.util.concurrent.TimeoutException) {
            LogRecorder.w(TAG, "resolve($videoId, $clients) timed out after 18s, moving to fallback")
            null
        } catch (_: Exception) { null }
    }

    private fun resolveNow(ctx: Context, videoId: String, clients: String): StreamExtractor.ResolvedStream? {
        if (!LazyLuno.available()) {
            lastErrorMessage = "liblazyluno.so didn't load on this device"
            return null
        }
        val t0 = System.currentTimeMillis()
        // the logged-in YouTube session, only used by LazyLuno's auth fallback
        val cookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull().orEmpty()
        // a video that already showed an age gate goes straight to the signed in clients
        val known18 = dev.sparkynox.sparkytube.history.AgeRestrictedStore.has(ctx, videoId)
        val useClients = if (clients.isEmpty() && known18 && cookie.isNotEmpty()) "AGE" else clients
        // age-restricted: the TV clients want a PO token, a fresh one for this video (a few seconds, only for these)
        var pot: String? = null
        var vd = ""
        var playerTok = ""
        if (useClients == "AGE") {
            // signed in: googlevideo ties the streaming token to the account id (the part before "||" of the datasync id),
            // a token made for the visitor gets a 403 on signed-in urls
            val accountId = dev.sparkynox.sparkytube.auth.Session.dataSyncId?.substringBefore("||")?.takeIf { it.isNotBlank() }
            PoTokenService.forVideo(ctx, videoId, accountId)?.let { (v, pt, gvs) ->
                vd = v; playerTok = pt; pot = gvs
                signedInTried[videoId] = System.currentTimeMillis() + 10 * 60_000
            }
            LogRecorder.i(TAG, "signed-in PO token ${if (pot != null) "ready" else "not available"} for $videoId (${if (accountId != null) "account" else "visitor"} bound)")
        } else if (cookie.isEmpty() && (useClients == "MWEB" || useClients == "WEB" || useClients.isEmpty())) {
            PoTokenService.ready()?.let { (v, gvs) -> vd = v; pot = gvs }
        }
        val raw = try {
            LazyLuno.resolveJson(videoId, cookie, "en", Locale.getDefault().country.ifBlank { "US" }, useClients, vd, playerTok)
        } catch (t: Throwable) {
            lastErrorMessage = "${t.javaClass.simpleName}: ${t.message}"
            LogRecorder.e(TAG, "native call failed", t)
            return null
        } ?: return null

        val o = try { JSONObject(raw) } catch (e: Exception) {
            lastErrorMessage = "unreadable answer from the native side"
            return null
        }
        if (o.optBoolean("age")) dev.sparkynox.sparkytube.history.AgeRestrictedStore.mark(ctx, videoId)
        if (!o.optBoolean("ok")) {
            lastErrorMessage = o.optString("error", "unknown error")
            if (o.optBoolean("age") && cookie.isEmpty()) {
                lastErrorMessage = "This video is age-restricted. Sign in with an adult account (Home tab) to watch it."
            }
            // age-restricted and the native clients found nothing: read the signed in MWEB answer ourselves
            if (useClients == "AGE" && cookie.isNotEmpty()) ageViaKotlin(ctx, videoId, playerTok, pot)?.let { return it }
            LogRecorder.w(TAG, "failed in ${System.currentTimeMillis() - t0} ms: $lastErrorMessage")
            return null
        }
        val clientName = o.optString("client")
        val pbUrl = o.optString("pb")
        if (pbUrl.isNotEmpty() && cookie.isNotEmpty()) {
            dev.sparkynox.sparkytube.history.InnerTubeHistory.seedTracking(
                videoId = videoId,
                playbackUrl = pbUrl,
                watchtimeUrl = o.optString("wt").takeIf { it.isNotBlank() },
                lengthSec = o.optLong("durationMs") / 1000L,
                clientName = clientName.ifBlank { "TVHTML5" },
            )
        }
        // Never recycle a refused direct client (e.g. VISIONOS returning 403) during retry/rescue,
        // even when a PO token was minted for AGE: bail out so fallback jumps straight to LazyAria / NewPipe.
        if (isRefused(videoId) && clientName in listOf("VISIONOS", "ANDROID_VR", "ANDROID_APP")) {
            LogRecorder.i(TAG, "skipping refused direct client $clientName for $videoId")
            lastErrorMessage = "direct client $clientName was refused for this video"
            return null
        }
        val streams = readStreams(o, pot)
        val result = build(ctx, o.optString("title"), o.optLong("durationMs") / 1000, o.optBoolean("live"),
            o.optString("hls"), streams)
        if (result != null && clients.isNotEmpty()) {
            fastStreams[videoId] = streams
            if (fastStreams.size > 6) fastStreams.keys.firstOrNull { it != videoId }?.let { fastStreams.remove(it) }
        }
        if (result == null) {
            lastErrorMessage = "no playable stream in the answer (client $clientName)"
            LogRecorder.w(TAG, lastErrorMessage!!)
            return null
        }
        lastErrorMessage = null
        LogRecorder.i(
            TAG, "ok in ${System.currentTimeMillis() - t0} ms, client=$clientName, " +
                "dataSaver=${SettingsPrefs.isDataSaverEnabled(ctx)}, " +
                "qualities: ${result.availableQualities.joinToString { it.label }}" +
                o.optString("note").let { if (it.isBlank()) "" else ", note: $it" }
        )
        return result
    }

    private class S(
        val url: String, val mime: String, val h: Int, val bitrate: Long, val kind: String,
        // dub info of an audio stream (empty on single language videos)
        val atId: String = "", val atName: String = "", val atDef: Boolean = false,
    )

    // youtube marks the dub in the url too: xtags=acont=original:lang=hi-IN
    private fun xtags(url: String): String =
        Regex("[?&]xtags=([^&]*)").find(url)?.groupValues?.get(1)?.let { java.net.URLDecoder.decode(it, "UTF-8") } ?: ""

    private fun trackKey(s: S): String = s.atId.ifEmpty { xtags(s.url) }

    private fun isOriginal(list: List<S>): Boolean =
        list.any { it.atName.contains("original", true) || xtags(it.url).contains("acont=original") }

    private fun bestAudio(list: List<S>): S? =
        list.filter { it.mime.contains("mp4") }.maxByOrNull { it.bitrate } ?: list.maxByOrNull { it.bitrate }

    private fun withPot(url: String, pot: String?): String =
        // the TV clients don't take a PO token, a foreign one on their urls only risks a refusal
        if (pot == null || !url.contains("googlevideo.com") || url.contains("pot=") || url.contains("c=TVHTML5")) url
        else url + (if (url.contains('?')) "&" else "?") + "pot=" + android.net.Uri.encode(pot)

    /**
     * Age-restricted videos, second try: the same /player answer the history code already gets (signed in, MWEB, with the
     * video's PO token), read here. Whatever it holds is logged (status, how many formats have a plain url, how many are
     * ciphered, whether it is SABR only), so the next log shows exactly what is in the way.
     */
    private fun ageViaKotlin(ctx: Context, videoId: String, playerTok: String, pot: String?): StreamExtractor.ResolvedStream? {
        for ((client, id) in listOf("MWEB" to "2", "WEB" to "1")) {
            try {
                val body = JSONObject().put("videoId", videoId).put("contentCheckOk", true).put("racyCheckOk", true)
                if (playerTok.isNotEmpty()) body.put("serviceIntegrityDimensions", JSONObject().put("poToken", playerTok))
                val root = dev.sparkynox.sparkytube.homefeed.InnerTubeClient.post("player", body, client, id)
                val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
                val sd = root.optJSONObject("streamingData")
                val muxed = sd?.optJSONArray("formats")
                val adaptive = sd?.optJSONArray("adaptiveFormats")
                val all = ArrayList<S>()
                var withUrl = 0
                var ciphered = 0
                fun scan(a: org.json.JSONArray?, isMuxed: Boolean) {
                    if (a == null) return
                    for (i in 0 until a.length()) {
                        val f = a.getJSONObject(i)
                        val url = f.optString("url")
                        if (url.isEmpty()) { if (f.has("signatureCipher") || f.has("cipher")) ciphered++; continue }
                        withUrl++
                        val mime = f.optString("mimeType")
                        val kind = if (isMuxed) "muxed" else if (mime.startsWith("audio")) "audio" else "video"
                        val at = f.optJSONObject("audioTrack")
                        all += S(
                            withPot(url, pot), mime, f.optInt("height"), f.optLong("bitrate"), kind,
                            at?.optString("id").orEmpty(), at?.optString("displayName").orEmpty(), at?.optBoolean("audioIsDefault") == true,
                        )
                    }
                }
                scan(muxed, true)
                scan(adaptive, false)
                val hls = sd?.optString("hlsManifestUrl").orEmpty()
                LogRecorder.i(TAG, "age fallback $client: status=$status, formats=${muxed?.length() ?: 0}+${adaptive?.length() ?: 0}, " +
                    "plain url=$withUrl, ciphered=$ciphered, sabr=${sd?.has("serverAbrStreamingUrl") == true}, hls=${hls.isNotEmpty()}")
                if (all.isEmpty() && hls.isEmpty()) continue
                val d = root.optJSONObject("videoDetails")
                build(
                    ctx, d?.optString("title").orEmpty(), d?.optString("lengthSeconds")?.toLongOrNull() ?: 0L,
                    d?.optBoolean("isLive") == true, hls, all,
                )?.let { return it }
            } catch (e: Exception) {
                LogRecorder.w(TAG, "age fallback $client failed: ${e.message}")
            }
        }
        return null
    }

    private fun readStreams(o: JSONObject, pot: String? = null): List<S> {
        val arr = o.optJSONArray("streams") ?: return emptyList()
        val all = ArrayList<S>()
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val url = s.optString("url")
            if (url.isNotEmpty()) all += S(
                withPot(url, pot), s.optString("mime"), s.optInt("h"), s.optLong("bitrate"), s.optString("kind"),
                s.optString("atid"), s.optString("atname"), s.optBoolean("atdef"),
            )
        }
        return all
    }

    private fun build(
        ctx: Context, title: String, duration: Long, live: Boolean, hls: String, all: List<S>,
        partial: Boolean = false,
    ): StreamExtractor.ResolvedStream? {
        // live broadcast: the HLS manifest is the stream, ExoPlayer follows the live edge by itself
        if ((all.isEmpty() || live) && hls.isNotEmpty()) {
            return StreamExtractor.ResolvedStream(url = hls, title = title, isHls = true, durationSeconds = duration, isLive = live)
        }

        val allAudios = all.filter { it.kind == "audio" }
        // more than one dub: the original language plays by default (the best bitrate one is often an english dub)
        val tracks = allAudios.filter { trackKey(it).isNotEmpty() }.groupBy { trackKey(it) }
        val preferOrig = SettingsPrefs.isPreferOriginalAudioEnabled(ctx)
        val defaultTrack = if (preferOrig) {
            tracks.entries.firstOrNull { isOriginal(it.value) }
                ?: tracks.entries.firstOrNull { e -> e.value.any { it.atDef } }
                ?: tracks.entries.firstOrNull()
        } else {
            tracks.entries.firstOrNull { e -> e.value.any { it.atDef } }
                ?: tracks.entries.firstOrNull { isOriginal(it.value) }
                ?: tracks.entries.firstOrNull()
        }
        val multiDub = tracks.size > 1 && defaultTrack != null
        val audios = if (multiDub) defaultTrack!!.value else allAudios
        // m4a muxes cleanly into the download mp4, so it wins over opus when both are there
        val audio = bestAudio(audios)
        val trackOptions = if (!multiDub) emptyList() else tracks.entries.mapIndexed { i, e ->
            val orig = isOriginal(e.value)
            val raw = e.value.firstOrNull { it.atName.isNotEmpty() }?.atName
                ?: Regex("lang=([^:]+)").find(xtags(e.value.first().url))?.groupValues?.get(1)
                ?: "Track ${i + 1}"
            StreamExtractor.AudioTrackOption(
                label = if (orig && !raw.contains("original", true)) "$raw (original)" else raw,
                url = bestAudio(e.value)!!.url,
                isOriginal = orig,
            )
        }.sortedByDescending { it.isOriginal }

        val dataSaver = SettingsPrefs.isDataSaverEnabled(ctx)
        val measuredBps = dev.sparkynox.sparkytube.net.NativeNet.bytesPerSecond()
        val isSlowNet = if (measuredBps > 0L) {
            measuredBps <= 350_000L
        } else {
            val cm = runCatching {
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            }.getOrNull()
            val caps = cm?.let { runCatching { it.getNetworkCapabilities(it.activeNetwork) }.getOrNull() }
            val downKbps = caps?.linkDownstreamBandwidthKbps ?: 0
            downKbps in 1..2800 || (
                caps != null &&
                    caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
                    SettingsPrefs.isLiteMotionEnabled(ctx)
                )
        }
        val wanted = StreamExtractor.preferredQualityTarget()
        // Always keep all extracted resolutions in the picker so users can manually pick 360p+ even with Data Saver on;
        // pickSmartQuality() still starts playback at the lowest quality when Data Saver is enabled.
        val cap = Int.MAX_VALUE

        // pick a lighter audio stream when slow so the first frame isn't starved by 160-256 kbps audio
        val chosenAudio = if (isSlowNet) {
            audios.filter { it.mime.contains("mp4") }.minByOrNull { it.bitrate } ?: audios.minByOrNull { it.bitrate }
        } else {
            audio
        }

        val byHeight = LinkedHashMap<Int, StreamExtractor.QualityOption>()
        val preferMuxedFirst = !live && duration < LONG_VIDEO_SECONDS && (isSlowNet || dataSaver || wanted <= 360)
        if (preferMuxedFirst) {
            all.filter { it.kind == "muxed" && it.h > 0 && it.h <= minOf(cap, 360) }
                .forEach { m -> byHeight.putIfAbsent(m.h, StreamExtractor.QualityOption("${m.h}p", m.url, m.h, null)) }
        }
        if (chosenAudio != null) {
            // h264 (mp4) first for universal hardware decode; lower bitrate on slow links so playback starts instantly
            val videoSort = if (isSlowNet) {
                compareByDescending<S> { it.mime.contains("mp4") }.thenBy { it.bitrate }
            } else {
                compareByDescending<S> { it.mime.contains("mp4") }.thenByDescending { it.bitrate }
            }
            all.filter { it.kind == "video" && it.h > 0 && it.h <= cap }
                .sortedWith(videoSort)
                .forEach { v -> byHeight.putIfAbsent(v.h, StreamExtractor.QualityOption("${v.h}p", v.url, v.h, chosenAudio.url)) }
        }
        // muxed ones fill any heights the adaptive list doesn't have
        all.filter { it.kind == "muxed" && it.h > 0 && it.h <= cap }
            .forEach { m -> byHeight.putIfAbsent(m.h, StreamExtractor.QualityOption("${m.h}p", m.url, m.h, null)) }
        if (byHeight.isEmpty()) return null

        val list = byHeight.values.sortedByDescending { it.resolutionValue }
        val def = StreamExtractor.pickSmartQuality(list, dataSaver) ?: list.last()

        val downloads = audios.sortedByDescending { it.bitrate }.mapNotNull { a ->
            val kbps = (a.bitrate / 1000).toInt()
            if (kbps <= 0) return@mapNotNull null
            val ext = if (a.mime.contains("webm")) "webm" else "m4a"
            StreamExtractor.DownloadAudioOption("$kbps kbps ($ext)", a.url, ext, kbps)
        }

        return StreamExtractor.ResolvedStream(
            url = def.url, title = title, isHls = false, durationSeconds = duration,
            availableQualities = list, isLive = live,
            defaultAudioUrl = def.audioUrl, defaultQualityLabel = def.label,
            downloadAudios = downloads,
            availableAudioTracks = trackOptions,
            partial = partial,
        )
    }

    /**
     * Fast pass: ANDROID only (the client that works for us), so playback can start in a second or two.
     * If it hands back less than the wanted quality, the caller starts upgrade() in the background.
     */
    fun resolveFast(
        ctx: Context,
        videoId: String,
        isCancelled: () -> Boolean = { false },
    ): StreamExtractor.ResolvedStream? {
        appContext = ctx.applicationContext
        if (isCancelled()) return null
        if (videoId in liveIds) {
            race(ctx, videoId, LIVE_CLIENT_LIST, requireHls = true, isCancelled = isCancelled)?.let { return it }
            if (isCancelled()) return null
            return resolve(ctx, videoId, "")
        }
        if (isRefused(videoId)) {
            return if (!isSignedInRefused(videoId) && !isSignedInTried(videoId) && !isCancelled()) {
                rescueSignedIn(ctx, videoId)?.let {
                    if (isCancelled()) return null
                    StreamProbe.verifyOrPromoteMuxed(it).stream
                }
            } else null
        }
        // Rank direct clients by per-network health (plus RemoteConfig order/disabled overrides).
        val baseOrder = if (remoteOrder.isNotEmpty()) remoteOrder else RACE_CLIENTS
        val rankedDirect = ClientHealth.rank(ctx, baseOrder, remoteDisabled)
        val fast = if (rankedDirect.isNotEmpty()) race(ctx, videoId, rankedDirect, isCancelled = isCancelled) else null
        if (fast != null) {
            if (!isCancelled()) PoTokenService.warm(ctx) // no wait, the token is for the upgrade of this or the next video
            val dataSaver = SettingsPrefs.isDataSaverEnabled(ctx)
            val best = fast.availableQualities.maxOfOrNull { it.resolutionValue } ?: 0
            val needMore = fastStreams.containsKey(videoId) &&
                (fast.availableQualities.size <= 1 || best < 360 || (!dataSaver && best < MAX_WANTED))
            return if (needMore) fast.copy(partial = true) else fast
        }
        if (isCancelled()) return null
        // Direct clients failed (common when YouTube demands login + PO token on a bot-flagged IP).
        // Signed-in users go straight to the account-bound PO token + TV/MWEB path instead of MWEB pot=0.
        if (!isSignedInRefused(videoId)) {
            if (isCancelled()) return null
            rescueSignedIn(ctx, videoId)?.let {
                if (isCancelled()) return null
                val checked = StreamProbe.verifyOrPromoteMuxed(it)
                if (checked.stream != null) return checked.stream
            }
            if (isSignedInTried(videoId)) return null
        }
        if (isCancelled()) return null
        // Anonymous user: try the remaining cascade, then health-ranked rescue clients (TV before MWEB).
        resolve(ctx, videoId, "")?.let {
            if (isCancelled()) return null
            if (it.isLive) { markLive(videoId); return it }
            val checked = StreamProbe.verifyOrPromoteMuxed(it)
            if (checked.stream != null) return checked.stream
        }
        if (isCancelled()) return null
        val rankedRescue = ClientHealth.rank(ctx, RESCUE_CLIENTS, remoteDisabled)
        return if (rankedRescue.isNotEmpty()) race(ctx, videoId, rankedRescue, isCancelled = isCancelled) else null
    }

    private val RACE_CLIENTS = listOf("ANDROID_APP", "ANDROID_VR")
    private val RESCUE_CLIENTS = listOf("TV_EMBEDDED", "TV_SAMSUNG", "TVHTML5_SIMPLY", "TVHTML5", "IOS", "WEB_CREATOR", "MWEB")
    private val racePool = java.util.concurrent.Executors.newCachedThreadPool()
    private val hedgeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * One thread per client (blocking, at most 4.5 s). Runs a 1-byte Range pre-flight probe on each
     * candidate before accepting it, records health metrics per network, and returns the first
     * playable stream immediately.
     */
    fun race(
        ctx: Context,
        videoId: String,
        clients: List<String>,
        requireHls: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): StreamExtractor.ResolvedStream? {
        if (isCancelled()) return null
        // the queue can't hold null, so every answer (also "nothing") travels as a pair with a list
        val done = java.util.concurrent.LinkedBlockingQueue<Pair<String, List<StreamExtractor.ResolvedStream>>>()
        clients.forEach { c ->
            racePool.execute {
                if (isCancelled()) {
                    done.put(c to emptyList())
                    return@execute
                }
                val t0 = System.currentTimeMillis()
                val r = try { resolve(ctx, videoId, c) } catch (_: Throwable) { null }
                val resolveMs = System.currentTimeMillis() - t0
                if (r == null) {
                    if (!isCancelled()) {
                        LogRecorder.d(TAG, "race $c returned null in $resolveMs ms ($videoId): ${lastErrorMessage ?: "empty"}")
                    }
                    done.put(c to emptyList())
                    return@execute
                }
                if (isCancelled()) {
                    done.put(c to emptyList())
                    return@execute
                }
                if (requireHls || r.isHls || r.isLive) {
                    ClientHealth.recordOk(ctx, c, resolveMs)
                    done.put(c to listOf(r))
                    return@execute
                }
                val p0 = System.currentTimeMillis()
                val check = StreamProbe.verifyOrPromoteMuxed(r, c)
                val probeMs = System.currentTimeMillis() - p0
                if (check.stream != null) {
                    ClientHealth.recordOk(ctx, c, resolveMs + probeMs)
                    if (probeMs > 400) LogRecorder.d(TAG, "probe ok for $c in $probeMs ms ($videoId)")
                    done.put(c to listOf(check.stream))
                } else {
                    val badClient = check.refusedClient ?: c
                    ClientHealth.recordRefused(ctx, badClient, check.refusedCode)
                    LogRecorder.i(TAG, "probe rejected $badClient (HTTP ${check.refusedCode}) in $probeMs ms for $videoId, trying next client")
                    done.put(c to emptyList())
                }
            }
        }
        val deadline = System.currentTimeMillis() + 4_500
        var left = clients.size
        var nonHls: StreamExtractor.ResolvedStream? = null
        while (left > 0 && !isCancelled()) {
            val wait = minOf(deadline - System.currentTimeMillis(), 250L)
            if (wait <= 0) break
            val item = done.poll(wait, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            val (_, r) = item
            left--
            if (r.isEmpty()) continue
            if (!requireHls || r[0].isHls) return r[0]
            if (nonHls == null) nonHls = r[0]
        }
        return if (isCancelled()) null else nonHls
    }

    // last try for a logged in user: the signed in clients with a fresh PO token, the same path age-restricted videos use
    private fun rescueSignedIn(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        if (isSignedInTried(videoId) || inFlight.containsKey("$videoId|AGE")) return null
        val cookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull().orEmpty()
        if (cookie.isEmpty()) return null
        LogRecorder.i(TAG, "rescue: signed in clients with PO token for $videoId")
        return resolve(ctx, videoId, "AGE")
    }

    private const val MAX_WANTED = 1080

    // from this length on playback starts from the adaptive streams (see resolveWithFallback)
    private const val LONG_VIDEO_SECONDS = 15 * 60L

    /** Blocking, run off the main thread. Other clients in parallel, merged with the fast pass. Null = nothing better. */
    fun upgrade(ctx: Context, videoId: String, first: StreamExtractor.ResolvedStream): StreamExtractor.ResolvedStream? {
        val base = fastStreams.remove(videoId) ?: return null
        if (isRefused(videoId)) return null
        val vd = visitorFor(ctx)
        val cookie = runCatching { CookieManager.getInstance().getCookie("https://www.youtube.com") }.getOrNull().orEmpty()
        val country = Locale.getDefault().country.ifBlank { "US" }
        val t0 = System.currentTimeMillis()
        val upgradeList = ClientHealth.rank(ctx, UPGRADE_CLIENTS, remoteDisabled)
        val jobs = upgradeList.map { c ->
            upgradePool.submit<List<S>> {
                try {
                    val raw = LazyLuno.resolveJson(videoId, cookie, "en", country, c, vd) ?: return@submit emptyList()
                    val o = JSONObject(raw)
                    if (o.optBoolean("ok")) readStreams(o).also {
                        LogRecorder.i(TAG, "upgrade $c: ${it.size} streams, tallest ${it.maxOfOrNull { s -> s.h } ?: 0}p")
                    } else {
                        LogRecorder.i(TAG, "upgrade $c: ${o.optString("error").take(120)}")
                        emptyList()
                    }
                } catch (e: Throwable) {
                    emptyList()
                }
            }
        }
        val merged = ArrayList<S>(base)
        for (j in jobs) {
            val remaining = 15_000 - (System.currentTimeMillis() - t0)
            val got = try { j.get(maxOf(remaining, 500), java.util.concurrent.TimeUnit.MILLISECONDS) } catch (e: Exception) { emptyList() }
            merged += got
        }
        var result = build(ctx, first.title, first.durationSeconds, first.isLive, "", merged) ?: return null

        // still nothing taller? try again with a PO token if one is ready (never waits for it)
        if ((result.availableQualities.maxOfOrNull { it.resolutionValue } ?: 0) <=
            (first.availableQualities.maxOfOrNull { it.resolutionValue } ?: 0)
        ) {
            val tok = PoTokenService.ready()
            if (tok == null) {
                PoTokenService.warm(ctx)
                LogRecorder.i(TAG, "no PO token yet, started getting one")
            } else {
                val (vd, pot) = tok
                for (c in listOf("ANDROID_APP")) {
                    try {
                        val raw = LazyLuno.resolveJson(videoId, cookie, "en", country, c, vd) ?: continue
                        val o = JSONObject(raw)
                        if (!o.optBoolean("ok")) {
                            LogRecorder.i(TAG, "pot $c: ${o.optString("error").take(120)}")
                            continue
                        }
                        val got = readStreams(o, pot)
                        LogRecorder.i(TAG, "pot $c: ${got.size} streams, tallest ${got.maxOfOrNull { it.h } ?: 0}p")
                        merged += got
                    } catch (e: Throwable) {
                        LogRecorder.w(TAG, "pot $c failed: ${e.message}")
                    }
                }
                result = build(ctx, first.title, first.durationSeconds, first.isLive, "", merged) ?: return null
            }
        }
        val before = first.availableQualities.map { it.resolutionValue }.toSet()
        val after = result.availableQualities.map { it.resolutionValue }.toSet()
        LogRecorder.i(TAG, "upgrade done in ${System.currentTimeMillis() - t0} ms: ${before.sorted()} -> ${after.sorted()}")
        if (after.size <= before.size && after.maxOrNull() == before.maxOrNull()) return null
        return result.copy(description = first.description)
    }

    /**
     * Hedged hybrid fallback: starts LazyLuno (ClientHealth-ranked + Range 0-0 probed) at t=0.
     * If LazyLuno fails early OR hasn't returned a verified stream within 1.8s, launches NewPipe
     * in parallel and returns whichever succeeds first. Falls back to LazyAria if both fail.
     */
    suspend fun resolveWithFallback(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        appContext = ctx.applicationContext
        StreamExtractor.cached(videoId)?.let { return it }
        val hooks = dev.sparkynox.sparkytube.plugins.api.PluginHooks
        val t0 = android.os.SystemClock.elapsedRealtime()
        val useLuno = hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_LAZYLUNO)
        val usePipe = hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_NEWPIPE)
        val useAria = hooks.isBuiltInEnabled(dev.sparkynox.sparkytube.plugins.api.PluginHooks.EXTRACTOR_LAZYARIA)

        if (useLuno) {
            val winner = CompletableDeferred<Pair<String, StreamExtractor.ResolvedStream>?>()
            val pending = java.util.concurrent.atomic.AtomicInteger(if (usePipe) 2 else 1)
            val pipeStarted = java.util.concurrent.atomic.AtomicBoolean(false)
            val hedgeCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val pipeJob = java.util.concurrent.atomic.AtomicReference<Job?>(null)

            fun finishOne(tag: String, res: StreamExtractor.ResolvedStream?) {
                if (res != null) {
                    winner.complete(tag to res)
                } else if (pending.decrementAndGet() == 0) {
                    winner.complete(null)
                }
            }

            fun startNewPipe() {
                if (!usePipe || hedgeCancelled.get() || !pipeStarted.compareAndSet(false, true)) return
                pipeJob.set(
                    hedgeScope.launch {
                        val np = try {
                            StreamExtractor.resolvePlayableUrl(videoId)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        if (hedgeCancelled.get()) {
                            finishOne("NewPipe", null)
                            return@launch
                        }
                        val verifiedNp = if (np == null || np.isHls || np.isLive) {
                            np
                        } else {
                            val riskyClient = listOfNotNull(
                                ClientHealth.clientFromUrl(np.url),
                                ClientHealth.clientFromUrl(np.defaultAudioUrl),
                            ).firstOrNull { isClientDisabled(it) || ClientHealth.isCoolingDown(ctx.applicationContext, it) }
                            val check = StreamProbe.verifyOrPromoteMuxed(
                                np,
                                clientHint = riskyClient,
                                requireOk = riskyClient != null,
                            )
                            if (check.stream == null) {
                                StreamExtractor.invalidate(videoId)
                                if (check.refusedCode > 0) {
                                    check.refusedClient?.let { ClientHealth.recordRefused(ctx.applicationContext, it, check.refusedCode) }
                                    LogRecorder.i("Resolve", "probe rejected NewPipe stream (${check.refusedClient ?: "unknown"} HTTP ${check.refusedCode}) for $videoId")
                                } else {
                                    LogRecorder.i("Resolve", "probe rejected unverified NewPipe stream (${check.refusedClient ?: riskyClient ?: "unknown"} cooled-down/disabled) for $videoId")
                                }
                            }
                            check.stream
                        }
                        finishOne("NewPipe", verifiedNp)
                    }
                )
            }

            val lunoJob = hedgeScope.launch {
                val own = try {
                    resolveFast(ctx.applicationContext, videoId) { hedgeCancelled.get() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (own != null && !hedgeCancelled.get()) {
                    finishOne("LazyLuno", own)
                } else {
                    startNewPipe()
                    finishOne("LazyLuno", null)
                }
            }

            val fastWin = withTimeoutOrNull(HEDGE_DELAY_MS) { winner.await() }
            val picked = fastWin ?: run {
                if (usePipe) {
                    LogRecorder.i("Resolve", "LazyLuno >${HEDGE_DELAY_MS}ms, hedging NewPipe in parallel ($videoId)")
                    startNewPipe()
                }
                winner.await()
            }
            // Cooperatively stop whichever side lost so it stops wasting CPU, bandwidth and BotGuard mints.
            hedgeCancelled.set(true)
            pipeJob.get()?.cancel()
            lunoJob.cancel()

            if (picked != null) {
                val (src, stream) = picked
                val ms = android.os.SystemClock.elapsedRealtime() - t0
                if (src != "LazyLuno") {
                    LogRecorder.i("Resolve", "$src won hedged race in $ms ms ($videoId)")
                }
                StreamExtractor.cacheResolved(videoId, stream)
                dev.sparkynox.sparkytube.net.NetCache.warm(stream.defaultAudioUrl)
                return stream
            }
        } else if (usePipe) {
            val pipe = StreamExtractor.resolvePlayableUrl(videoId)
            if (pipe != null) return pipe
        }

        val ms = android.os.SystemClock.elapsedRealtime() - t0
        if (useAria) {
            val aria = LazyAria.fallback(videoId)
            if (aria != null) {
                LogRecorder.i("Resolve", "LazyLuno + NewPipe failed after $ms ms, LazyAria fallback ok ($videoId)")
                StreamExtractor.cacheResolved(videoId, aria)
                return aria
            }
        }
        return null
    }
}
