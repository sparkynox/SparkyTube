package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// our own yt-dlp servers
object LazyAria {
    private val http = dev.sparkynox.sparkytube.net.SharedHttp.builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        // Fail fast so one slow/dead backup server doesn't stall playback for ~30s before trying the next or NewPipe
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    const val PREF_BACKUP_ON = "backup_servers_on"
    const val PREF_BACKUP_CHOICE = "backup_server_choice"

    data class BackupServer(val id: String, val label: String, val baseUrl: String, val key: String)

    // last resort when every extractor failed (or when "Use BackUp Servers" is enabled in Developer Options)
    private val SERVERS = listOf(
        "https://wgy8j6oy9b32.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://hp3jhv0wazoq.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://bydz0j2eox7r.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://7uv1w1qxb2va.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://20n84pck7muh.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://kjar6mehxgzr.ramnaymcloud.com/" to "SparkyNoxFans",
    )

    @Volatile private var remoteServers: List<BackupServer>? = null

    private fun defaultServers(): List<BackupServer> = SERVERS
        .filter { it.first.startsWith("https://") || it.first.startsWith("http://") }
        .mapIndexed { idx, (url, key) ->
            val id = (idx + 1).toString()
            BackupServer(id = id, label = "Server $id", baseUrl = url.trimEnd('/'), key = key)
        }

    fun setRemoteServers(servers: List<BackupServer>) {
        val clean = servers
            .map { it.copy(baseUrl = it.baseUrl.trim().trimEnd('/')) }
            .filter { it.baseUrl.startsWith("https://") || it.baseUrl.startsWith("http://") }
        remoteServers = clean.takeIf { it.isNotEmpty() }
    }

    fun clearRemoteServers() {
        remoteServers = null
    }

    fun backupServers(): List<BackupServer> =
        remoteServers?.takeIf { it.isNotEmpty() } ?: defaultServers()

    fun backupOptions(): List<Pair<String, String>> =
        listOf("auto" to "Auto (random)") + backupServers().map { it.id to it.label }

    private val served = java.util.concurrent.ConcurrentHashMap<String, String>() // video -> server
    private val lastFailedServer = java.util.concurrent.ConcurrentHashMap<String, String>() // video -> server that just failed it
    private val failStreaks = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val paused = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val BREAKER_LIMIT = 2

    private fun resting(base: String) = android.os.SystemClock.elapsedRealtime() < (paused[base.trimEnd('/')] ?: 0L)

    private fun rest(base: String) {
        paused[base.trimEnd('/')] = android.os.SystemClock.elapsedRealtime() + 10 * 60_000
    }

    private fun recordFailure(base: String): Boolean {
        val clean = base.trimEnd('/')
        val streak = failStreaks.compute(clean) { _, cur -> (cur ?: 0) + 1 } ?: 1
        return if (streak >= BREAKER_LIMIT) {
            failStreaks.remove(clean)
            rest(clean)
            true
        } else {
            false
        }
    }

    // that server's links didn't play; pause only after 2 consecutive failures so a single bad video doesn't bench a good server
    fun failed(videoId: String, failingUrl: String? = null, failingAudioUrl: String? = null): Boolean {
        val base = served[videoId] ?: return false
        val cleanBase = base.trimEnd('/')
        val matchesVideo = !failingUrl.isNullOrBlank() && failingUrl.startsWith(cleanBase)
        val matchesAudio = !failingAudioUrl.isNullOrBlank() && failingAudioUrl.startsWith(cleanBase)
        val hasAnyUrl = !failingUrl.isNullOrBlank() || !failingAudioUrl.isNullOrBlank()
        if (hasAnyUrl && !matchesVideo && !matchesAudio) return false
        served.remove(videoId)
        lastFailedServer[videoId] = cleanBase
        if (recordFailure(cleanBase)) {
            LogRecorder.w("LazyAria", "stream refused ($BREAKER_LIMIT fails in a row), that server is skipped for 10 min")
        } else {
            LogRecorder.w("LazyAria", "stream refused (fail 1/$BREAKER_LIMIT), trying another server for $videoId")
        }
        return true
    }

    // blocking. the custom Developer Options server, used before the normal extractors
    fun resolve(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        val prefs = ctx.getSharedPreferences("developer", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("aria_on", false)) return null
        val base = prefs.getString("aria_url", "").orEmpty().trimEnd('/')
        if (base.isEmpty() || resting(base) || lastFailedServer[videoId] == base) return null
        return ask(base, prefs.getString("aria_key", "").orEmpty(), videoId, label = "Custom")
    }

