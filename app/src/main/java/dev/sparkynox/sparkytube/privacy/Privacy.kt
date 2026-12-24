package dev.sparkynox.sparkytube.privacy

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import dev.sparkynox.sparkytube.MainActivity
import dev.sparkynox.sparkytube.ui.LockHost
import dev.sparkynox.sparkytube.ui.PanicNotice
import dev.sparkynox.sparkytube.ui.SparkyTheme
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

// App lock with its own code (password, PIN or pattern) and a hidden panic code.
// The panic code looks like a normal unlock attempt that is "checking", while the app data is wiped.
object Privacy {

    enum class Mode { PASSWORD, PIN, PATTERN }
    enum class Result { OK, PANIC, WRONG, LOCKED }

    private const val PREFS = "sparkytube_privacy"
    private const val GRACE_MS = 15_000L
    private const val ITER = 120_000
    private const val PENDING = "panic_pending"
    private const val DONE = "panic_done"

    private fun p(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lockEnabled(c: Context) = p(c).getString("hash", null) != null
    fun mode(c: Context): Mode = try { Mode.valueOf(p(c).getString("mode", "PIN") ?: "PIN") } catch (e: Exception) { Mode.PIN }
    fun panicSet(c: Context) = p(c).getString("phash", null) != null

    // ---- hashing

    private fun derive(secret: String, salt: ByteArray): ByteArray =
        SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(secret.toCharArray(), salt, ITER, 256)).encoded

