package dev.sparkynox.sparkytube.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import dev.sparkynox.sparkytube.notifications.NotificationItem
import dev.sparkynox.sparkytube.notifications.YtNotifications
import dev.sparkynox.sparkytube.privacy.IncognitoMode
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsSheet(
    onOpenVideo: (videoId: String, title: String) -> Unit,
    onRequestPermission: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme
    var items by remember { mutableStateOf<List<NotificationItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) { YtNotifications.ensureLoaded(ctx) }

    fun load() {
        if (IncognitoMode.enabled || !Session.loggedIn) {
            items = emptyList()
            error = null
            return
        }
        loading = true
        error = null
        scope.launch {
            YtNotifications.fetchInbox(ctx)
                .onSuccess { items = it }
                .onFailure { error = it.message ?: "Couldn't load notifications" }
            loading = false
        }
    }

    LaunchedEffect(Session.loggedIn, IncognitoMode.enabled) { load() }

    LunoSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().heightIn(max = 560.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Notifications",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                if (items.any { it.unread }) {
                    TextButton(onClick = {
                        YtNotifications.markAllRead(ctx, items)
                        items = items.map { it.copy(unread = false) }
                    }) { Text("Mark read") }
                }
                IconButton(onClick = { load() }) {
                    Icon(Icons.Filled.Refresh, contentDescription = "Refresh")
                }
            }

            // Background polling toggle & interval chips inside Inbox (Quick Actions also has the direct toggle)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val alertsOn = YtNotifications.alertsEnabled
                FilterChip(
                    selected = alertsOn,
                    onClick = {
                        val on = YtNotifications.toggleAlerts(ctx)
                        if (on) onRequestPermission()
                        Toast.makeText(
                            ctx,
                            if (on) "YT Alerts ON (every ${YtNotifications.intervalMinutes}m)" else "YT Alerts OFF",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    label = { Text(if (alertsOn) "Alerts ON" else "Alerts OFF") },
                )
                if (alertsOn) {
                    for (min in listOf(15, 30, 60)) {
                        FilterChip(
                            selected = YtNotifications.intervalMinutes == min,
                            onClick = { YtNotifications.setInterval(ctx, min) },
                            label = { Text(if (min == 60) "1h" else "${min}m") },
                        )
                    }
                }
            }

            HorizontalDivider(Modifier.padding(top = 6.dp), color = cs.outlineVariant.copy(alpha = 0.5f))

            when {
                IncognitoMode.enabled -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Paused in Incognito Mode", color = cs.onSurfaceVariant)
                }
                !Session.loggedIn -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("Sign in on the Home tab to see your YouTube notifications.", color = cs.onSurfaceVariant)
                }
                loading && items.isEmpty() -> Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp))
                }
                error != null && items.isEmpty() -> Column(
                    Modifier.fillMaxWidth().padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(error!!, color = cs.error)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { load() }) { Text("Retry") }
                }
                items.isEmpty() -> Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                    Text("No notifications yet", color = cs.onSurfaceVariant)
                }
                else -> LazyColumn(
                    contentPadding = PaddingValues(vertical = 8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(items, key = { it.id }) { item ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    YtNotifications.markRead(ctx, item.id)
                                    items = items.map { if (it.id == item.id) it.copy(unread = false) else it }
                                    onDismiss()
                                    if (!item.videoId.isNullOrBlank()) {
                                        onOpenVideo(item.videoId, item.title)
                                    }
                                }
                                .background(if (item.unread) cs.primaryContainer.copy(alpha = 0.16f) else androidx.compose.ui.graphics.Color.Transparent)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(8.dp)) {
                                if (item.unread) {
                                    Box(Modifier.size(7.dp).clip(CircleShape).background(cs.primary).align(Alignment.Center))
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            AsyncImage(
                                model = item.avatarUrl,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.size(36.dp).clip(CircleShape).background(cs.surfaceContainerHigh),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    item.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (item.unread) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (item.timeText.isNotBlank()) {
                                    Text(
                                        item.timeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                    )
                                }
                            }
                            if (!item.thumbUrl.isNullOrBlank()) {
                                Spacer(Modifier.width(10.dp))
                                AsyncImage(
                                    model = item.thumbUrl,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.size(width = 76.dp, height = 44.dp).clip(RoundedCornerShape(8.dp)).background(cs.surfaceContainerHigh),
                                )
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
    }
}
