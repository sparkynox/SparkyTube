package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// testing server, switched on from Developer Options
object LazyAria {
    private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
        // yt-dlp on half a core takes a while to answer the first time
        .readTimeout(60, TimeUnit.SECONDS).callTimeout(70, TimeUnit.SECONDS).build()

    private val served = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var pausedUntil = 0L

    // the server's links didn't play. leave it alone for a while instead of skipping every video
    fun failed(videoId: String): Boolean {
        if (!served.remove(videoId)) return false
        pausedUntil = android.os.SystemClock.elapsedRealtime() + 10 * 60_000
        LogRecorder.w("LazyAria", "stream refused, using the normal extractor for 10 min")
        return true
    }

    // blocking. null = off or failed, the normal extractor takes over
    fun resolve(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        val prefs = ctx.getSharedPreferences("developer", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("aria_on", false) || android.os.SystemClock.elapsedRealtime() < pausedUntil) return null
        val base = prefs.getString("aria_url", "").orEmpty().trimEnd('/')
        if (base.isEmpty()) return null
        return try {
            val url = "$base/resolve?v=$videoId&key=${android.net.Uri.encode(prefs.getString("aria_key", ""))}"
            val json = fetch(url)
            val qualities = java.util.concurrent.CopyOnWriteArrayList(parse(base, json))
            if (json.optBoolean("more")) addRest("$url&full=1", base, qualities)
            val pick = qualities.firstOrNull { it.resolutionValue <= 360 } ?: qualities.last()
            served.add(videoId)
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
            LogRecorder.w("LazyAria", "failed: ${e.message}")
            null
        }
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
