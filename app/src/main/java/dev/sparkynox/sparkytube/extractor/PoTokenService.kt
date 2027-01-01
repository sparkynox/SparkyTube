package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// keeps one GVS PO token + the visitorData it is bound to, for LazyLuno.
// warm() runs the BotGuard attestation in the background, ready() is a cheap check that never waits.
// googlevideo wants the token as &pot=... on the stream urls, and the player request has to carry the same visitorData
object PoTokenService {

    private const val TAG = "PoToken"
    private const val PREFS_NAME = "sparky_potoken"
    private const val MIN_TOKEN_TTL_MS = 20 * 60 * 1000L
    private const val MAX_TOKEN_TTL_MS = 6 * 60 * 60 * 1000L
    private const val TOKEN_EXPIRY_MARGIN_MS = 10 * 60 * 1000L
    private const val PREF_GVS_TOK = "gvs_tok"
    private const val PREF_GVS_VD = "gvs_vd"
    private const val PREF_GVS_UNTIL = "gvs_until"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warming = AtomicBoolean(false)
    private var provider: BotGuardTokenProvider? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var hydrated = false

    @Synchronized
    private fun provider(ctx: Context) = provider ?: BotGuardTokenProvider(ctx).also { provider = it }

    @Volatile private var visitorData: String? = null
    @Volatile private var token: String? = null
    @Volatile private var until = 0L

    private val http = dev.sparkynox.sparkytube.net.SharedHttp.builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /** Restores a still-valid persisted GVS token + visitorData from private prefs without launching WebView. */
    fun hydrate(context: Context) {
        val ctx = context.applicationContext
        appCtx = ctx
        if (hydrated) return
        synchronized(this) {
            if (hydrated) return
            hydrated = true
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedTok = prefs.getString(PREF_GVS_TOK, null)
            val savedVd = prefs.getString(PREF_GVS_VD, null)
            val savedUntil = prefs.getLong(PREF_GVS_UNTIL, 0L)
            val curVd = prefs.getString("visitor", null)
            val now = System.currentTimeMillis()
            if (!savedTok.isNullOrEmpty() && !savedVd.isNullOrEmpty() &&
                (curVd.isNullOrEmpty() || savedVd == curVd) &&
                now < savedUntil
            ) {
                visitorData = savedVd
                token = savedTok
                until = savedUntil
                val remMin = ((savedUntil - now) / 60_000L).coerceAtLeast(1L)
                LogRecorder.i(TAG, "GVS token restored from cache (~${remMin}m left, skipped WebView)")
            } else if (savedUntil > 0L && now >= savedUntil) {
                prefs.edit().remove(PREF_GVS_TOK).remove(PREF_GVS_VD).remove(PREF_GVS_UNTIL).apply()
            }
        }
    }

    /** visitorData to put in the player request + the token for the stream urls, or null if not ready yet. */
    fun ready(): Pair<String, String>? {
        val v = visitorData
        val t = token
        return if (v != null && t != null && System.currentTimeMillis() < until) v to t else null
    }

    /** Releases any idle BotGuard WebView immediately on memory pressure. */
    fun trimIdle() {
        provider?.trimIdle()
    }

