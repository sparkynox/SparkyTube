package dev.sparkynox.sparkytube.homefeed

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Community-maintained AI slop YouTube channel blocklist powered by AiSList
 * (https://github.com/Override92/AiSList · https://aisloplist.com · CC BY-NC 4.0).
 *
 * Syncs the high-confidence channel-ID list (UC...) into filesDir once every 24h
 * and checks channelIds in O(1) memory while filtering Home, Trending, Shorts,
 * Up Next, Mix, and Channel feeds.
 */
object AiSlopBlocklist {
    private const val TAG = "AiSlopList"
    private const val PREFS = "sparky_ai_blocklist"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_UPDATED_AT = "updated_at_ms"
    private const val KEY_COUNT = "count"
    private const val FILE_NAME = "aislist_blocklist_channelids.txt"
    private const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_BYTES = 10L * 1024L * 1024L
    private const val MIN_CHANNELS = 1_000

    private val MIRRORS = listOf(
        "https://raw.githubusercontent.com/Override92/AiSList/main/AiSList/",
        "https://cdn.jsdelivr.net/gh/Override92/AiSList@main/AiSList/",
    )

    private val http by lazy {
        dev.sparkynox.sparkytube.net.SharedHttp.builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var sp: SharedPreferences? = null
    @Volatile private var blockedIds: Set<String> = emptySet()
    @Volatile private var diskLoaded = false
    private val loadingDisk = AtomicBoolean(false)
    private val refreshing = AtomicBoolean(false)

    var enabled by mutableStateOf(true)
        private set
    var blockedCount by mutableIntStateOf(0)
        private set
    var lastUpdatedAtMs by mutableStateOf(0L)
        private set

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun init(context: Context) {
        val app = context.applicationContext
        val prefs = sp ?: app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { sp = it }
        enabled = prefs.getBoolean(KEY_ENABLED, true)
        blockedCount = prefs.getInt(KEY_COUNT, 0)
        lastUpdatedAtMs = prefs.getLong(KEY_UPDATED_AT, 0L)
        if (!diskLoaded && loadingDisk.compareAndSet(false, true)) {
            Thread({
                try {
                    val file = File(app.filesDir, FILE_NAME)
                    if (file.exists() && file.length() > 100) {
                        val parsed = parseChannelIds(file.readText(Charsets.UTF_8))
                        if (parsed.isNotEmpty()) {
                            blockedIds = parsed
                            mainHandler.post { blockedCount = parsed.size }
                            LogRecorder.i(TAG, "loaded ${parsed.size} AI slop channel IDs from cache")
                        }
                    }
                    diskLoaded = true
                } catch (t: Throwable) {
                    LogRecorder.w(TAG, "failed to load cached AiSList", t)
                } finally {
                    loadingDisk.set(false)
                }
            }, "aislist-load").start()
        }
    }

    fun setEnabled(context: Context, on: Boolean) {
        init(context)
        enabled = on
        sp?.edit()?.putBoolean(KEY_ENABLED, on)?.apply()
        if (on) scheduleRefresh(context, force = false)
    }

    fun isBlocked(channelId: String?): Boolean {
        if (!enabled || channelId.isNullOrBlank()) return false
        val set = blockedIds
        return set.isNotEmpty() && channelId in set
    }

    fun statusText(): String = when {
        !enabled -> "Off · tap toggle to use community list (AiSList)"
        refreshing.get() -> "Updating community AI channel list…"
        blockedCount > 0 -> "$blockedCount AI slop channels blocked · AiSList (tap to refresh)"
        else -> "Not downloaded yet · tap to download AiSList (CC BY-NC 4.0)"
    }

    /** Triggers a background refresh if enabled and stale (or always when force=true). */
    fun scheduleRefresh(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        init(app)
        if (!enabled && !force) return
        val now = System.currentTimeMillis()
        if (!force && lastUpdatedAtMs > 0L && now - lastUpdatedAtMs < REFRESH_INTERVAL_MS && blockedIds.isNotEmpty()) {
            return
        }
        if (!refreshing.compareAndSet(false, true)) return
        Thread({
            try {
                updateBlocking(app)
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "AiSList update failed: ${t.message}")
            } finally {
                refreshing.set(false)
            }
        }, "aislist-sync").start()
    }

    suspend fun refreshNow(context: Context): Result<Int> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        init(app)
        if (!refreshing.compareAndSet(false, true)) {
            return@withContext Result.success(blockedCount)
        }
        try {
            val count = updateBlocking(app)
            Result.success(count)
        } catch (t: Throwable) {
            LogRecorder.w(TAG, "AiSList manual refresh failed", t)
            Result.failure(t)
        } finally {
            refreshing.set(false)
        }
    }

    private fun updateBlocking(app: Context): Int {
        val raw = downloadList()
        val parsed = parseChannelIds(raw)
        if (parsed.size < MIN_CHANNELS) {
            throw IOException("AiSList looks incomplete (${parsed.size} channels), keeping old list")
        }
        val target = File(app.filesDir, FILE_NAME)
        val tmp = File(app.filesDir, "$FILE_NAME.tmp")
        tmp.writeText(raw, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.delete()
            throw IOException("Couldn't save AiSList cache")
        }
        val now = System.currentTimeMillis()
        blockedIds = parsed
        mainHandler.post {
            blockedCount = parsed.size
            lastUpdatedAtMs = now
        }
        diskLoaded = true
        sp?.edit()
            ?.putInt(KEY_COUNT, parsed.size)
            ?.putLong(KEY_UPDATED_AT, now)
            ?.apply()
        LogRecorder.i(TAG, "updated AiSList: ${parsed.size} AI slop channels")
        return parsed.size
    }

    private fun downloadList(): String {
        var lastErr: IOException? = null
        for (base in MIRRORS) {
            try {
                val req = Request.Builder()
                    .url(base + FILE_NAME)
                    .header("User-Agent", "SparkyTube-AiSList")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code} from $base")
                    val body = resp.body ?: throw IOException("empty body from $base")
                    val bytes = body.byteStream().use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(16 * 1024)
                        var total = 0L
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            total += r
                            if (total > MAX_BYTES) throw IOException("AiSList exceeded size limit")
                            out.write(buf, 0, r)
                        }
                        out.toByteArray()
                    }
                    return bytes.toString(Charsets.UTF_8)
                }
            } catch (e: IOException) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("All AiSList mirrors failed")
    }

    private fun parseChannelIds(text: String): Set<String> {
        val out = HashSet<String>(100_000)
        text.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.length >= 20 && t.startsWith("UC") && !t.startsWith("!")) {
                out.add(t)
            }
        }
        return out
    }
}
