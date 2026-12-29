package dev.sparkynox.sparkytube.telemetry

import android.content.Context
import android.os.Build
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

object Telemetry {
    // your panel host, no slash at the end. never put the admin path here
    const val PANEL = "https://zlsgs4p8tf.apps.bot-hosting.cloud"

    val ready get() = !PANEL.contains("dummyapi.com")
    val http = dev.sparkynox.sparkytube.net.SharedHttp.base
    private var startedAt = 0L
    private var lastVideo = ""

    private fun prefs(c: Context) = c.getSharedPreferences("telemetry", Context.MODE_PRIVATE)
    fun chosen(c: Context) = prefs(c).contains("allowed")
    fun allowed(c: Context) = prefs(c).getBoolean("allowed", false)

    // own prefs file, declining wipes the other one
    private fun notes(c: Context) = c.getSharedPreferences("notes", Context.MODE_PRIVATE)
    fun thanked(c: Context) = notes(c).getBoolean("thanks_28", false)
    fun setThanked(c: Context) = notes(c).edit().putBoolean("thanks_28", true).apply()

    fun choose(c: Context, yes: Boolean) {
        // declining wipes what was counted
        if (!yes) prefs(c).edit().clear().apply()
        prefs(c).edit().putBoolean("allowed", yes).apply()
    }

    fun id(c: Context): String = prefs(c).getString("id", null)
        ?: java.util.UUID.randomUUID().toString().also { prefs(c).edit().putString("id", it).apply() }

    fun info(c: Context): String {
        val v = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "?" }
        return "v$v, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}"
    }

    fun count(c: Context, what: String) {
        if (!allowed(c) || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
        val p = prefs(c)
        val counts = JSONObject(p.getString("counts", "{}")!!)
        counts.put(what, counts.optInt(what) + 1)
        p.edit().putString("counts", counts.toString()).apply()
    }

    fun video(c: Context, key: String, seconds: Long) {
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) return
        if (key == lastVideo) return
        lastVideo = key
        count(c, if (seconds >= 1200) "long_videos" else "videos")
    }

    // the last crash goes up once, on the next launch
    fun sendCrash(c: Context) {
        val file = java.io.File(c.filesDir, "sparky_last_crash.txt")
        if (!ready || !allowed(c) || dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled || !file.exists() || file.lastModified() <= prefs(c).getLong("crash_sent", 0)) return
        val stamp = file.lastModified()
        Thread {
            try {
                val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
                    .addFormDataPart("kind", "crash")
                    .addFormDataPart("id", id(c))
                    .addFormDataPart("info", info(c))
                    // the stack trace only, the session log below it can name videos
                    .addFormDataPart("msg", file.readText().substringBefore("=== Session log").take(8000))
                    .build()
                http.newCall(Request.Builder().url("$PANEL/api/report").post(body).build()).execute().use {
                    if (it.isSuccessful) prefs(c).edit().putLong("crash_sent", stamp).apply()
                }
            } catch (_: Exception) {
            }
        }.start()
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var activeCtx: Context? = null
    private const val HEARTBEAT_MS = 50_000L

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            val c = activeCtx ?: return
            if (startedAt == 0L || !allowed(c)) return
            sendPresence(c, online = true)
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    private fun appVersion(c: Context): String =
        try { "v" + c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "v?" }

    private fun deviceType(c: Context): String {
        return try {
            val uiMode = c.getSystemService(android.app.UiModeManager::class.java)
            if (uiMode?.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION) {
                "Android TV"
            } else if (c.resources.configuration.smallestScreenWidthDp >= 600) {
                "Android Tablet"
            } else {
                "Android Phone"
            }
        } catch (_: Exception) {
            "Android Phone"
        }
    }

    private fun deviceName(): String {
        val mfg = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return if (model.startsWith(mfg, ignoreCase = true)) model else "$mfg $model".trim()
    }

    private fun sendPresence(c: Context, online: Boolean) {
        if (!ready || !allowed(c) || (online && dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled)) return
        val body = JSONObject()
            .put("id", id(c))
            .put("online", online)
            .put("platform", "Android")
            .put("deviceType", deviceType(c))
            .put("device", deviceName())
            .put("os", "Android ${Build.VERSION.RELEASE}")
            .put("app", appVersion(c))
            .put("country", java.util.Locale.getDefault().country)
            .toString()
        Thread {
            try {
                val req = Request.Builder()
                    .url("$PANEL/api/presence")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }.start()
    }

    fun start(c: Context? = null) {
        startedAt = SystemClock.elapsedRealtime()
        val app = c?.applicationContext ?: return
        activeCtx = app
        mainHandler.removeCallbacks(heartbeatRunnable)
        if (allowed(app) && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            sendPresence(app, online = true)
            mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_MS)
        }
    }

    // totals are sent whole, so a lost request costs nothing
    fun stop(c: Context) {
        mainHandler.removeCallbacks(heartbeatRunnable)
        activeCtx = null
        if (startedAt == 0L || !allowed(c)) return
        sendPresence(c, online = false)
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            startedAt = 0
            return
        }
        val p = prefs(c)
        val total = p.getLong("seconds", 0) + (SystemClock.elapsedRealtime() - startedAt) / 1000
        startedAt = 0
        p.edit().putLong("seconds", total).apply()
        if (!ready) return
        val clientHealth = dev.sparkynox.sparkytube.extractor.ClientHealth.snapshotForTelemetry(c)
        val body = JSONObject()
            .put("id", id(c))
            .put("info", info(c))
            .put("platform", "Android")
            .put("deviceType", deviceType(c))
            .put("device", deviceName())
            .put("os", "Android ${Build.VERSION.RELEASE}")
            .put("app", appVersion(c))
            .put("country", java.util.Locale.getDefault().country)
            .put("seconds", total)
            .put("counts", JSONObject(p.getString("counts", "{}")!!))
            .apply { if (clientHealth.length() > 0) put("clientHealth", clientHealth) }
            .toString()
        Thread {
            try {
                val req = Request.Builder().url("$PANEL/api/usage").post(body.toRequestBody("application/json".toMediaType())).build()
                http.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }.start()
    }
}