    private fun newSalt() = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String?) = if (s == null) ByteArray(16) else Base64.decode(s, Base64.NO_WRAP)

    private fun matches(c: Context, hashKey: String, saltKey: String, secret: String): Boolean {
        val want = p(c).getString(hashKey, null)
        // when nothing is stored a dummy hash is still computed, so a wrong guess always costs the same time
        val got = derive(secret, unb64(p(c).getString(saltKey, null)))
        return want != null && MessageDigest.isEqual(got, Base64.decode(want, Base64.NO_WRAP))
    }

    fun setLock(c: Context, mode: Mode, secret: String) {
        val old = this.mode(c)
        val salt = newSalt()
        p(c).edit().putString("mode", mode.name).putString("salt", b64(salt)).putString("hash", b64(derive(secret, salt)))
            .remove("fails").remove("untilE").remove("untilW").apply()
        // the panic code has to be the same kind of code and can't be the same as the lock code
        if (mode != old || matches(c, "phash", "psalt", secret)) clearPanic(c)
        unlocked = true
    }

    /** false if it is the same as the lock code */
    fun setPanic(c: Context, secret: String): Boolean {
        if (matches(c, "hash", "salt", secret)) return false
        val salt = newSalt()
        p(c).edit().putString("psalt", b64(salt)).putString("phash", b64(derive(secret, salt))).apply()
        return true
    }

    fun clearPanic(c: Context) { p(c).edit().remove("phash").remove("psalt").apply() }

    fun disableLock(c: Context) {
        p(c).edit().remove("hash").remove("salt").remove("phash").remove("psalt").remove("mode")
            .remove("fails").remove("untilE").remove("untilW").apply()
    }

    // ---- checking a code, with a growing delay after 5 wrong ones

    fun lockedForMs(c: Context): Long {
        val sp = p(c)
        val e = sp.getLong("untilE", 0L)
        val w = sp.getLong("untilW", 0L)
        val leftE = if (sp.getLong("boot", -1L) == bootId(c)) e - SystemClock.elapsedRealtime() else 0L
        val leftW = w - System.currentTimeMillis()
        return maxOf(leftE, leftW, 0L)
    }

    // changes after a reboot (elapsedRealtime starts again), then only the wall clock delay counts
    private fun bootId(c: Context): Long = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 120_000L

    fun check(c: Context, secret: String): Result {
        if (lockedForMs(c) > 0) return Result.LOCKED
        // both hashes are always computed
        val okLock = matches(c, "hash", "salt", secret)
        val okPanic = matches(c, "phash", "psalt", secret)
        if (okLock) { p(c).edit().remove("fails").remove("untilE").remove("untilW").apply(); return Result.OK }
        if (okPanic) return Result.PANIC
        val fails = p(c).getInt("fails", 0) + 1
        val e = p(c).edit().putInt("fails", fails)
        if (fails >= 5) {
            val delay = minOf(30_000L shl minOf(fails - 5, 7), 3_600_000L)
            e.putLong("untilE", SystemClock.elapsedRealtime() + delay).putLong("untilW", System.currentTimeMillis() + delay)
                .putLong("boot", bootId(c))
        }
        e.apply()
        return Result.WRONG
    }

    // ---- lock screen background (image or video), set in Settings

    class Look(val path: String?, val video: Boolean, val opacity: Float, val blur: Float, val videoOn: Boolean)

    fun look(c: Context): Look {
        val sp = p(c)
        val path = sp.getString("bg_path", null)?.takeIf { File(it).exists() }
        return Look(path, sp.getBoolean("bg_video", false), sp.getFloat("bg_opacity", 0.8f), sp.getFloat("bg_blur", 0f), sp.getBoolean("bg_video_on", true))
    }

    fun saveLook(c: Context, opacity: Float, blur: Float, videoOn: Boolean) {
        p(c).edit().putFloat("bg_opacity", opacity).putFloat("bg_blur", blur).putBoolean("bg_video_on", videoOn).apply()
    }

    /** Copies the picked image / video into the app folder (a content uri may not stay readable). */
    fun setBackground(c: Context, uri: android.net.Uri): Boolean {
        return try {
            val mime = c.contentResolver.getType(uri).orEmpty()
            val video = mime.startsWith("video")
            if (!video && !mime.startsWith("image")) return false
            val ext = if (video) "mp4" else "img"
            val dir = File(c.filesDir, "lockbg").apply { mkdirs() }
            val out = File(dir, "bg_${System.currentTimeMillis()}.$ext")
            c.contentResolver.openInputStream(uri)?.use { i -> out.outputStream().use { o -> i.copyTo(o) } } ?: return false
            // the old picture goes only now, clearBackground() here also deleted the file just saved
            dir.listFiles()?.forEach { if (it != out) it.delete() }
            p(c).edit().putString("bg_path", out.absolutePath).putBoolean("bg_video", video).apply()
            true
        } catch (e: Exception) { false }
    }

    fun clearBackground(c: Context) {
        File(c.filesDir, "lockbg").listFiles()?.forEach { it.delete() }
        p(c).edit().remove("bg_path").remove("bg_video").apply()
    }

    // ---- state, shared by every activity of the app

    @Volatile var unlocked = false
    @Volatile var panicRunning = false
    private var started = 0
    private var lastLeave = 0L
    private val exempt = setOf("MainActivity", "CrashReportActivity")

    private fun refresh() {
        if (started == 0 && lastLeave != 0L && SystemClock.elapsedRealtime() - lastLeave > GRACE_MS) unlocked = false
    }

    private fun gate(a: Activity) {
        if (a::class.java.simpleName in exempt || !lockEnabled(a) || unlocked) return
        // a locked app must not be reachable through any other screen (deep links, notifications, shortcuts)
        a.startActivity(Intent(a, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        a.finish()
    }

    fun install(app: Application) {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) { refresh(); gate(a) }
            override fun onActivityStarted(a: Activity) { refresh(); started++; gate(a) }
            override fun onActivityStopped(a: Activity) { if (started > 0) started--; if (started == 0) lastLeave = SystemClock.elapsedRealtime() }
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            // a recreated activity needs its own lock screen, forget the one that died with the old activity
            override fun onActivityDestroyed(a: Activity) { if (overlay?.context === a) overlay = null }
        })
    }

    // ---- the lock screen on top of MainActivity

    private var overlay: View? = null

    fun onMainStart(a: ComponentActivity) {
        // a panic that was started and not finished (app killed in the middle) goes on
        if (File(a.filesDir, PENDING).exists()) { launchPhoenix(a, wipe = true); return }

        if (lockEnabled(a)) {
            a.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
            if (!unlocked && overlay == null) overlay = addCompose(a) { remove ->
                LockHost(
                    onUnlocked = { unlocked = true; remove(); overlay = null },
                    onPanic = { beginPanic(a) },
                )
            }
        } else {
            a.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }

        val done = File(a.filesDir, DONE)
        if (done.exists()) {
            done.delete()
            addCompose(a) { remove -> PanicNotice(onDismiss = remove) }
        }
    }

    private fun addCompose(a: ComponentActivity, content: @Composable (remove: () -> Unit) -> Unit): View {
        val root = a.findViewById<ViewGroup>(android.R.id.content)
        lateinit var v: ComposeView
        v = ComposeView(a).apply {
            elevation = 500f
            isClickable = true
            setContent { SparkyTheme { content { (v.parent as? ViewGroup)?.removeView(v) } } }
        }
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
        return v
    }

    // ---- panic: wipe everything, then start again as if the app was just installed

    private fun beginPanic(a: ComponentActivity) {
        panicRunning = true
        runCatching { File(a.filesDir, PENDING).writeText("1") }
        runCatching { (a as? MainActivity)?.stopForPanic() }
    }

    /** the fake progress screen reached 100 %: the process is killed, the data deleted, the app comes back by itself */
    fun finishPanic(a: Activity) = launchPhoenix(a, wipe = true)

    private fun launchPhoenix(a: Activity, wipe: Boolean) {
        a.startActivity(
            Intent(a, PhoenixActivity::class.java).putExtra("pid", Process.myPid()).putExtra("wipe", wipe)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        )
    }

    /** runs in the :phoenix process while the main process is dead, so nothing writes into the folders again */
    fun wipeEverything(c: Context) {
        File(c.applicationInfo.dataDir).listFiles()?.forEach { if (it.name != "lib") it.deleteRecursively() }
        (c.getExternalFilesDirs(null).toList() + c.externalCacheDirs.toList()).forEach { d ->
            d?.listFiles()?.forEach { it.deleteRecursively() }
        }
        c.filesDir.mkdirs()
        File(c.filesDir, DONE).writeText("1")
    }
}
