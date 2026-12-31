package dev.sparkynox.sparkytube.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.sparkynox.sparkytube.MainActivity
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.net.SharedHttp
import dev.sparkynox.sparkytube.privacy.IncognitoMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class NotificationItem(
    val id: String,
    val title: String,
    val timeText: String,
    val thumbUrl: String?,
    val avatarUrl: String?,
    val videoId: String?,
    val channelId: String?,
    val unread: Boolean,
)

/**
 * YouTube Inbox + optional background polling notifications via WorkManager.
 * Strictly disabled in Incognito Mode or when signed out.
 */
object YtNotifications {

    private const val TAG = "YtNotif"
    private const val PREFS = "sparky_yt_notif"
    private const val KEY_ENABLED = "alerts_enabled"
    private const val KEY_INTERVAL = "interval_minutes"
    private const val KEY_SEEN = "seen_ids"
    private const val KEY_SEEDED = "seen_seeded"
    private const val WORK_NAME = "sparky_yt_notif_poll"
    private const val CHANNEL_ID = "sparkytube_yt_inbox"
    const val EXTRA_VIDEO_ID = "dev.sparkynox.sparkytube.EXTRA_YT_NOTIF_VIDEO_ID"
    const val EXTRA_TITLE = "dev.sparkynox.sparkytube.EXTRA_YT_NOTIF_TITLE"
    const val EXTRA_OPEN_INBOX = "dev.sparkynox.sparkytube.EXTRA_YT_OPEN_INBOX"

    var alertsEnabled by mutableStateOf(false)
        private set
    var intervalMinutes by mutableIntStateOf(30)
        private set
    var unseenCount by mutableIntStateOf(0)
        private set

    @Volatile private var loaded = false

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ensureLoaded(ctx: Context) {
        if (loaded) return
        val p = prefs(ctx)
        alertsEnabled = p.getBoolean(KEY_ENABLED, false)
        intervalMinutes = p.getInt(KEY_INTERVAL, 30).coerceIn(15, 60)
        loaded = true
    }

    fun isEnabled(ctx: Context): Boolean {
        ensureLoaded(ctx)
        return alertsEnabled
    }

    fun toggleAlerts(ctx: Context): Boolean {
        ensureLoaded(ctx)
        val next = !alertsEnabled
        alertsEnabled = next
        prefs(ctx).edit().putBoolean(KEY_ENABLED, next).apply()
        if (next) schedule(ctx, intervalMinutes) else cancel(ctx)
        return next
    }

    fun setInterval(ctx: Context, minutes: Int) {
        ensureLoaded(ctx)
        val clamped = minutes.coerceIn(15, 60)
        intervalMinutes = clamped
        prefs(ctx).edit().putInt(KEY_INTERVAL, clamped).apply()
        if (alertsEnabled) schedule(ctx, clamped)
    }

    fun scheduleIfEnabled(ctx: Context) {
        ensureLoaded(ctx)
        if (alertsEnabled) schedule(ctx, intervalMinutes)
    }

