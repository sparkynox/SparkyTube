package dev.sparkynox.sparkytube.net

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.extractor.LazyLunoConfig
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.telemetry.Telemetry
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Connects SparkyTube to the optional SparkyTube Panel v2 APIs:
 *   - GET /api/status  -> live announcement / maintenance banner on Home
 *   - GET /api/clients -> auto-refreshed YouTube client versions & overrides
 *   - GET /api/plugins -> browsable plugin catalog
 * Every call fails silently and never blocks startup or playback.
 */
object PanelClient {

    private const val TAG = "Panel"
    private const val PREFS = "sparky_panel"
    private const val KEY_DISMISSED_AT = "dismissed_status_at"
    private const val KEY_LAST_SYNC = "last_sync_ms"
    private const val SYNC_INTERVAL_MS = 15 * 60_000L

    data class StatusBanner(
        val level: String,
        val title: String,
        val message: String,
        val link: String,
        val updatedAt: Long,
    )

    data class StorePlugin(
        val id: String,
        val name: String,
        val version: String,
        val author: String,
        val description: String,
        val url: String,
        val permissions: List<String>,
        val iconUrl: String = "",
        val kind: String = "dex",
    )

    private val http by lazy {
        SharedHttp.builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    var banner by mutableStateOf<StatusBanner?>(null)
        private set

    fun dismissBanner(ctx: Context) {
        val ts = banner?.updatedAt ?: return
        banner = null
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putLong(KEY_DISMISSED_AT, ts)
            .apply()
    }

    /** Background sync of /api/status and /api/clients (at most every 15 minutes). */
    fun sync(ctx: Context, force: Boolean = false) {
        if (!Telemetry.ready) return
        val app = ctx.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong(KEY_LAST_SYNC, 0L) < SYNC_INTERVAL_MS) return
        prefs.edit().putLong(KEY_LAST_SYNC, now).apply()
        Thread {
            syncStatus(app)
            syncClients()
        }.start()
    }

    private fun syncStatus(app: Context) {
        try {
            val req = Request.Builder().url("${Telemetry.PANEL}/api/status").build()
            val body = http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return
                r.body?.string().orEmpty()
            }
            val o = JSONObject(body)
            val enabled = o.optBoolean("enabled", false)
            val updatedAt = o.optLong("updatedAt", 0L)
            val dismissed = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_DISMISSED_AT, 0L)
            if (!enabled || (updatedAt > 0L && updatedAt <= dismissed)) {
                banner = null
                return
            }
            val title = o.optString("title").trim()
            val msg = o.optString("message").trim()
            if (title.isEmpty() && msg.isEmpty()) {
                banner = null
                return
            }
            val link = o.optString("link").trim().takeIf { it.startsWith("https://") }.orEmpty()
            banner = StatusBanner(
                level = o.optString("level", "info"),
                title = title,
                message = msg,
                link = link,
                updatedAt = updatedAt,
            )
        } catch (e: Exception) {
            LogRecorder.d(TAG, "status check skipped: ${e.javaClass.simpleName}")
        }
    }

    private fun syncClients() {
        try {
            val req = Request.Builder().url("${Telemetry.PANEL}/api/clients").build()
            val body = http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return
                r.body?.string().orEmpty()
            }
            val o = JSONObject(body)
            val overrides = o.optJSONObject("overrides")
            if (overrides != null && overrides.length() > 0 && !RemoteConfig.signedOverridesActive) {
                // Signed RemoteConfig remains authoritative when it supplies overrides.
                LazyLunoConfig.updateOverrides(overrides.toString())
                val uaMap = HashMap<String, String>()
                for (k in overrides.keys()) {
                    val ua = overrides.optJSONObject(k)?.optString("userAgent")?.trim().orEmpty()
                    if (ua.isNotEmpty()) {
                        uaMap[k.uppercase()] = ua
                        when (k.uppercase()) {
                            "ANDROID_APP" -> uaMap["ANDROID"] = ua
                            "TV_EMBEDDED" -> uaMap["TVHTML5_SIMPLY_EMBEDDED_PLAYER"] = ua
                        }
                    }
                }
                setClientUaOverrides(uaMap)
                LogRecorder.i(TAG, "applied ${overrides.length()} panel client overrides")
            }
        } catch (e: Exception) {
            LogRecorder.d(TAG, "clients check skipped: ${e.javaClass.simpleName}")
        }
    }

    /** Blocking fetch of the panel's enabled Plugin Store catalog. */
    fun fetchPlugins(): List<StorePlugin> {
        if (!Telemetry.ready) return emptyList()
        return try {
            val req = Request.Builder().url("${Telemetry.PANEL}/api/plugins").build()
            val body = http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                r.body?.string().orEmpty()
            }
            val arr = JSONObject(body).optJSONArray("plugins") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val p = arr.optJSONObject(i) ?: continue
                    val url = p.optString("url").trim()
                    if (!url.startsWith("https://")) continue
                    val perms = buildList {
                        p.optJSONArray("permissions")?.let { pa ->
                            for (j in 0 until pa.length()) {
                                pa.optString(j).trim().takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val icon = p.optString("iconUrl").trim().ifEmpty { p.optString("icon").trim() }
                        .takeIf { it.startsWith("https://") }.orEmpty()
                    val kind = p.optString("kind", "dex").trim().ifEmpty { "dex" }
                    add(
                        StorePlugin(
                            id = p.optString("id"),
                            name = p.optString("name"),
                            version = p.optString("version", "1.0"),
                            author = p.optString("author"),
                            description = p.optString("description"),
                            url = url,
                            permissions = perms,
                            iconUrl = icon,
                            kind = kind,
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
