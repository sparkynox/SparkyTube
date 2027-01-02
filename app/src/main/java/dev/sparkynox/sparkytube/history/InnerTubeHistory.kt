package dev.sparkynox.sparkytube.history

import android.content.Context
import android.os.SystemClock
import androidx.media3.session.MediaController
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

// Saves what plays natively into the YouTube history through the same stats pings the web player sends,
// no hidden WebView involved. The /player response carries two urls: videostatsPlaybackUrl (this adds the
// video to the history) and videostatsWatchtimeUrl (keeps the "watched so far" bar up to date).
// Needs a signed in session, a video that was really played for a couple of seconds.
class InnerTubeHistory(
    private val controller: () -> MediaController?,
    private val videoId: () -> String?,
    private val resolving: () -> Boolean,
    private val enabled: () -> Boolean,
    private val context: (() -> Context)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var seenId: String? = null
    private var playedMs = 0L
    private var lastTick = 0L
    private var lastPosSec = 0L
    private var lastSentSec = 0L
    private var lastWatchtimeAt = 0L
    @Volatile private var retryAt = 0L
    @Volatile private var fetchAttempts = 0

    @Volatile private var tracking: Api.Tracking? = null
    @Volatile private var started = false
    @Volatile private var fetching = false

    // called from the host's playback tick
    fun tick() {
        val c = controller() ?: return
        val id = videoId() ?: return
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            seenId = null
            tracking = null
            started = false
            fetching = false
            return
        }
        if (resolving() || !enabled() || !Session.loggedIn) return
        val now = SystemClock.elapsedRealtime()
        if (seenId != id) {
            finish()
            dev.sparkynox.sparkytube.history.WebViewHistoryFallback.cancel()
            seenId = id
            playedMs = 0; lastTick = now; lastPosSec = 0; lastSentSec = 0; lastWatchtimeAt = now; retryAt = 0
            fetchAttempts = 0
            tracking = null; started = false; fetching = false
            return
        }
        if (c.isPlaying) playedMs += (now - lastTick).coerceAtMost(2000)
        lastTick = now
        lastPosSec = (c.currentPosition / 1000).coerceAtLeast(0)

        // If LazyLuno already returned signed-in playbackTracking URLs for this video, use them immediately (0 extra HTTP calls).
        if (!started && !fetching && playedMs >= 2_000) {
            val seeded = takeSeeded(id)
            if (seeded != null) {
                fetching = true
                scope.launch {
                    val ok = Api.playback(seeded)
                    LogRecorder.i("History", "InnerTube: seeded playback ping for $id (${seeded.clientName}) ok=$ok")
                    if (seenId == id && ok) {
                        tracking = seeded
                        started = true
                    } else if (seenId == id) {
                        retryAt = SystemClock.elapsedRealtime() + 15_000L
                    }
                    fetching = false
                }
                return
            }
        }

        if (!started && !fetching && fetchAttempts < 3 && playedMs >= 2_000 && now >= retryAt) {
            fetching = true
            val attempt = ++fetchAttempts
            val ctx = context?.invoke()?.applicationContext
            scope.launch {
                val t = takeSeeded(id) ?: Api.fetch(id, ctx)
                if (t == null) {
                    val backoffMs = when (attempt) { 1 -> 15_000L; 2 -> 45_000L; else -> 120_000L }
                    if (attempt < 3) {
                        LogRecorder.w("History", "InnerTube: no tracking urls for $id (try $attempt/3), retrying in ${backoffMs / 1000}s")
                    } else {
                        LogRecorder.w("History", "InnerTube: no tracking urls for $id after 3 tries, falling back to WebView history")
                        if (ctx != null && seenId == id && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
                            WebViewHistoryFallback.record(ctx, id)
                        }
                    }
                    retryAt = SystemClock.elapsedRealtime() + backoffMs
                } else if (seenId == id) {
                    tracking = t
                    val ok = Api.playback(t)
                    LogRecorder.i("History", "InnerTube: playback ping for $id (${t.clientName}) ok=$ok")
                    if (ok) started = true else retryAt = SystemClock.elapsedRealtime() + 20_000L
                }
                fetching = false
            }
        }
        val watchtimeIntervalMs = if (lastSentSec == 0L) 3_000L else 30_000L
        if (started && c.isPlaying && now - lastWatchtimeAt >= watchtimeIntervalMs) {
            lastWatchtimeAt = now
            sendWatchtime(final = false)
        }
    }

    // video closed or switched: one last watch time update with the final position
    fun stop() {
        finish()
        seenId = null
        started = false
        tracking = null
    }

    private fun finish() {
        if (started && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) sendWatchtime(final = true)
    }

    private fun sendWatchtime(final: Boolean) {
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
        val t = tracking ?: return
        val st = lastSentSec
        val et = lastPosSec.coerceAtLeast(st)
        lastSentSec = et
        scope.launch { Api.watchtime(t, st, et, final) }
    }

    object Api {
        data class ClientSpec(
            val name: String,
            val id: String,
            val version: String,
            val ua: String,
            val apiKey: String?,
            val extraClientFields: Map<String, Any> = emptyMap(),
            val embedUrl: String? = null,
            val clientScreen: String? = null,
            val usePoToken: Boolean = false,
        )
        class Tracking(
            val playbackUrl: String,
            val watchtimeUrl: String?,
            val cpn: String,
            val lengthSec: Long,
            val clientName: String = "TVHTML5",
            val ua: String? = null,
            val clientVersion: String? = null,
        )

        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
        fun newCpn() = (1..16).map { ALPHABET.random() }.joinToString("")

        private val TVHTML5 = ClientSpec(
            name = "TVHTML5",
            id = "7",
            version = "7.20260707.07.00",
            ua = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/25.lts.30.1034943-gold (unlike Gecko), Unknown_TV_Unknown_0/Unknown (Unknown, Unknown)",
            apiKey = null,
            extraClientFields = mapOf("platform" to "TV"),
            usePoToken = true,
        )
        private val MWEB = ClientSpec(
            name = "MWEB",
            id = "2",
            version = "2.20260708.05.00",
            ua = "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36",
            apiKey = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            extraClientFields = mapOf("platform" to "MOBILE"),
            usePoToken = true,
        )
        private val WEB = ClientSpec(
            name = "WEB",
            id = "1",
            version = "2.20260805.01.00",
            ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            apiKey = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            extraClientFields = mapOf("platform" to "DESKTOP"),
            usePoToken = true,
        )
        private val WEB_EMBEDDED = ClientSpec(
            name = "WEB_EMBEDDED_PLAYER",
            id = "56",
            version = "1.20260708.01.00",
            ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36",
            apiKey = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8",
            extraClientFields = mapOf("platform" to "DESKTOP"),
            embedUrl = "https://www.google.com",
            clientScreen = "EMBED",
            usePoToken = true,
        )
        // ANDROID/IOS reject browser Cookie/SAPISIDHASH auth with HTTP 400; TV_SIMPLY_EMBEDDED returns 403.
        private val ALL_CLIENTS = listOf(TVHTML5, MWEB, WEB, WEB_EMBEDDED)

        @Volatile private var preferredClient: ClientSpec = TVHTML5

        /** Blocking. Null when no client returned tracking urls (logged out, blocked, or unplayable video). */
        fun fetch(videoId: String, ctx: Context? = null, isShort: Boolean = false): Tracking? {
            if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return null
            val candidates = if (isShort) {
                // Shorts work far more reliably on MWEB/WEB than TVHTML5 (which often returns UNPLAYABLE).
                listOf(MWEB, WEB, TVHTML5, WEB_EMBEDDED)
            } else {
                val first = preferredClient
                listOf(first) + ALL_CLIENTS.filterNot { it.name == first.name }
            }
            // Signed-in requests require the account-bound player PO token (NOT the anonymous visitor GVS token).
            val accountId = Session.dataSyncId?.substringBefore("||")?.takeIf { it.isNotBlank() }
            val playerPot = if (ctx != null && Session.loggedIn) {
                try {
                    dev.sparkynox.sparkytube.extractor.PoTokenService.forVideo(ctx, videoId, accountId)?.second
                } catch (_: Throwable) {
                    null
                }
            } else null

            for (cs in candidates) {
                if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return null
                try {
                    val body = JSONObject()
                        .put("videoId", videoId)
                        .put("contentCheckOk", true)
                        .put("racyCheckOk", true)
                        .put(
                            "playbackContext",
                            JSONObject().put(
                                "contentPlaybackContext",
                                JSONObject().put("html5Preference", "HTML5_PREF_WANTS"),
                            ),
                        )
                    val pot = if (cs.usePoToken) playerPot else null
                    val root = InnerTubeClient.postCustom(
                        path = "player",
                        body = body,
                        clientName = cs.name,
                        clientNameId = cs.id,
                        clientVersion = cs.version,
                        userAgent = cs.ua,
                        apiKey = cs.apiKey,
                        extraClientFields = cs.extraClientFields,
                        embedUrl = cs.embedUrl,
                        clientScreen = cs.clientScreen,
                        poToken = pot,
                    )
                    val pt = root.optJSONObject("playbackTracking")
                    val pb = pt?.optJSONObject("videostatsPlaybackUrl")?.optString("baseUrl")?.takeIf { it.isNotBlank() }
                    if (pb == null) {
                        val ps = root.optJSONObject("playabilityStatus")
                        val status = ps?.optString("status").orEmpty()
                        val reason = ps?.optString("reason").orEmpty().take(80)
                        val detail = if (reason.isNotBlank()) "$status: $reason" else status
                        LogRecorder.d("History", "${cs.name} player response had no playbackTracking ($detail)")
                        continue
                    }
                    if (!isShort) preferredClient = cs
                    val wt = pt?.optJSONObject("videostatsWatchtimeUrl")?.optString("baseUrl")?.takeIf { it.isNotBlank() }
                    val len = root.optJSONObject("videoDetails")?.optString("lengthSeconds")?.toLongOrNull() ?: 0L
                    return Tracking(pb, wt, newCpn(), len, cs.name, cs.ua, cs.version)
                } catch (e: Exception) {
                    LogRecorder.w("History", "${cs.name} player request failed: ${e.message}")
                }
            }
            return null
        }

        private fun join(base: String, params: String) = base + (if (base.contains('?')) "&" else "?") + params

        private fun countryCode(): String = java.util.Locale.getDefault().country.ifBlank { "US" }

        fun playback(t: Tracking, el: String = "detailpage"): Boolean {
            if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return false
            val extra = buildString {
                append("ver=2&ns=yt&el=$el&cpn=${t.cpn}&cmt=0&lact=1000&cr=${countryCode()}&c=${t.clientName}&hl=en")
                if (!t.clientVersion.isNullOrBlank()) append("&cver=${t.clientVersion}")
            }
            val code = InnerTubeClient.rawGet(join(t.playbackUrl, extra), t.ua)
            LogRecorder.d("History", "InnerTube playback (${t.clientName}, $el) -> $code")
            return code in 200..299
        }

        fun watchtime(t: Tracking, st: Long, et: Long, final: Boolean, el: String = "detailpage"): Boolean {
            if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return false
            val base = t.watchtimeUrl ?: return false
            val safeEt = et.coerceAtLeast(st)
            val p = StringBuilder(
                "ver=2&ns=yt&el=$el&cpn=${t.cpn}&cmt=$safeEt&st=$st&et=$safeEt" +
                    "&lact=1000&cr=${countryCode()}&state=${if (final) "paused" else "playing"}&hl=en&c=${t.clientName}"
            )
            if (!t.clientVersion.isNullOrBlank()) p.append("&cver=${t.clientVersion}")
            if (t.lengthSec > 0) p.append("&len=${t.lengthSec}")
            if (final) p.append("&final=1")
            val code = InnerTubeClient.rawGet(join(base, p.toString()), t.ua)
            LogRecorder.d("History", "InnerTube watchtime ($el) $st-$safeEt final=$final -> $code")
            return code in 200..299
        }

        internal fun clientSpecFor(clientName: String): ClientSpec? =
            ALL_CLIENTS.firstOrNull { it.name == clientName }
    }

    companion object {
        private val seededTracking = java.util.concurrent.ConcurrentHashMap<String, Api.Tracking>()
        private val shortsDone = LinkedHashSet<String>()
        private val shortsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** Called by LazyLunoResolver or ShortsApi when an authenticated web/TV response included playbackTracking URLs. */
        fun seedTracking(videoId: String, playbackUrl: String, watchtimeUrl: String?, lengthSec: Long, clientName: String) {
            if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
            if (videoId.isBlank() || playbackUrl.isBlank()) return
            val spec = Api.clientSpecFor(clientName)
            if (seededTracking.size > 16) seededTracking.clear()
            seededTracking[videoId] = Api.Tracking(
                playbackUrl = playbackUrl,
                watchtimeUrl = watchtimeUrl,
                cpn = Api.newCpn(),
                lengthSec = lengthSec,
                clientName = clientName,
                ua = spec?.ua,
                clientVersion = spec?.version,
            )
        }

        fun clearSeeded() {
            seededTracking.clear()
        }

        private fun takeSeeded(videoId: String): Api.Tracking? = seededTracking.remove(videoId)

        /**
         * A Short that stayed on screen for a moment: send BOTH playback AND watchtime pings with el=shortspage
         * so YouTube records it in History and stops repeating the same Short. Falls back to light WebView only
         * if all InnerTube clients fail.
         */
        fun markShort(ctx: Context, videoId: String, watchedSec: Int = 4) {
            if (!SettingsPrefs.isInnerTubeHistoryEnabled(ctx) || !Session.loggedIn || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
            synchronized(shortsDone) {
                if (videoId in shortsDone) return
            }
            if (!shortsInFlight.add(videoId)) return
            val app = ctx.applicationContext
            ioScope.launch {
                try {
                    if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@launch
                    val t = takeSeeded(videoId) ?: Api.fetch(videoId, app, isShort = true)
                    if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return@launch
                    if (t == null) {
                        LogRecorder.w("History", "InnerTube: short $videoId had no tracking urls, using light WebView fallback")
                        WebViewHistoryFallback.record(app, videoId, isShort = true)
                        return@launch
                    }
                    val pbOk = Api.playback(t, el = "shortspage")
                    val wtOk = if (pbOk) {
                        val end = if (t.lengthSec > 0L) minOf(watchedSec.toLong().coerceAtLeast(3L), t.lengthSec) else watchedSec.toLong().coerceAtLeast(3L)
                        Api.watchtime(t, 0L, end, final = true, el = "shortspage")
                    } else false
                    if (pbOk) {
                        synchronized(shortsDone) {
                            shortsDone.add(videoId)
                            if (shortsDone.size > 400) shortsDone.remove(shortsDone.first())
                        }
                    }
                    LogRecorder.i("History", "InnerTube: short $videoId marked watched pbOk=$pbOk wtOk=$wtOk")
                } finally {
                    shortsInFlight.remove(videoId)
                }
            }
        }
    }
}
