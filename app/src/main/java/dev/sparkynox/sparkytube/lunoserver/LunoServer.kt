package dev.sparkynox.sparkytube.lunoserver

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Luno Server = the yt-dlp phone (server.py). The app only talks to it when the user picked it in the chooser,
// and LazyLuno stays the fallback if the server can't answer.
object LunoServer {

    // KEY = the same key as in server.py. BASE_URL is only needed with a named tunnel (stable address);
    // with the quick tunnel the address is read from INFO_URL, tunnel.sh pushes it there on every start
    const val BASE_URL = "https://reflection-counties-widely-mike.trycloudflare.com"
    const val KEY = "sparkylol1"
    const val INFO_URL = "https://raw.githubusercontent.com/sparkynox/luno-server-info/main/server.json"

    @Volatile var baseUrl: String = BASE_URL
    private var lastRefresh = 0L

    /** Blocking, call off the main thread. At most once a minute unless forced. */
    fun refreshUrl(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastRefresh < 60_000) return
        lastRefresh = now
        try {
            http.newCall(Request.Builder().url("$INFO_URL?t=$now").build()).execute().use { r ->
                if (!r.isSuccessful) return
                val u = JSONObject(r.body?.string().orEmpty()).optString("url").trimEnd('/')
                if (u.startsWith("https://")) baseUrl = u
            }
        } catch (e: Exception) { }
    }

    /** true while "Luno Server" is the picked extractor */
    @Volatile var serverMode = false

    class Status(val ramUsedMb: Int, val ramTotalMb: Int, val connected: Int, val max: Int, val speed: String) {
        val full get() = connected >= max
    }

    private fun p(c: Context) = c.getSharedPreferences("sparkytube_luno_server", Context.MODE_PRIVATE)

    fun load(c: Context) { serverMode = p(c).getString("choice", "lazy") == "server" }
    fun choseServer(c: Context) = p(c).getString("choice", "lazy") == "server"
    fun remembered(c: Context) = p(c).getBoolean("remember", false)

    fun save(c: Context, server: Boolean, remember: Boolean) {
        p(c).edit().putString("choice", if (server) "server" else "lazy").putBoolean("remember", remember).apply()
        serverMode = server
    }

    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).build()
    }

    /** null = can't be reached (offline, not set up). Blocking, call it off the main thread. */
    fun status(): Status? {
        refreshUrl()
        if (baseUrl.isBlank()) return null
        return try {
            val req = Request.Builder().url("$baseUrl/status").header("X-Api-Key", KEY).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { refreshUrl(force = true); return null }
                val j = JSONObject(r.body?.string().orEmpty())
                if (!j.optBoolean("online", true)) return null
                Status(j.optInt("ram_used_mb"), j.optInt("ram_total_mb"), j.optInt("connected"), j.optInt("max", 30), j.optString("speed", "Normal"))
            }
        } catch (e: Exception) { refreshUrl(force = true); null }
    }
}
