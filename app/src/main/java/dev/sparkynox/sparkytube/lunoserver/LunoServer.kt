package dev.sparkynox.sparkytube.lunoserver

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

// Luno Server = the yt-dlp phone (server.py). The app only talks to it when the user picked it in the chooser,
// and LazyLuno stays the fallback if the server can't answer.
object LunoServer {

    // fill these in once server.py is running (the tunnel address and the same key as in server.py)
    const val BASE_URL = ""
    const val KEY = ""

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
        if (BASE_URL.isBlank()) return null
        return try {
            val req = Request.Builder().url("$BASE_URL/status").header("X-Api-Key", KEY).build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                val j = JSONObject(r.body?.string().orEmpty())
                if (!j.optBoolean("online", true)) return null
                Status(j.optInt("ram_used_mb"), j.optInt("ram_total_mb"), j.optInt("connected"), j.optInt("max", 30), j.optString("speed", "Normal"))
            }
        } catch (e: Exception) { null }
    }
}