    // blocking. Developer Options -> "Use BackUp Servers" (uses the chosen Server N first, then the rest)
    fun resolveBackup(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        val prefs = ctx.getSharedPreferences("developer", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_BACKUP_ON, false)) return null
        val choice = prefs.getString(PREF_BACKUP_CHOICE, "auto").orEmpty().ifBlank { "auto" }
        val all = backupServers()
        val ordered = if (choice == "auto") {
            all.shuffled()
        } else {
            val picked = all.firstOrNull { it.id == choice }
            if (picked != null) listOf(picked) + all.filterNot { it.id == choice }.shuffled()
            else all.shuffled()
        }
        val skip = lastFailedServer[videoId]
        val giveUp = android.os.SystemClock.elapsedRealtime() + 45_000
        for (srv in ordered) {
            val remainingMs = giveUp - android.os.SystemClock.elapsedRealtime()
            if (remainingMs <= 1_500L) break
            if (srv.baseUrl == skip) continue
            if (srv.id != choice && resting(srv.baseUrl)) continue
            ask(srv.baseUrl, srv.key, videoId, label = srv.label, callTimeoutMs = remainingMs.coerceAtMost(12_000L))?.let { return it }
        }
        return null
    }

    // blocking. random order so users don't all pile on server 1
    fun fallback(videoId: String, maxTotalMs: Long = 18_000L): StreamExtractor.ResolvedStream? {
        val skip = lastFailedServer[videoId]
        val giveUp = android.os.SystemClock.elapsedRealtime() + maxTotalMs
        for (srv in backupServers().shuffled()) {
            val remainingMs = giveUp - android.os.SystemClock.elapsedRealtime()
            if (remainingMs <= 1_500L) break
            if (srv.baseUrl == skip) continue
            if (!resting(srv.baseUrl)) {
                ask(srv.baseUrl, srv.key, videoId, label = srv.label, callTimeoutMs = remainingMs.coerceAtMost(12_000L))?.let { return it }
            }
        }
        return null
    }

    private fun ask(base: String, key: String, videoId: String, label: String, callTimeoutMs: Long = 12_000L): StreamExtractor.ResolvedStream? =
        try {
            val cleanBase = base.trimEnd('/')
            val url = "$cleanBase/resolve?v=$videoId&key=${android.net.Uri.encode(key)}"
            val json = fetch(url, callTimeoutMs)
            val qualities = java.util.concurrent.CopyOnWriteArrayList(parse(cleanBase, json))
            if (qualities.isEmpty()) error("no qualities")
            if (json.optBoolean("more")) addRest("$url&full=1", cleanBase, qualities)
            val target = StreamExtractor.preferredQualityTarget()
            val pick = qualities.filter { it.resolutionValue <= target }.maxByOrNull { it.resolutionValue }
                ?: qualities.minByOrNull { it.resolutionValue }
                ?: qualities.last()
            served[videoId] = cleanBase
            failStreaks.remove(cleanBase)
            LogRecorder.i("LazyAria", "$label ok, ${qualities.size} qualities ($videoId), picked ${pick.label}")
            StreamExtractor.ResolvedStream(
                url = pick.url,
                title = json.optString("title", ""),
                isHls = false,
                durationSeconds = json.optLong("duration", 0L),
                availableQualities = qualities,
                defaultAudioUrl = pick.audioUrl,
                defaultQualityLabel = pick.label,
                description = json.optString("description", ""),
                fromLazyAria = true,
            )
        } catch (e: Exception) {
            // the server host stays out of the log, people share logs
            val pausedNow = recordFailure(base)
            val detail = e.message?.take(60)?.let { ": $it" } ?: ""
            LogRecorder.w("LazyAria", "$label failed: ${e.javaClass.simpleName}$detail${if (pausedNow) " (skipped 10 min)" else ""}")
            null
        }

    private fun fetch(url: String, callTimeoutMs: Long = 12_000L): JSONObject {
        val client = if (callTimeoutMs in 1..11_999L) {
            http.newBuilder()
                .readTimeout(callTimeoutMs.coerceAtMost(10_000L), TimeUnit.MILLISECONDS)
                .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                .build()
        } else {
            http
        }
        return client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            JSONObject(resp.body!!.string())
        }
    }

    private fun parse(base: String, json: JSONObject): List<StreamExtractor.QualityOption> {
        val cleanBase = base.trimEnd('/')
        val list = json.optJSONArray("qualities") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val q = list.optJSONObject(i) ?: return@mapNotNull null
            val h = q.optInt("height", 0)
            val rawUrl = q.optString("url", "")
            if (rawUrl.isBlank()) return@mapNotNull null
            val fullUrl = if (rawUrl.startsWith("http")) rawUrl else cleanBase + (if (rawUrl.startsWith("/")) rawUrl else "/$rawUrl")
            val rawAudio = if (q.isNull("audio")) "" else q.optString("audio", "")
            val fullAudio = if (rawAudio.isBlank()) null else if (rawAudio.startsWith("http")) rawAudio else cleanBase + (if (rawAudio.startsWith("/")) rawAudio else "/$rawAudio")
            StreamExtractor.QualityOption("${h}p", fullUrl, h, fullAudio)
        }
    }

    // the player holds this same list, so new qualities just show up in the menu
    private fun addRest(url: String, base: String, into: MutableList<StreamExtractor.QualityOption>) {
        Thread {
            try {
                for (q in parse(base, fetch(url))) {
                    if (into.any { it.resolutionValue == q.resolutionValue }) continue
                    val at = into.indexOfFirst { it.resolutionValue < q.resolutionValue }
                    into.add(if (at < 0) into.size else at, q)
                }
                LogRecorder.i("LazyAria", "full list, ${into.size} qualities")
            } catch (e: Exception) {
                LogRecorder.w("LazyAria", "rest of the list failed: ${e.message}")
            }
        }.start()
    }
}
