package dev.sparkynox.sparkytube.extractor

import android.content.Context
import dev.sparkynox.sparkytube.logs.LogRecorder
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// testing server, switched on from Developer Options
object LazyAria {
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()

    // blocking. null = off or failed, the normal extractor takes over
    fun resolve(ctx: Context, videoId: String): StreamExtractor.ResolvedStream? {
        val prefs = ctx.getSharedPreferences("developer", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("aria_on", false)) return null
        val base = prefs.getString("aria_url", "").orEmpty().trimEnd('/')
        if (base.isEmpty()) return null
        return try {
            val url = "$base/resolve?v=$videoId&key=${android.net.Uri.encode(prefs.getString("aria_key", ""))}"
            http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val json = JSONObject(resp.body!!.string())
                val list = json.getJSONArray("qualities")
                val qualities = (0 until list.length()).map {
                    val q = list.getJSONObject(it)
                    val h = q.getInt("height")
                    StreamExtractor.QualityOption("${h}p", base + q.getString("url"), h,
                        if (q.isNull("audio")) null else base + q.getString("audio"))
                }
                val pick = qualities.firstOrNull { it.resolutionValue <= 360 } ?: qualities.last()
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
            }
        } catch (e: Exception) {
            LogRecorder.w("LazyAria", "failed: ${e.message}")
            null
        }
    }
}