    fun schedule(ctx: Context, minutes: Int = 30) {
        val req = PeriodicWorkRequestBuilder<YtNotificationWorker>(minutes.coerceAtLeast(15).toLong(), TimeUnit.MINUTES)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(ctx.applicationContext)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
        LogRecorder.i(TAG, "scheduled background check every ${minutes.coerceAtLeast(15)}m")
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx.applicationContext).cancelUniqueWork(WORK_NAME)
        LogRecorder.i(TAG, "cancelled background check")
    }

    private fun seenIds(ctx: Context): LinkedHashSet<String> {
        val raw = prefs(ctx).getString(KEY_SEEN, "").orEmpty()
        return LinkedHashSet(raw.split('\n').filter { it.isNotBlank() })
    }

    private fun saveSeen(ctx: Context, ids: LinkedHashSet<String>, seeded: Boolean = true) {
        val trimmed = ids.toList().takeLast(120).joinToString("\n")
        prefs(ctx).edit().putString(KEY_SEEN, trimmed).putBoolean(KEY_SEEDED, seeded).apply()
    }

    fun markRead(ctx: Context, id: String) {
        if (id.isBlank()) return
        val seen = seenIds(ctx)
        seen.add(id)
        saveSeen(ctx, seen)
        unseenCount = (unseenCount - 1).coerceAtLeast(0)
    }

    fun markAllRead(ctx: Context, items: List<NotificationItem>) {
        val seen = seenIds(ctx)
        for (i in items) seen.add(i.id)
        saveSeen(ctx, seen)
        unseenCount = 0
    }

    suspend fun refreshUnseenCount(ctx: Context): Int = withContext(Dispatchers.IO) {
        if (!Session.loggedIn || IncognitoMode.enabled) {
            unseenCount = 0
            return@withContext 0
        }
        try {
            val root = InnerTubeClient.post("notification/get_unseen_count", JSONObject())
            val count = findInt(root, "unseenCount") ?: 0
            unseenCount = count.coerceAtLeast(0)
            unseenCount
        } catch (e: Exception) {
            LogRecorder.d(TAG, "unseen count skipped: ${e.javaClass.simpleName}")
            unseenCount
        }
    }

    suspend fun fetchInbox(ctx: Context): Result<List<NotificationItem>> = withContext(Dispatchers.IO) {
        if (IncognitoMode.enabled) return@withContext Result.success(emptyList())
        if (!Session.loggedIn) return@withContext Result.failure(IllegalStateException("Sign in on Home tab first"))
        try {
            val body = JSONObject().put("notificationsMenuRequestType", "NOTIFICATIONS_MENU_REQUEST_TYPE_INBOX")
            val root = InnerTubeClient.post("notification/get_notification_menu", body)
            val seen = seenIds(ctx)
            val out = ArrayList<NotificationItem>()
            fun walk(n: Any?) {
                when (n) {
                    is JSONObject -> {
                        n.optJSONObject("notificationRenderer")?.let { r -> parseRenderer(r, seen)?.let(out::add) }
                        n.keys().forEach { walk(n.opt(it)) }
                    }
                    is JSONArray -> for (i in 0 until n.length()) walk(n.opt(i))
                }
            }
            walk(root)
            val dedup = out.distinctBy { it.id }
            unseenCount = dedup.count { it.unread }
            LogRecorder.d(TAG, "inbox: ${dedup.size} items ($unseenCount unread)")
            Result.success(dedup)
        } catch (e: Exception) {
            LogRecorder.w(TAG, "inbox fetch failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun parseRenderer(r: JSONObject, seen: Set<String>): NotificationItem? {
        val msg = readText(r.optJSONObject("shortMessage")) ?: return null
        val time = readText(r.optJSONObject("sentTimeText")).orEmpty()
        val nav = r.optJSONObject("navigationEndpoint")
        val videoId = nav?.optJSONObject("watchEndpoint")?.optString("videoId")?.takeIf { it.isNotBlank() }
        val channelId = nav?.optJSONObject("browseEndpoint")?.optString("browseId")?.takeIf { it.isNotBlank() }
        val rawId = r.optString("notificationId").takeIf { it.isNotBlank() }
            ?: "${videoId.orEmpty()}_${msg.hashCode()}"
        val thumbUrl = lastThumb(r.optJSONObject("videoThumbnail")?.optJSONArray("thumbnails"))
            ?: videoId?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" }
        val avatarUrl = lastThumb(r.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
        val ytRead = r.optBoolean("read", false)
        return NotificationItem(
            id = rawId,
            title = msg,
            timeText = time,
            thumbUrl = thumbUrl,
            avatarUrl = avatarUrl,
            videoId = videoId,
            channelId = channelId,
            unread = !ytRead && rawId !in seen,
        )
    }

    private fun readText(o: JSONObject?): String? {
        if (o == null) return null
        o.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun lastThumb(arr: JSONArray?): String? {
        if (arr == null || arr.length() == 0) return null
        val raw = arr.optJSONObject(arr.length() - 1)?.optString("url").orEmpty()
        if (raw.isBlank()) return null
        return if (raw.startsWith("//")) "https:$raw" else raw
    }

    private fun findInt(node: Any?, key: String): Int? {
        when (node) {
            is JSONObject -> {
                if (node.has(key) && node.opt(key) is Number) return node.optInt(key)
                node.keys().forEach { k -> findInt(node.opt(k), key)?.let { return it } }
            }
            is JSONArray -> for (i in 0 until node.length()) findInt(node.opt(i), key)?.let { return it }
        }
        return null
    }

    internal fun pollAndNotify(ctx: Context, items: List<NotificationItem>) {
        val p = prefs(ctx)
        val seen = seenIds(ctx)
        val seeded = p.getBoolean(KEY_SEEDED, false)
        if (!seeded) {
            // Seed existing notifications on first enable so we never flood the shade with old items.
            for (i in items) seen.add(i.id)
            saveSeen(ctx, seen, seeded = true)
            return
        }
        val fresh = items.filter { it.unread && it.id !in seen }
        if (fresh.isEmpty()) return
        ensureChannel(ctx)
        // Post at most 3 newest alerts per cycle to stay clean.
        for (item in fresh.take(3)) {
            postSystemNotification(ctx, item)
        }
        for (item in fresh) seen.add(item.id)
        saveSeen(ctx, seen, seeded = true)
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "YouTube Notifications",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "New uploads, replies, and YouTube inbox alerts"
            }
            ctx.getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun postSystemNotification(ctx: Context, item: NotificationItem) {
        try {
            val nm = NotificationManagerCompat.from(ctx)
            if (!nm.areNotificationsEnabled()) return
            val open = Intent(ctx, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                if (!item.videoId.isNullOrBlank()) {
                    putExtra(EXTRA_VIDEO_ID, item.videoId)
                    putExtra(EXTRA_TITLE, item.title)
                } else {
                    putExtra(EXTRA_OPEN_INBOX, true)
                }
            }
            val pi = PendingIntent.getActivity(
                ctx,
                item.id.hashCode(),
                open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val thumb = item.thumbUrl?.let { fetchBitmap(it) }
            val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("YouTube")
                .setContentText(item.title)
                .setSubText(item.timeText.ifBlank { null })
                .setAutoCancel(true)
                .setContentIntent(pi)
            if (thumb != null) {
                b.setLargeIcon(thumb)
                b.setStyle(NotificationCompat.BigPictureStyle().bigPicture(thumb).bigLargeIcon(null as Bitmap?).setSummaryText(item.title))
            } else {
                b.setStyle(NotificationCompat.BigTextStyle().bigText(item.title))
            }
            nm.notify(4000 + (item.id.hashCode() and 0x0FFF), b.build())
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    private fun fetchBitmap(url: String): Bitmap? = try {
        SharedHttp.base.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            r.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
        }
    } catch (_: Throwable) {
        null
    }
}

class YtNotificationWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!YtNotifications.isEnabled(applicationContext)) return Result.success()
        if (!Session.loggedIn || IncognitoMode.enabled) return Result.success()
        val fetched = YtNotifications.fetchInbox(applicationContext)
        fetched.getOrNull()?.let { YtNotifications.pollAndNotify(applicationContext, it) }
        return if (fetched.isSuccess) Result.success() else Result.retry()
    }
}
