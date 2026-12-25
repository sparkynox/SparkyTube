package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// our own yt-dlp servers
object LazyAria {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        // yt-dlp on half a core takes a while to answer the first time
        .readTimeout(60, TimeUnit.SECONDS).callTimeout(70, TimeUnit.SECONDS).build()

    // last resort when every extractor failed. url (no slash at the end) to key, unfilled ones are skipped
    private val SERVERS = listOf(
        "https://wgy8j6oy9b32.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://hp3jhv0wazoq.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://bydz0j2eox7r.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://7uv1w1qxb2va.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://20n84pck7muh.ramnaymcloud.com/" to "SparkyNoxFans",
        "https://kjar6mehxgzr.ramnaymcloud.com/" to "SparkyNoxFans",
    )

    private val served = java.util.concurrent.ConcurrentHashMap<String, String>() // video -> server
    private val paused = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun resting(base: String) = android.os.SystemClock.elapsedRealtime() < (paused[base] ?: 0L)

    private fun rest(base: String) {
        paused[base] = android.os.SystemClock.elapsedRealtime() + 10 * 60_000
    }

    // that server's links didn't play, leave it alone for a while
    fun failed(videoId: String): Boolean {
        val base = served.remove(videoId) ?: return false
        rest(base)
        LogRecorder.w("LazyAria", "stream refused, that server is skipped for 10 min")
        return true
    }

    // blocking. the Developer Options server, used before the normal extractors
    fun resolve(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        val prefs = ctx.getSharedPreferences("developer", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("aria_on", false)) return null
        val base = prefs.getString("aria_url", "").orEmpty().trimEnd('/')
        if (base.isEmpty() || resting(base)) return null
        return ask(base, prefs.getString("aria_key", "").orEmpty(), videoId)
    }

    // blocking. random order so users don't all pile on server 1
    fun fallback(videoId: String): StreamExtractor.ResolvedStream? {
        val giveUp = android.os.SystemClock.elapsedRealtime() + 90_000
        for ((base, key) in SERVERS.filter { it.first.startsWith("http") }.shuffled()) {
            if (android.os.SystemClock.elapsedRealtime() > giveUp) break
            if (!resting(base)) ask(base, key, videoId)?.let { return it }
        }
        return null
    }

    private fun ask(base: String, key: String, videoId: String): StreamExtractor.ResolvedStream? =
        try {
            val url = "$base/resolve?v=$videoId&key=${android.net.Uri.encode(key)}"
            val json = fetch(url)
            val qualities = java.util.concurrent.CopyOnWriteArrayList(parse(base, json))
            if (json.optBoolean("more")) addRest("$url&full=1", base, qualities)
            val pick = qualities.firstOrNull { it.resolutionValue <= 360 } ?: qualities.last()
            served[videoId] = base
            LogRecorder.i("LazyAria", "ok, ${qualities.size} qualities ($videoId)")
            StreamExtractor.ResolvedStream(
                url = pick.url,
                title = json.getString("title"),
                isHls = false,
                durationSeconds = json.getLong("duration"),
                availableQualities = qualities,
                defaultAudioUrl = pick.audioUrl,
                defaultQualityLabel = pick.label,
                description = json.getString("description")
            )
        } catch (e: Exception) {
            // the server name stays out of the log, people share logs
            LogRecorder.w("LazyAria", "server failed: ${e.javaClass.simpleName}")
            rest(base)
            null
        }

    private fun fetch(url: String): JSONObject =
        http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            JSONObject(resp.body!!.string())
        }

    private fun parse(base: String, json: JSONObject): List<StreamExtractor.QualityOption> {
        val list = json.getJSONArray("qualities")
        return (0 until list.length()).map {
            val q = list.getJSONObject(it)
            val h = q.getInt("height")
            StreamExtractor.QualityOption("${h}p", base + q.getString("url"), h,
                if (q.isNull("audio")) null else base + q.getString("audio"))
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
