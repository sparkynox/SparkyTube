package dev.sparkynox.sparkytube.ui

import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// like / dislike counts from returnyoutubedislikeapi.com (YouTube hides the dislike number)
object ReturnYouTubeDislike {

    data class Votes(
        val likes: Long,
        val dislikes: Long,
        val rawLikes: Long = 0L,
        val rawDislikes: Long = 0L,
    ) {
        val displayLikes: Long get() = if (likes > 0L) likes else rawLikes
        val displayDislikes: Long get() = if (dislikes > 0L) dislikes else rawDislikes
    }

    private val client = dev.sparkynox.sparkytube.net.SharedHttp.builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val cache = object : LinkedHashMap<String, Votes>(32, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Votes>) = size > 60
    }

    suspend fun get(videoId: String): Votes? {
        synchronized(cache) { cache[videoId]?.let { return it } }
        return withContext(Dispatchers.IO) {
            val urls = buildList {
                if (dev.sparkynox.sparkytube.telemetry.Telemetry.ready) {
                    add("${dev.sparkynox.sparkytube.telemetry.Telemetry.PANEL}/api/proxy/ryd?videoId=$videoId")
                }
                add("https://returnyoutubedislikeapi.com/votes?videoId=$videoId")
            }
            for (url in urls) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "SparkyTube")
                        .build()
                    client.newCall(req).execute().use { r ->
                        if (r.isSuccessful) {
                            val body = r.body?.string() ?: return@use
                            val o = JSONObject(body)
                            val v = Votes(
                                likes = o.optLong("likes", 0L).coerceAtLeast(0L),
                                dislikes = o.optLong("dislikes", 0L).coerceAtLeast(0L),
                                rawLikes = o.optLong("rawLikes", 0L).coerceAtLeast(0L),
                                rawDislikes = o.optLong("rawDislikes", 0L).coerceAtLeast(0L),
                            )
                            synchronized(cache) { cache[videoId] = v }
                            return@withContext v
                        }
                        if (r.code == 404) {
                            LogRecorder.i("RYD", "$videoId: HTTP 404")
                            return@withContext null
                        }
                    }
                } catch (e: Exception) {
                    LogRecorder.d("RYD", "fetch failed for $videoId via $url: ${e.javaClass.simpleName}")
                }
            }
            null
        }
    }

    // 1234 -> 1.2K, 12_500_000 -> 12M
    fun compact(n: Long): String = when {
        n >= 10_000_000 -> "${n / 1_000_000}M"
        n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0).replace(".0M", "M")
        n >= 10_000 -> "${n / 1_000}K"
        n >= 1_000 -> "%.1fK".format(n / 1_000.0).replace(".0K", "K")
        else -> n.toString()
    }
}
