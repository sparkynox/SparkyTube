package dev.sparkynox.sparkytube.sponsorblock

import android.content.Context
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.TimeUnit

/**
 * DeArrow (by the SponsorBlock creator) replaces clickbait YouTube titles and thumbnails
 * using community-voted submissions at https://sponsor.ajay.app/api/branding.
 */
object DeArrow {
    private const val API = "https://sponsor.ajay.app/api/branding?videoID="
    private const val THUMB_API = "https://dearrow-thumb.ajay.app/api/v1/getThumbnail"
    private const val MAX_CACHE = 500

    data class Branding(val title: String? = null, val thumbnailUrl: String? = null)

    private val EMPTY = Branding(null, null)

    private val http by lazy {
        dev.sparkynox.sparkytube.net.SharedHttp.builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private val cache: MutableMap<String, Branding> =
        Collections.synchronizedMap(object : LinkedHashMap<String, Branding>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Branding>?): Boolean =
                size > MAX_CACHE
        })

    fun peek(videoId: String?): Branding? = if (videoId.isNullOrBlank()) null else cache[videoId]

    suspend fun fetch(context: Context, videoId: String?): Branding? {
        if (videoId.isNullOrBlank() || videoId.length != 11) return null
        if (!SettingsPrefs.isDeArrowEnabled(context)) return null
        cache[videoId]?.let { return if (it === EMPTY) null else it }
        return withContext(Dispatchers.IO) {
            cache[videoId]?.let { return@withContext if (it === EMPTY) null else it }
            val urls = buildList {
                if (dev.sparkynox.sparkytube.telemetry.Telemetry.ready) {
                    add("${dev.sparkynox.sparkytube.telemetry.Telemetry.PANEL}/api/proxy/dearrow?videoID=$videoId")
                }
                add(API + videoId)
            }
            var raw = ""
            for (u in urls) {
                try {
                    val req = Request.Builder()
                        .url(u)
                        .header("User-Agent", "SparkyTube-DeArrow")
                        .build()
                    val got = http.newCall(req).execute().use { resp ->
                        if (resp.code == 404) {
                            cache[videoId] = EMPTY
                            return@withContext null
                        }
                        if (!resp.isSuccessful) null else resp.body?.string().orEmpty()
                    }
                    if (got != null) {
                        raw = got
                        break
                    }
                } catch (_: Exception) {
                }
            }
            try {
                if (raw.isBlank()) return@withContext null
                val root = JSONObject(raw)
                val title = pickTitle(root)
                val thumb = pickThumbnail(videoId, root)
                val result = if (title != null || thumb != null) Branding(title, thumb) else EMPTY
                cache[videoId] = result
                if (result === EMPTY) null else result
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun pickTitle(root: JSONObject): String? {
        val arr = root.optJSONArray("titles") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val locked = o.optBoolean("locked", false)
            val votes = o.optInt("votes", 0)
            if (o.optBoolean("original", false)) return null
            if (!locked && votes < 0) continue
            val raw = o.optString("title", "").trim()
            if (raw.isEmpty()) continue
            // DeArrow prefixes custom-casing titles with '>'
            return raw.removePrefix(">").trim().takeIf { it.isNotEmpty() }
        }
        return null
    }

    private fun pickThumbnail(videoId: String, root: JSONObject): String? {
        val arr = root.optJSONArray("thumbnails") ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val locked = o.optBoolean("locked", false)
            val votes = o.optInt("votes", 0)
            if (o.optBoolean("original", false)) return null
            if (!locked && votes < 0) continue
            if (o.isNull("timestamp")) continue
            val ts = o.optDouble("timestamp", Double.NaN)
            if (!ts.isFinite() || ts < 0.0) continue
            return "$THUMB_API?videoID=$videoId&time=$ts"
        }
        return null
    }
}
