package dev.sparkynox.sparkytube.extractor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.sparkynox.sparkytube.logs.LogRecorder
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Adaptive per-client + per-network health scoreboard for LazyLuno.
 * Learns which InnerTube clients are fast vs returning HTTP 403/410/429 on Wi-Fi vs Cellular
 * and cools down failing clients automatically (5m -> 15m -> 30m).
 */
object ClientHealth {

    private const val TAG = "ClientHealth"
    private const val PREFS = "sparky_client_health"
    private const val KEY_JSON = "stats_v1"
    private val COOLDOWNS_MS = longArrayOf(5 * 60_000L, 15 * 60_000L, 30 * 60_000L)

    private class Entry(
        var ok: Int = 0,
        var fail: Int = 0,
        var streakFail: Int = 0,
        var avgMs: Long = 0L,
        var cooldownUntil: Long = 0L,
        var lastCode: Int = 0,
        var lastRefusedAt: Long = 0L,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    @Volatile private var loaded = false
    @Volatile private var lastSaveMs = 0L

    private fun ensureLoaded(ctx: Context?) {
        if (loaded || ctx == null) return
        synchronized(this) {
            if (loaded) return
            loaded = true
            try {
                val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_JSON, null) ?: return
                val root = JSONObject(raw)
                val now = System.currentTimeMillis()
                for (k in root.keys()) {
                    val o = root.optJSONObject(k) ?: continue
                    val until = o.optLong("cd", 0L)
                    entries[k] = Entry(
                        ok = o.optInt("ok", 0).coerceIn(0, 500),
                        fail = o.optInt("fail", 0).coerceIn(0, 500),
                        streakFail = o.optInt("sf", 0).coerceIn(0, 20),
                        avgMs = o.optLong("ms", 0L).coerceIn(0L, 30_000L),
                        cooldownUntil = if (until > now) until else 0L,
                        lastCode = o.optInt("lc", 0),
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun persist(ctx: Context?, force: Boolean = false) {
        if (ctx == null) return
        val now = System.currentTimeMillis()
        if (!force && now - lastSaveMs < 15_000L) return
        lastSaveMs = now
        try {
            val root = JSONObject()
            for ((k, e) in entries) {
                root.put(
                    k,
                    JSONObject()
                        .put("ok", e.ok)
                        .put("fail", e.fail)
                        .put("sf", e.streakFail)
                        .put("ms", e.avgMs)
                        .put("cd", e.cooldownUntil)
                        .put("lc", e.lastCode),
                )
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_JSON, root.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun networkKey(ctx: Context?): String {
        if (ctx == null) return "other"
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "other"
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "other"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                else -> "other"
            }
        } catch (_: Exception) {
            "other"
        }
    }

    fun normalizeClient(raw: String?): String {
        val c = raw?.trim()?.uppercase().orEmpty()
        return when (c) {
            "ANDROID" -> "ANDROID_APP"
            "VR" -> "ANDROID_VR"
            "TVHTML5_SIMPLY_EMBEDDED_PLAYER" -> "TV_EMBEDDED"
            else -> c
        }
    }

    fun clientFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val m = Regex("[?&]c=([^&]+)").find(url)?.groupValues?.get(1) ?: return null
        return normalizeClient(m).takeIf { it.isNotEmpty() }
    }

    private fun entry(netKey: String, client: String): Entry =
        entries.computeIfAbsent("$netKey|${normalizeClient(client)}") { Entry() }

    fun recordOk(ctx: Context?, client: String, latencyMs: Long) {
        val c = normalizeClient(client)
        if (c.isEmpty()) return
        ensureLoaded(ctx)
        val e = entry(networkKey(ctx), c)
        synchronized(e) {
            e.ok = (e.ok + 1).coerceAtMost(500)
            e.streakFail = 0
            e.cooldownUntil = 0L
            e.lastCode = 200
            val clamped = latencyMs.coerceIn(50L, 20_000L)
            e.avgMs = if (e.avgMs <= 0L) clamped else ((e.avgMs * 3L + clamped) / 4L)
        }
        persist(ctx)
    }

    fun recordRefused(ctx: Context?, client: String, httpCode: Int = 403) {
        val c = normalizeClient(client)
        if (c.isEmpty()) return
        ensureLoaded(ctx)
        val net = networkKey(ctx)
        val e = entry(net, c)
        val now = System.currentTimeMillis()
        val cdMs: Long
        val streak: Int
        synchronized(e) {
            if (e.lastRefusedAt > 0L && now - e.lastRefusedAt < 10_000L && now < e.cooldownUntil) {
                return
            }
            e.lastRefusedAt = now
            e.fail = (e.fail + 1).coerceAtMost(500)
            e.streakFail = (e.streakFail + 1).coerceAtMost(20)
            streak = e.streakFail
            cdMs = COOLDOWNS_MS[(streak - 1).coerceIn(0, COOLDOWNS_MS.lastIndex)]
            e.cooldownUntil = now + cdMs
            e.lastCode = httpCode
        }
        LogRecorder.i(TAG, "$c refused on $net (HTTP $httpCode, streak=$streak), cooldown ${cdMs / 60_000L}m")
        persist(ctx, force = true)
    }

    fun isCoolingDown(ctx: Context?, client: String): Boolean {
        val c = normalizeClient(client)
        if (c.isEmpty()) return false
        ensureLoaded(ctx)
        val e = entries["${networkKey(ctx)}|$c"] ?: return false
        return System.currentTimeMillis() < e.cooldownUntil
    }

    /**
     * Removes disabled clients, places healthy clients first (ranked by success ratio & speed,
     * preserving original order on ties), and if all clients are cooled down returns the one
     * expiring soonest so playback never permanently deadlocks.
     */
    fun rank(ctx: Context?, candidates: List<String>, disabled: Set<String> = emptySet()): List<String> {
        ensureLoaded(ctx)
        val net = networkKey(ctx)
        val now = System.currentTimeMillis()
        val allowed = candidates
            .map { normalizeClient(it) }
            .filter { it.isNotEmpty() && it !in disabled }
            .distinct()
        if (allowed.isEmpty()) return emptyList()

        val healthy = ArrayList<Pair<Int, String>>()
        val cooled = ArrayList<Pair<Long, String>>()
        allowed.forEachIndexed { idx, c ->
            val e = entries["$net|$c"]
            if (e != null && now < e.cooldownUntil) {
                cooled += e.cooldownUntil to c
            } else {
                healthy += idx to c
            }
        }
        if (healthy.isNotEmpty()) {
            return healthy.sortedByDescending { (idx, c) ->
                val e = entries["$net|$c"]
                if (e == null || (e.ok == 0 && e.fail == 0)) {
                    // Neutral baseline preserves configured order for untouched clients.
                    0.75 - idx * 0.001
                } else {
                    val ratio = (e.ok + 1.0) / (e.ok + e.fail + 2.0)
                    val speedBonus = if (e.avgMs > 0L) (1.0 - (e.avgMs.coerceAtMost(4_000L) / 4_000.0)) * 0.15 else 0.0
                    ratio + speedBonus - idx * 0.001
                }
            }.map { it.second }
        }
        return listOf(cooled.minByOrNull { it.first }!!.second)
    }

    /** Aggregated per-client totals (ok, fail, avgMs) for opt-in Telemetry /api/usage. */
    fun snapshotForTelemetry(ctx: Context?): JSONObject {
        ensureLoaded(ctx)
        val out = JSONObject()
        val totals = HashMap<String, Triple<Int, Int, Pair<Long, Int>>>()
        for ((k, e) in entries) {
            val client = k.substringAfter('|', "").ifEmpty { continue }
            synchronized(e) {
                val cur = totals[client] ?: Triple(0, 0, 0L to 0)
                val msSum = if (e.avgMs > 0L) cur.third.first + e.avgMs else cur.third.first
                val msN = if (e.avgMs > 0L) cur.third.second + 1 else cur.third.second
                totals[client] = Triple(cur.first + e.ok, cur.second + e.fail, msSum to msN)
            }
        }
        for ((client, t) in totals) {
            if (t.first + t.second == 0) continue
            val avg = if (t.third.second > 0) t.third.first / t.third.second else 0L
            out.put(client, JSONObject().put("ok", t.first).put("fail", t.second).put("ms", avg))
        }
        return out
    }
}