    /** Clears cached PO tokens (memory + persisted prefs) and invalidates any active attestation. */
    fun clearCache(context: Context? = null, clearVisitor: Boolean = false) {
        val ctx = context?.applicationContext ?: appCtx
        visitorData = null
        token = null
        until = 0L
        hydrated = false
        videoTokenCache.clear()
        if (ctx != null) {
            val ed = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_GVS_TOK)
                .remove(PREF_GVS_VD)
                .remove(PREF_GVS_UNTIL)
            if (clearVisitor) {
                ed.remove("visitor").remove("visitor_at")
            }
            ed.apply()
        }
        val p = provider
        if (p != null) {
            scope.launch { runCatching { p.invalidateAttestation() } }
        }
    }

    /** Starts the attestation if there is no valid cached or persisted token. Returns right away. */
    fun warm(context: Context) {
        val ctx = context.applicationContext
        hydrate(ctx)
        if (ready() != null || !warming.compareAndSet(false, true)) return
        scope.launch {
            val t0 = System.currentTimeMillis()
            try {
                val p = provider(ctx)
                val vd = visitorData ?: loadVisitorData(ctx) ?: run {
                    LogRecorder.w(TAG, "no visitorData, can't make a token")
                    return@launch
                }
                val r = p.getPoToken("jNQXAC9IVRw", vd, null)
                val tok = r?.streamingDataToken
                if (tok.isNullOrEmpty()) {
                    LogRecorder.w(TAG, "attestation gave no token")
                    return@launch
                }
                val now = System.currentTimeMillis()
                val remainingFromProvider = if (p.lastValidUntil > now) p.lastValidUntil - now else 0L
                val ttlMs = when {
                    remainingFromProvider > 0L -> remainingFromProvider.coerceAtMost(MAX_TOKEN_TTL_MS)
                    p.lastTtlSec > 0L -> (p.lastTtlSec * 1000L - TOKEN_EXPIRY_MARGIN_MS)
                        .coerceIn(5 * 60 * 1000L, MAX_TOKEN_TTL_MS)
                    else -> MIN_TOKEN_TTL_MS
                }
                val expiry = now + ttlMs
                visitorData = vd
                token = tok
                until = expiry
                hydrated = true
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_GVS_TOK, tok)
                    .putString(PREF_GVS_VD, vd)
                    .putLong(PREF_GVS_UNTIL, expiry)
                    .apply()
                LogRecorder.i(TAG, "GVS token ready in ${now - t0} ms (cached ~${ttlMs / 60_000L}m)")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                LogRecorder.w(TAG, "warm failed: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                warming.set(false)
            }
        }
    }

    private val videoTokenCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Triple<String, String, String>>>()
    private val videoTokenInFlight = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.FutureTask<Triple<String, String, String>?>>()
    private const val VIDEO_TOKEN_TTL_MS = 5 * 60_000L

    /**
     * Blocking (call from a background thread, waits up to 7 s): visitorData + player token + GVS token for one video.
     * Results are cached for 5 minutes and concurrent calls for the same video+binding share one mint.
     */
    // gvsBinding: what the streaming token is tied to. Signed-in requests are tied to the account's id, anonymous ones to visitorData
    fun forVideo(context: Context, videoId: String, gvsBinding: String? = null): Triple<String, String, String>? {
        val ctx = context.applicationContext
        appCtx = ctx
        val key = "$videoId|${gvsBinding.orEmpty()}"
        val now = System.currentTimeMillis()
        videoTokenCache[key]?.let { (untilMs, triple) ->
            if (now < untilMs) return triple
            videoTokenCache.remove(key)
        }
        val mine = java.util.concurrent.FutureTask {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(10_000) {
                    val p = provider(ctx)
                    val vd = visitorData ?: loadVisitorData(ctx) ?: return@withTimeoutOrNull null
                    p.mintPair(videoId, vd, gvsBinding ?: vd)?.let { (player, gvs) -> Triple(vd, player, gvs) }
                }
            }?.also { triple ->
                if (videoTokenCache.size > 30) videoTokenCache.clear()
                videoTokenCache[key] = (System.currentTimeMillis() + VIDEO_TOKEN_TTL_MS) to triple
            }
        }
        val running = videoTokenInFlight.putIfAbsent(key, mine)
        if (running == null) {
            try { mine.run() } finally { videoTokenInFlight.remove(key, mine) }
        }
        return try { (running ?: mine).get() } catch (_: Exception) { null }
    }

    enum class EngineMode(val label: String) {
        WEBVIEW("WebView (default)"),
        AUTO("Auto (Reina -> WebView)"),
        REINA("Reina Engine v1.0.0 (QuickJS)"),
    }

    private const val PREF_ENGINE_MODE = "engine_mode"

    fun getEngineMode(context: Context): EngineMode {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_ENGINE_MODE, EngineMode.WEBVIEW.name)
        return runCatching { EngineMode.valueOf(raw ?: EngineMode.WEBVIEW.name) }.getOrDefault(EngineMode.WEBVIEW)
    }

    fun setEngineMode(context: Context, mode: EngineMode) {
        val ctx = context.applicationContext
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_ENGINE_MODE, mode.name)
            .apply()
        clearCache(ctx, clearVisitor = false)
        LogRecorder.i(TAG, "PO token engine switched to ${mode.label}")
    }

    /** Runs the lightweight sandbox self-test on Reina Core v1.0.0 / Reina Engine v1.0.0. */
    suspend fun runReinaSelfTest(): String = ReinaEngine.selfTest()

    /**
     * Settings "Test active PO token engine": one clean attestation + mint with the chosen engine.
     * The details (heap MB, shim misses, errors) are in the app log under PoToken / ReinaEngine.
     */
    suspend fun diagnose(context: Context, forceMode: EngineMode? = null): String {
        val ctx = context.applicationContext
        val mode = forceMode ?: getEngineMode(ctx)
        val t0 = System.currentTimeMillis()
        return try {
            val vd = visitorData ?: loadVisitorData(ctx) ?: return "No visitorData, check the connection"
            val p = BotGuardTokenProvider(ctx)
            try {
                val pair = p.mintPair("jNQXAC9IVRw", vd, vd, forceMode = mode)
                val ms = System.currentTimeMillis() - t0
                val stats = p.lastStats.takeIf { it.isNotBlank() }?.let { " | $it" } ?: ""
                if (pair == null) "Failed (${p.engineUsed})$stats — check Logs"
                else "OK with ${p.engineUsed} in $ms ms (len ${pair.second.length}, ttl ${p.lastTtlSec}s)$stats"
            } finally {
                p.close()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            LogRecorder.w(TAG, "diagnose failed: ${e.javaClass.simpleName} ${e.message}")
            "Failed: ${e.message?.take(120)}"
        }
    }

    /** Blocking: visitorData from the memory / prefs, else one request. ANDROID_VR and VISIONOS refuse a request without it. */
    fun visitorDataBlocking(context: Context): String? = visitorData ?: loadVisitorData(context.applicationContext)

    private const val VISITOR_TTL_MS = 6 * 60 * 60 * 1000L

    private fun loadVisitorData(ctx: Context): String? {
        val prefs = ctx.getSharedPreferences("sparky_potoken", Context.MODE_PRIVATE)
        val cached = prefs.getString("visitor", null)
        val cachedAt = prefs.getLong("visitor_at", 0L)
        if (!cached.isNullOrEmpty() && cachedAt > 0L && System.currentTimeMillis() - cachedAt < VISITOR_TTL_MS) {
            return cached
        }
        return try {
            val body = """{"context":{"client":{"clientName":"WEB","clientVersion":"2.20260805.01.00","hl":"en","gl":"US"}}}"""
            val req = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    LogRecorder.w(TAG, "visitor_id HTTP ${r.code}")
                    return cached
                }
                val vd = JSONObject(r.body?.string().orEmpty()).optJSONObject("responseContext")?.optString("visitorData")
                if (vd.isNullOrEmpty()) cached else vd.also {
                    prefs.edit()
                        .putString("visitor", it)
                        .putLong("visitor_at", System.currentTimeMillis())
                        .apply()
                }
            }
        } catch (e: Exception) {
            LogRecorder.w(TAG, "visitor_id failed: ${e.javaClass.simpleName} ${e.message}")
            cached
        }
    }
}
