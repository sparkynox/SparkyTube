package dev.sparkynox.sparkytube.privacy

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sqrt

// App lock (phone's own screen lock) and panic mode (shake to close everything)
object Privacy {

    private const val PREFS = "sparkytube_privacy"
    private const val GRACE_MS = 15_000L

    fun lockEnabled(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("lock", false)
    fun setLockEnabled(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("lock", on).apply()
    fun panicEnabled(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("panic", false)
    fun setPanicEnabled(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("panic", on).apply()

    private var stoppedAt = 0L
    private var unlocked = false
    private var prompting = false
    private var cover: View? = null

    fun deviceHasLock(c: Context) = c.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    fun onStart(a: Activity, launch: (Intent) -> Unit) {
        if (!lockEnabled(a)) {
            a.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            removeCover()
            return
        }
        // blank in the recents screen too
        a.window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        if (prompting) return
        val away = SystemClock.elapsedRealtime() - stoppedAt
        if (!unlocked || away > GRACE_MS) {
            unlocked = false
            showCover(a, launch)
            prompt(a, launch)
        }
    }

    fun onStop() {
        stoppedAt = SystemClock.elapsedRealtime()
    }

    fun lockNow() {
        unlocked = false
        stoppedAt = 0L
    }

    fun onResult(ok: Boolean) {
        prompting = false
        if (ok) {
            unlocked = true
            removeCover()
        }
    }

    private fun prompt(a: Activity, launch: (Intent) -> Unit) {
        val km = a.getSystemService(KeyguardManager::class.java)
        // no screen lock set on the phone: nothing to ask for
        if (km == null || !km.isDeviceSecure) { onResult(true); return }
        val i = km.createConfirmDeviceCredentialIntent("SparkyTube", "Unlock to continue")
        if (i == null) { onResult(true); return }
        prompting = true
        launch(i)
    }

    private fun showCover(a: Activity, launch: (Intent) -> Unit) {
        if (cover != null) return
        val root = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        val d = a.resources.displayMetrics.density
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xFF000000.toInt())
            isClickable = true
            isFocusable = true
            elevation = 100f * d
        }
        box.addView(TextView(a).apply {
            text = "SparkyTube is locked"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 18f
        })
        box.addView(Button(a).apply {
            text = "Unlock"
            setOnClickListener { if (!prompting) prompt(a, launch) }
        })
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        cover = box
    }

    private fun removeCover() {
        val v = cover ?: return
        (v.parent as? ViewGroup)?.removeView(v)
        cover = null
    }

    // ---- panic: shake the phone 3 times

    private var sensors: SensorManager? = null
    private var listener: SensorEventListener? = null

    fun onResume(a: Activity, onPanic: () -> Unit) {
        if (!panicEnabled(a) || listener != null) return
        val sm = a.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val hits = ArrayList<Long>()
        var lastFire = 0L
        val l = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val g = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) / SensorManager.GRAVITY_EARTH
                if (g < 2.6f) return
                val now = SystemClock.elapsedRealtime()
                if (hits.isNotEmpty() && now - hits.last() < 150) return
                hits.add(now)
                hits.removeAll { now - it > 1500 }
                if (hits.size >= 3 && now - lastFire > 3000) {
                    lastFire = now
                    hits.clear()
                    onPanic()
                }
            }
            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        sm.registerListener(l, acc, SensorManager.SENSOR_DELAY_GAME)
        sensors = sm
        listener = l
    }

    fun onPause() {
        listener?.let { sensors?.unregisterListener(it) }
        listener = null
    }
}
