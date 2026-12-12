package dev.sparkynox.sparkytube.privacy

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Process

// Lives in its own process (see the manifest). Kills the main process, optionally wipes the app data,
// and starts the app again. No UI, the screen is covered by the translucent theme.
class PhoenixActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pid = intent.getIntExtra("pid", -1)
        val wipe = intent.getBooleanExtra("wipe", false)
        Thread {
            if (pid > 0) Process.killProcess(pid)
            Thread.sleep(700)
            if (wipe) try { Privacy.wipeEverything(this) } catch (_: Throwable) { }
            val again = packageManager.getLaunchIntentForPackage(packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            runOnUiThread {
                if (again != null) startActivity(again)
                finish()
                Process.killProcess(Process.myPid())
            }
        }.start()
    }
}
