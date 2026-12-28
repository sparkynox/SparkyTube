package dev.sparkynox.sparkytube.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import dev.sparkynox.sparkytube.MainActivity
import dev.sparkynox.sparkytube.net.SharedHttp
import okhttp3.Request
import java.util.concurrent.atomic.AtomicInteger

// Keeps the playback notification alive with the upcoming video's title and thumbnail while the next
// stream is resolving. Uses the same ID/channel as Media3 so Media3 seamlessly replaces it with the
// full MediaStyle notification once prepare()/play() takes over.
object LoadingNotification {

    private val ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
    private val CHANNEL = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID
    private val seq = AtomicInteger(0)

    fun show(ctx: Context, title: String, videoId: String? = null, isNext: Boolean = false) {
        val mySeq = seq.incrementAndGet()
        val app = ctx.applicationContext
        val cleanTitle = title.ifBlank { if (isNext) "Loading next video…" else "SparkyTube" }
        val status = if (isNext) "Up next · Loading…" else "Loading…"
        post(app, cleanTitle, status, artwork = null)

        if (!videoId.isNullOrBlank()) {
            Thread({
                val bmp = fetchThumb(videoId) ?: return@Thread
                if (seq.get() != mySeq) return@Thread
                post(app, cleanTitle, status, artwork = bmp)
            }, "notif-thumb").apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Stops any late async thumbnail update from overwriting Media3's active notification. */
    fun clearPendingUpdate() {
        seq.incrementAndGet()
    }

    fun cancel(ctx: Context) {
        seq.incrementAndGet()
        try { NotificationManagerCompat.from(ctx).cancel(ID) } catch (_: Exception) { }
    }

    private fun post(ctx: Context, title: String, status: String, artwork: Bitmap?) {
        try {
            val nm = NotificationManagerCompat.from(ctx)
            if (!nm.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= 26) {
                val sys = ctx.getSystemService(NotificationManager::class.java)
                if (sys.getNotificationChannel(CHANNEL) == null) {
                    sys.createNotificationChannel(NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW))
                }
            }
            val open = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(androidx.media3.session.R.drawable.media3_notification_small_icon)
                .setContentTitle(title)
                .setContentText(status)
                .setLargeIcon(artwork)
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                // Generous safety net only if the process dies mid-resolve; Media3 replaces this ID with no timeout.
                .setTimeoutAfter(180_000)
                .build()
            nm.notify(ID, n)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun fetchThumb(videoId: String): Bitmap? = try {
        val req = Request.Builder().url("https://i.ytimg.com/vi/$videoId/hqdefault.jpg").build()
        SharedHttp.base.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            resp.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
        }
    } catch (_: Throwable) {
        null
    }
}
