package dev.sparkynox.sparkytube.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// reads the latest GitHub release, downloads the apk itself and hands it to the system installer.
// state lives here so the update screen can be closed and reopened while a download is running.
// a release whose notes contain [force] is a mandatory update
object UpdateManager {

    private const val GITHUB_LATEST = "https://api.github.com/repos/sparkynox/SparkyTube/releases/latest"
    private const val PREFS = "sparky_update"

    class Latest(
        val versionName: String,
        val versionCode: Int,
        val changelog: String,
        val publishedAt: String,
        val apkUrl: String,
        val size: Long,
        val sha256: String,
        val mandatory: Boolean
    )

    class Message(
        val id: Int,
        val title: String,
        val body: String,
        val type: String,
        val link: String,
        val createdAt: String
    )

    enum class Phase { IDLE, CHECKING, DOWNLOADING, READY, ERROR }

    // compose state on purpose: the update screen watches these directly, so the progress card
    // moves in release builds too (a counter trick to force redraws got optimised away there)
    var phase by mutableStateOf(Phase.IDLE)
    var latest by mutableStateOf<Latest?>(null)
    var lastCheckOk by mutableStateOf(false)
    var error by mutableStateOf("")
    var downloaded by mutableLongStateOf(0L)
    var total by mutableLongStateOf(0L)
    var speed by mutableLongStateOf(0L)
    @Volatile var messages: List<Message> = emptyList()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = dev.sparkynox.sparkytube.net.SharedHttp.builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()


    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- installed version ----

    fun installedName(c: Context): String = UpdateChecker.getInstalledVersionName(c)

    @Suppress("DEPRECATION")
    fun installedCode(c: Context): Int = try {
        val pi = c.packageManager.getPackageInfo(c.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else pi.versionCode
    } catch (e: Exception) { 0 }

    fun hasUpdate(c: Context): Boolean {
        val l = latest ?: return false
        return l.versionCode > installedCode(c) ||
            (l.versionCode == 0 && UpdateChecker.isNewer(l.versionName, installedName(c)))
    }

    // ---- fetching ----

    private fun get(url: String): String? {
        val req = Request.Builder().url(url).header("Accept", "application/json").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            return r.body?.string()
        }
    }

    suspend fun fetchLatest(): Latest? = withContext(Dispatchers.IO) { fetchFromGithub() }

