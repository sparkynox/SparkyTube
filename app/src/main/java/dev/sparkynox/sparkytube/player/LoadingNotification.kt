package dev.sparkynox.sparkytube.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.media3.session.DefaultMediaNotificationProvider
import dev.sparkynox.sparkytube.MainActivity

// Media3 drops the playback notification while there is nothing to play (video ended, new one still resolving).
// This posts a "Loading..." one under the same id and channel in that gap, Media3 replaces it as soon as the video plays.
object LoadingNotification {

    private val ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
    private val CHANNEL = DefaultMediaNotificationProvider.DEFAULT_CHANNEL_ID

    fun show(ctx: Context, title: String) {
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
                .setContentTitle(title.ifBlank { "SparkyTube" })
                .setContentText("Loading...")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                // never stuck if the app dies while loading
                .setTimeoutAfter(45_000)
                .build()
            nm.notify(ID, n)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    fun cancel(ctx: Context) {
        try { NotificationManagerCompat.from(ctx).cancel(ID) } catch (_: Exception) { }
    }
}
