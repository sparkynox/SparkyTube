package dev.sparkynox.sparkytube.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.homefeed.HiddenVideos
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import kotlinx.coroutines.launch

/** Cards and the watch screen call this to open the ⋮ menu for a video. Provided by [AppHost]. */
val LocalOpenMenu = androidx.compose.runtime.staticCompositionLocalOf<(HomeFeedItem) -> Unit> { {} }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoMenuSheet(
    item: HomeFeedItem,
    nav: NavViewModel,
    onDownload: (HomeFeedItem) -> Unit,
    onDismiss: () -> Unit,
    onRemove: (() -> Unit)? = null,
    removeLabel: String = "Remove from list",
    onCloseList: (() -> Unit)? = null,
    closeListLabel: String = "Close Mix / Playlist",
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val openChannel = LocalOpenChannel.current
    val id = item.videoId
    var picking by remember { mutableStateOf(false) }
    var showAiReportDialog by remember { mutableStateOf(false) }

    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
    fun needLogin(): Boolean {
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            toast(dev.sparkynox.sparkytube.privacy.IncognitoMode.BLOCKED_TOAST)
            return true
        }
        if (Session.loggedIn) return false
        toast("Sign in first (Home tab)")
        return true
    }

    if (showAiReportDialog) {
        AlertDialog(
            onDismissRequest = { showAiReportDialog = false; onDismiss() },
            title = { Text("Reported AI slop") },
            text = {
                Text(
                    if (item.channelId != null)
                        "Hidden locally and channel link copied. Want to submit it to the community AiSList blocklist?"
                    else
                        "Hidden locally. Want to open AiSList to report it to the community blocklist?"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showAiReportDialog = false
                    onDismiss()
                    runCatching {
                        ctx.startActivity(
                            Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://aisloplist.com"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Text("Open AiSList") }
            },
            dismissButton = {
                TextButton(onClick = { showAiReportDialog = false; onDismiss() }) { Text("Done") }
            },
        )
        return
    }

    if (picking && id != null) {
        PlaylistPicker(id, onDone = { picking = false; onDismiss() }, onCancel = { picking = false })
        return
    }

    LunoSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(bottom = 24.dp)) {
            Column(Modifier.padding(horizontal = 24.dp, vertical = 6.dp)) {
                Text(
                    item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.channelName.isNotBlank()) {
                    Text(
                        item.channelName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
            androidx.compose.material3.HorizontalDivider(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )
            if (id != null || item.playlistId != null) {
                MenuRow(Icons.Filled.PlayArrow, "Play next") { nav.playNext(item); toast("Plays next"); onDismiss() }
                MenuRow(Icons.AutoMirrored.Filled.List, "Add to queue") { nav.addToQueue(item); toast("Added to queue"); onDismiss() }
            }
            if (id != null) {
                MenuRow(Icons.Filled.Add, "Save to playlist") { if (!needLogin()) picking = true }
                MenuRow(Icons.Filled.Refresh, "Save to Watch later") {
                    if (!needLogin()) {
                        onDismiss()
                        // the sheet is gone right after this, so its own scope would cancel the request
                        AppScope.scope.launch {
                            val ok = InnerTubeClient.addToPlaylist("WL", id)
                            toast(if (ok) "Saved to Watch later" else "Couldn't save")
                        }
                    }
                }
                MenuRow(Icons.Filled.KeyboardArrowDown, "Download") { onDismiss(); onDownload(item) }
                MenuRow(androidx.compose.ui.graphics.vector.ImageVector.vectorResource(dev.sparkynox.sparkytube.R.drawable.ic_image), "Save thumbnail") {
                    dev.sparkynox.sparkytube.download.ThumbnailDownloader.save(ctx, id, item.title)
                    onDismiss()
                }
            }
            val share = id ?: item.playlistId
            if (share != null) {
                MenuRow(Icons.Filled.Share, "Share") {
                    val url = if (id != null) "https://youtu.be/$id" else "https://www.youtube.com/playlist?list=$share"
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                    ctx.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    onDismiss()
                }
            }
            item.channelId?.let { ch ->
                MenuRow(Icons.Filled.Person, "Go to channel") { onDismiss(); openChannel(ch) }
            }
            if (onRemove != null) {
                MenuRow(Icons.Filled.Clear, removeLabel) {
                    onRemove()
                    onDismiss()
                }
            }
            if (onCloseList != null) {
                MenuRow(Icons.Filled.Clear, closeListLabel) {
                    onCloseList()
                    onDismiss()
                }
            }
            if (id != null) {
                MenuRow(Icons.Filled.Clear, "Not interested") {
                    HiddenVideos.hideVideo(ctx, id)
                    val token = item.feedbackToken
                    val sendAuth = Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
                    if (token != null && sendAuth) {
                        AppScope.scope.launch { InnerTubeClient.notInterested(token) }
                    } else if (sendAuth) {
                        dev.sparkynox.sparkytube.logs.LogRecorder.w("Feed", "not interested: no feedbackToken for $id (hidden locally)")
                    }
                    toast("Hidden from your feed")
                    onDismiss()
                }
            }
            if (item.channelId != null || item.channelName.isNotBlank()) {
                MenuRow(Icons.Filled.Clear, "Don't recommend channel") {
                    HiddenVideos.hideChannel(ctx, item.channelId.orEmpty(), item.channelName)
                    val token = item.dontRecommendToken
                    val sendAuth = Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled
                    if (token != null && sendAuth) {
                        AppScope.scope.launch { InnerTubeClient.dontRecommendChannel(token) }
                    } else if (sendAuth) {
                        dev.sparkynox.sparkytube.logs.LogRecorder.w("Feed", "don't recommend: no token for ${item.channelId ?: item.channelName} (hidden locally)")
                    }
                    toast("Channel hidden from your feed")
                    onDismiss()
                }
            }
            if (id != null) {
                MenuRow(Icons.Filled.Clear, "Report AI slop") {
                    HiddenVideos.hideVideo(ctx, id)
                    if (item.channelId != null || item.channelName.isNotBlank()) {
                        HiddenVideos.hideChannel(ctx, item.channelId.orEmpty(), item.channelName)
                    }
                    if (Session.loggedIn && !dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
                        item.feedbackToken?.let { t -> AppScope.scope.launch { InnerTubeClient.notInterested(t) } }
                        item.dontRecommendToken?.let { t -> AppScope.scope.launch { InnerTubeClient.dontRecommendChannel(t) } }
                    }
                    item.channelId?.let { ch ->
                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                        cm?.setPrimaryClip(
                            android.content.ClipData.newPlainText("YouTube channel", "https://www.youtube.com/channel/$ch")
                        )
                    }
                    dev.sparkynox.sparkytube.logs.LogRecorder.i(
                        "AiSlopList",
                        "reported AI slop: $id channel=${item.channelId ?: item.channelName}",
                    )
                    showAiReportDialog = true
                }
            }
            dev.sparkynox.sparkytube.plugins.api.PluginHooks.videoMenuActions().forEach { action ->
                MenuRow(Icons.Filled.Add, action.label) {
                    onDismiss()
                    try {
                        action.onClick(ctx, item)
                    } catch (t: Throwable) {
                        dev.sparkynox.sparkytube.logs.LogRecorder.w("PluginHooks", "menu action ${action.pluginId}/${action.id} threw", t)
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun PlaylistPicker(videoId: String, onDone: () -> Unit, onCancel: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf<List<InnerTubeClient.PlaylistOption>?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(videoId) { lists = InnerTubeClient.fetchPlaylistsFor(videoId) }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Save to playlist") },
        text = {
            val l = lists
            when {
                l == null -> LunoLoader()
                l.isEmpty() -> Text("No playlists found.")
                else -> LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                    items(l, key = { it.id }) { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                busy = true
                                // wait for YouTube's answer before closing, otherwise the scope dies with the dialog
                                scope.launch {
                                    val ok = InnerTubeClient.addToPlaylist(p.id, videoId)
                                    Toast.makeText(ctx, if (ok) "Added to ${p.title}" else "Couldn't add", Toast.LENGTH_SHORT).show()
                                    onDone()
                                }
                            }.padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(p.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (p.hasVideo) Text("Saved", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}