    private fun fetchFromGithub(): Latest? {
        return try {
            val body = get(GITHUB_LATEST) ?: return null
            val j = JSONObject(body)
            val assets = j.optJSONArray("assets") ?: return null
            val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
                .filter { it.optString("name").lowercase().endsWith(".apk") }
            if (apks.isEmpty()) return null

            // universal first, then the build for this phone's ABI, then whatever apk there is
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val key = if (abi.startsWith("arm64")) "arm64" else if (abi.startsWith("armeabi")) "armeabi" else abi
            val a = apks.firstOrNull { it.optString("name").lowercase().contains("universal") }
                ?: apks.firstOrNull { it.optString("name").lowercase().contains(key) }
                ?: apks.first()

            val notes = j.optString("body", "")
            val digest = a.optString("digest", "")
            Latest(
                versionName = j.optString("tag_name").trimStart('v', 'V'),
                versionCode = Regex("versionCode\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE).find(notes)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 0,
                changelog = notes.replace(Regex("\\[force]|force_update", RegexOption.IGNORE_CASE), "").trim(),
                publishedAt = j.optString("published_at", ""),
                apkUrl = a.getString("browser_download_url"),
                size = a.optLong("size", 0L),
                sha256 = if (digest.startsWith("sha256:")) digest.substring(7) else "",
                mandatory = notes.contains("[force]", ignoreCase = true) || notes.contains("force_update", ignoreCase = true)
            )
        } catch (e: Exception) { null }
    }

    suspend fun checkNow(c: Context) {
        if (phase == Phase.DOWNLOADING) return
        phase = Phase.CHECKING
        error = ""
        val ctx = c.applicationContext
        val l = fetchLatest()
        lastCheckOk = l != null
        if (l != null) latest = l
        phase = if (isApkReady(ctx)) Phase.READY else Phase.IDLE
    }

    // ---- unread messages ----

    fun lastReadId(c: Context) = prefs(c).getInt("last_read", 0)
    fun markAllRead(c: Context) {
        val top = messages.maxOfOrNull { it.id } ?: return
        prefs(c).edit().putInt("last_read", top).apply()
    }
    fun unreadCount(c: Context) = messages.count { it.id > lastReadId(c) }

    // ---- background check (worker + app start) ----

    // checks quietly and posts notifications for what's new since last time
    suspend fun backgroundCheck(c: Context) {
        val ctx = c.applicationContext
        if (!SettingsPrefs.isUpdaterEnabled(ctx)) return
        val l = fetchLatest()
        if (l != null) latest = l
        val notify = SettingsPrefs.isUpdateNotificationsEnabled(ctx)
        if (l != null && hasUpdate(ctx) && notify && prefs(ctx).getInt("notified_code", 0) < maxOf(l.versionCode, 1)) {
            prefs(ctx).edit().putInt("notified_code", maxOf(l.versionCode, 1)).apply()
            UpdateNotifier.notifyUpdate(ctx, l.versionName, l.changelog)
        }
    }

    // ---- download + install ----

    private fun updatesDir(c: Context) = File(c.filesDir, "updates").apply { mkdirs() }

    private fun apkFile(c: Context, l: Latest) = File(updatesDir(c), "SparkyTube-${l.versionName}.apk")

    private fun isApkReady(c: Context): Boolean {
        val l = latest ?: return false
        val f = apkFile(c, l)
        return hasUpdate(c) && f.exists() && (l.size <= 0 || f.length() == l.size)
    }

    fun startDownload(c: Context) {
        val ctx = c.applicationContext
        val l = latest ?: return
        if (phase == Phase.DOWNLOADING) return
        if (isApkReady(ctx)) {
            phase = Phase.READY
            install(ctx)
            return
        }
        dev.sparkynox.sparkytube.logs.LogRecorder.i("Update", "download started: ${l.apkUrl}")
        UpdateNotifier.progress(ctx, apkFile(ctx, l).name, 0, l.size, 0)
        phase = Phase.DOWNLOADING
        error = ""
        downloaded = 0
        total = l.size
        speed = 0

        scope.launch {
            val dir = updatesDir(ctx)
            dir.listFiles()?.forEach { it.delete() }   // old apks out of the way
            val target = apkFile(ctx, l)
            val part = File(dir, target.name + ".part")
            try {
                http.newCall(Request.Builder().url(l.apkUrl).build()).execute().use { r ->
                    dev.sparkynox.sparkytube.logs.LogRecorder.i("Update", "apk response: HTTP ${r.code}")
                    if (!r.isSuccessful) throw IllegalStateException("Server said ${r.code}")
                    val body = r.body ?: throw IllegalStateException("Empty response")
                    if (body.contentLength() > 0) total = body.contentLength()
                    val md = MessageDigest.getInstance("SHA-256")
                    var lastT = System.currentTimeMillis()
                    var lastB = 0L
                    body.byteStream().use { input ->
                        part.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                md.update(buf, 0, n)
                                downloaded += n
                                val now = System.currentTimeMillis()
                                if (now - lastT >= 700) {
                                    speed = (downloaded - lastB) * 1000 / (now - lastT)
                                    lastT = now; lastB = downloaded
                                    UpdateNotifier.progress(ctx, target.name, downloaded, total, speed)
                                }
                            }
                        }
                    }
                    if (l.sha256.isNotBlank()) {
                        val got = md.digest().joinToString("") { "%02x".format(it) }
                        if (!got.equals(l.sha256, ignoreCase = true)) throw IllegalStateException("File check failed, try again")
                    }
                }
                if (!part.renameTo(target)) throw IllegalStateException("Couldn't save the file")
                phase = Phase.READY
                UpdateNotifier.progressDone(ctx, target.name, ok = true)
                withContext(Dispatchers.Main) { install(ctx) }
            } catch (e: Exception) {
                part.delete()
                error = e.message ?: "Download failed"
                dev.sparkynox.sparkytube.logs.LogRecorder.w("Update", "download failed: $error", e)
                phase = Phase.ERROR
                UpdateNotifier.progressDone(ctx, target.name, ok = false, error = error)
            }
        }
    }

    // opens the system installer, asks for "install unknown apps" first if needed
    fun install(c: Context) {
        val ctx = c.applicationContext
        val l = latest ?: return
        val f = apkFile(ctx, l)
        if (!f.exists()) { phase = Phase.IDLE; return }

        if (android.os.Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            error = "Allow SparkyTube to install apps, then tap Install again"
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        error = ""
        dev.sparkynox.sparkytube.logs.LogRecorder.i("Update", "opening installer for ${f.name}")
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    // ---- periodic work ----

    fun schedule(c: Context) {
        val req = androidx.work.PeriodicWorkRequestBuilder<UpdateWorker>(6, TimeUnit.HOURS)
            .setConstraints(
                androidx.work.Constraints.Builder()
                    .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                    .build()
            )
            .build()
        androidx.work.WorkManager.getInstance(c.applicationContext)
            .enqueueUniquePeriodicWork("sparky_update_check", androidx.work.ExistingPeriodicWorkPolicy.KEEP, req)
    }
}
