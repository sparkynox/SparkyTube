package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.height
import dev.sparkynox.sparkytube.lunokit.ambient.ambientGlow
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.togetherWith
import dev.sparkynox.sparkytube.lunokit.glass.GlassBackdrop
import dev.sparkynox.sparkytube.lunokit.glass.LunoGlass
import dev.sparkynox.sparkytube.lunokit.glass.panelBorder
import dev.sparkynox.sparkytube.lunokit.glass.panelColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import coil.compose.AsyncImage
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import dev.sparkynox.sparkytube.auth.Session
import dev.sparkynox.sparkytube.homefeed.HiddenVideos
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import kotlinx.coroutines.launch
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem

private data class QueueMenuTarget(val item: HomeFeedItem, val fromUserQueue: Boolean)

/**
 * Everything under the player while a video is open: title, channel, description, up next.
 * The player itself is the existing ExoPlayer view drawn on top of the first 220dp of the screen.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun WatchScreen(
    nav: NavViewModel,
    onOpen: (HomeFeedItem) -> Unit,
    onMore: (HomeFeedItem) -> Unit,
    onDownload: (HomeFeedItem) -> Unit = onMore,
) {
    val info = nav.watchInfo
    val openChannel = LocalOpenChannel.current
    val openMenu = LocalOpenMenu.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val uiPrefs = dev.sparkynox.sparkytube.settings.UiPrefs
    fun tapHaptic() {
        if (uiPrefs.haptics) haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
    }
    // the phone can turn window blur off at any time (battery saver), so look again for every video
    LaunchedEffect(nav.watchId) { LunoGlass.refresh(ctx); HiddenVideos.init(ctx) }
    // Stored in NavViewModel so Like/Dislike/Subscribe glow persists across mini-player minimize/restore.
    val curWatchId = nav.watchId
    val reaction = curWatchId?.let { nav.reactionOverrides[it] } ?: (info?.likeStatus ?: 0)
    val rydOn = remember { dev.sparkynox.sparkytube.settings.SettingsPrefs.isDislikeCountEnabled(ctx) }
    var votes by remember(nav.watchId) { mutableStateOf<ReturnYouTubeDislike.Votes?>(null) }
    LaunchedEffect(nav.watchId) {
        val id = nav.watchId
        if (rydOn && id != null) votes = ReturnYouTubeDislike.get(id)
    }
    // the subscriptions list is the fallback when the watch page doesn't say
    LaunchedEffect(nav.watchId) { if (Session.loggedIn) nav.loadSubChannels() }
    val inSubList = info?.channelId?.let { id -> nav.subChannels.any { it.id == id } } ?: false
    val subscribed = info?.channelId?.let { nav.subscribedOverrides[it] } ?: ((info?.subscribed ?: false) || inSubList)
    fun needLogin(): Boolean {
        if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
            Toast.makeText(ctx, dev.sparkynox.sparkytube.privacy.IncognitoMode.BLOCKED_TOAST, Toast.LENGTH_SHORT).show()
            return true
        }
        if (Session.loggedIn) return false
        Toast.makeText(ctx, "Sign in first (Home tab)", Toast.LENGTH_SHORT).show()
        return true
    }
    var expanded by remember(nav.watchId) { mutableStateOf(false) }
    var showComments by remember(nav.watchId) { mutableStateOf(false) }
    var showAbout by remember(nav.watchId) { mutableStateOf(false) }
    var showTranscript by remember(nav.watchId) { mutableStateOf(false) }
    var queueMenuTarget by remember { mutableStateOf<QueueMenuTarget?>(null) }
    // the Playlist / Mix list under the player can be folded away with a tap on its title (it stays folded for the next videos)
    var queueCollapsed by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val nearEnd by remember {
        androidx.compose.runtime.derivedStateOf {
            val last = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= list.layoutInfo.totalItemsCount - 4
        }
    }
    LaunchedEffect(nearEnd, nav.related.size) { if (nearEnd && nav.related.isNotEmpty()) nav.loadMoreRelated() }

    Surface(
        Modifier.fillMaxSize().graphicsLayer {
            // gone by the time the video is 60% of the way into the bar
            alpha = (1f - nav.watchDrag * 1.6f).coerceAtLeast(0f)
            translationY = nav.watchDrag * 36f
        },
        color = if (LunoGlass.active) Color.Transparent else MaterialTheme.colorScheme.background,
    ) {
        androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
        GlassBackdrop(nav.watchId)
        // the live glow from the playing video, behind the player and the page
        dev.sparkynox.sparkytube.lunokit.ambient.LiveAmbient(Modifier.align(Alignment.TopStart))
        // the real player is a native view drawn over the top 220dp, this only shows while the next video is still loading
        if (!nav.playerReady && nav.watchId != null) {
            androidx.compose.foundation.layout.Box(
                Modifier.fillMaxWidth().height(220.dp),
                contentAlignment = Alignment.Center,
            ) {
                AsyncImage(
                    model = "https://i.ytimg.com/vi/${nav.watchId}/mqdefault.jpg",
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                LunoLoader(color = androidx.compose.ui.graphics.Color.White)
            }
        }
        LazyColumn(
            state = list,
            // the first 220dp belong to the ExoPlayer view that MainActivity draws above this
            modifier = Modifier.fillMaxSize()
                .then(if (dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs.enabled) Modifier else Modifier.ambientGlow(nav.watchId))
                .padding(top = 220.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item(key = "title") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    if (nav.watchLive) Text(
                        "\u25CF LIVE", color = Color.White, style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFE62117)).padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                    val deArrowTitle by androidx.compose.runtime.produceState<String?>(
                        initialValue = dev.sparkynox.sparkytube.sponsorblock.DeArrow.peek(nav.watchId)?.title,
                        key1 = nav.watchId,
                    ) {
                        if (value == null && nav.watchId != null) {
                            value = dev.sparkynox.sparkytube.sponsorblock.DeArrow.fetch(ctx, nav.watchId)?.title
                        }
                    }
                    Text(
                        deArrowTitle ?: info?.title ?: nav.watchTitle,
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { expanded = !expanded },
                    )
                    info?.meta?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            if (info == null) item(key = "loading") {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }

            if (info?.channelName != null) item(key = "channel") {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val cid = info.channelId
                    val tap = if (cid != null) Modifier.clickable { openChannel(cid) } else Modifier
                    Avatar(info.channelAvatar, info.channelName, 40, tap)
                    Column(Modifier.padding(start = 12.dp).weight(1f).then(tap)) {
                        Text(
                            info.channelName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        info.subscribers?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val cid2 = info.channelId
                    if (cid2 != null) {
                        val onSub: () -> Unit = {
                            if (!needLogin()) {
                                tapHaptic()
                                val target = !subscribed
                                nav.subscribedOverrides[cid2] = target
                                scope.launch {
                                    val ok = if (target) InnerTubeClient.subscribe(cid2) else InnerTubeClient.unsubscribe(cid2)
                                    if (!ok) {
                                        nav.subscribedOverrides[cid2] = !target
                                        Toast.makeText(ctx, "Couldn't update subscription", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                        androidx.compose.animation.AnimatedContent(
                            targetState = subscribed,
                            transitionSpec = {
                                (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) +
                                    androidx.compose.animation.scaleIn(initialScale = 0.85f)) togetherWith
                                    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120))
                            },
                            label = "subscribe",
                        ) { sub ->
                            if (sub) {
                                OutlinedButton(
                                    onClick = onSub,
                                    border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                                ) { Text("Subscribed", color = MaterialTheme.colorScheme.primary) }
                            } else {
                                Button(onClick = onSub) { Text("Subscribe") }
                            }
                        }
                    }
                }
            }

            val watchPluginSlots = dev.sparkynox.sparkytube.plugins.api.PluginHooks.uiSlots("watch_below_player")
            if (watchPluginSlots.isNotEmpty()) {
                items(watchPluginSlots, key = { "plugin-watch-${it.pluginId}-${it.id}" }) { slot ->
                    slot.content(ctx)
                }
            }

            item(key = "actions") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val vid = nav.watchId
                        val likeBtn: @Composable (String, Boolean, Int, () -> Unit) -> Unit = { label, on, iconRes, click ->
                            androidx.compose.animation.AnimatedContent(
                                targetState = on,
                                transitionSpec = {
                                    (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)) +
                                        androidx.compose.animation.scaleIn(initialScale = 0.78f)) togetherWith
                                        androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(100))
                                },
                                label = "react-$label",
                            ) { isOn ->
                                if (isOn) {
                                    Button(
                                        onClick = click,
                                        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.95f)),
                                        elevation = ButtonDefaults.buttonElevation(defaultElevation = 6.dp),
                                    ) { ActionContent(iconRes, label) }
                                } else {
                                    FilledTonalButton(onClick = click) { ActionContent(iconRes, label) }
                                }
                            }
                        }
                        val ytLikes = info?.likeCount?.takeIf { it.isNotBlank() && it != "0" }
                        val rydLikes = votes?.likes?.takeIf { it > 0L }
                        val rydRawLikes = votes?.rawLikes?.takeIf { it > 0L }
                        val likeCountLabel = when {
                            rydLikes != null -> ReturnYouTubeDislike.compact(rydLikes)
                            ytLikes != null -> ytLikes
                            rydRawLikes != null -> ReturnYouTubeDislike.compact(rydRawLikes)
                            else -> null
                        }
                        val likeText = likeCountLabel?.let { "Like · $it" } ?: "Like"
                        likeBtn(likeText, reaction == 1, dev.sparkynox.sparkytube.R.drawable.ic_thumb_up) {
                            if (vid != null && !needLogin()) {
                                tapHaptic()
                                val prev = reaction
                                val next = if (prev == 1) 0 else 1
                                nav.reactionOverrides[vid] = next
                                scope.launch {
                                    val ok = if (prev == 1) InnerTubeClient.removeLike(vid) else InnerTubeClient.like(vid)
                                    if (!ok) nav.reactionOverrides[vid] = prev
                                }
                            }
                        }
                        val dislikeLabel = votes?.displayDislikes?.takeIf { it > 0L }?.let { " · " + ReturnYouTubeDislike.compact(it) }.orEmpty()
                        likeBtn("Dislike$dislikeLabel", reaction == 2, dev.sparkynox.sparkytube.R.drawable.ic_thumb_down) {
                            if (vid != null && !needLogin()) {
                                tapHaptic()
                                val prev = reaction
                                val next = if (prev == 2) 0 else 2
                                nav.reactionOverrides[vid] = next
                                scope.launch {
                                    val ok = if (prev == 2) InnerTubeClient.removeLike(vid) else InnerTubeClient.dislike(vid)
                                    if (!ok) nav.reactionOverrides[vid] = prev
                                }
                            }
                        }
                        FilledTonalButton(onClick = { showTranscript = true }) {
                            ActionContent(android.R.drawable.ic_menu_sort_by_size, "Transcript")
                        }
                        FilledTonalButton(onClick = {
                            if (vid != null) {
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, "https://youtu.be/$vid")
                                ctx.startActivity(Intent.createChooser(send, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }) { ActionContent(dev.sparkynox.sparkytube.R.drawable.ic_share, "Share") }
                        FilledTonalButton(onClick = { showAbout = true }) {
                            androidx.compose.material3.Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                            androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                            Text("About")
                        }
                        FilledTonalButton(onClick = {
                            if (vid != null) openMenu(
                                dev.sparkynox.sparkytube.homefeed.HomeFeedItem(
                                    videoId = vid, playlistId = null,
                                    title = info?.title ?: nav.watchTitle,
                                    channelName = info?.channelName ?: "",
                                    thumbnailUrl = "https://i.ytimg.com/vi/$vid/hqdefault.jpg",
                                    channelAvatarUrl = info?.channelAvatar,
                                    durationText = "", viewCountText = "",
                                    channelId = info?.channelId,
                                )
                            )
                        }) { ActionContent(dev.sparkynox.sparkytube.R.drawable.ic_more, "More") }
                    }
                    // RYD Like / Dislike glowing ratio bar
                    val v = votes
                    val likesNum = v?.displayLikes ?: 0L
                    val dislikesNum = v?.displayDislikes ?: 0L
                    val totalVotes = likesNum + dislikesNum
                    if (v != null && totalVotes > 0L) {
                        val ratio = (likesNum.toFloat() / totalVotes.toFloat()).coerceIn(0f, 1f)
                        val pct = (ratio * 100f).toInt()
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            androidx.compose.foundation.layout.Box(
                                Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(50))
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                            ) {
                                androidx.compose.foundation.layout.Box(
                                    Modifier.fillMaxWidth(ratio).height(4.dp).clip(RoundedCornerShape(50))
                                        .background(
                                            androidx.compose.ui.graphics.Brush.horizontalGradient(
                                                listOf(Color(0xFF34C759), MaterialTheme.colorScheme.primary)
                                            )
                                        ),
                                )
                            }
                            Text(
                                "$pct% liked",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            if (nav.watchId != null && !uiPrefs.hideComments && dev.sparkynox.sparkytube.plugins.api.PluginHooks.isFeatureEnabled("comments")) item(key = "comments") {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(16.dp)).clickable { showComments = true },
                    shape = RoundedCornerShape(16.dp),
                    color = panelColor(MaterialTheme.colorScheme.surfaceContainerHigh),
                    border = panelBorder(),
                ) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Icon(
                            androidx.compose.ui.res.painterResource(dev.sparkynox.sparkytube.R.drawable.ic_comment), null,
                            Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Column(Modifier.padding(start = 12.dp)) {
                            Text(
                                info?.commentCount?.let { "Comments · $it" } ?: "Comments",
                                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            )
                            Text("Tap to read what people are saying", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            if (!info?.description.isNullOrBlank()) item(key = "description") {
                val descText = info?.description.orEmpty()
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .then(if (!expanded) Modifier.clickable { expanded = true } else Modifier),
                    shape = RoundedCornerShape(16.dp),
                    color = panelColor(MaterialTheme.colorScheme.surfaceContainerHigh),
                    border = panelBorder(),
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Row(
                            Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Description",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                "Copy",
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("description", descText))
                                        Toast.makeText(ctx, "Description copied", Toast.LENGTH_SHORT).show()
                                    }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                if (expanded) "Show less" else "More",
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { expanded = !expanded }
                                    .padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        androidx.compose.foundation.text.selection.SelectionContainer {
                            LinkedText(
                                text = descText,
                                style = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                                maxLines = if (expanded) Int.MAX_VALUE else 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (nav.userQueue.isNotEmpty()) {
                item(key = "uq-title") {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Your queue (${nav.userQueue.size})",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        )
                        TextButton(onClick = { nav.clearQueue() }) { Text("Clear all") }
                    }
                }
                items(nav.userQueue.toList(), key = { "uq-" + (it.videoId ?: it.playlistId) }) { q ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(14.dp))
                            .combinedClickable(
                                onClick = { onOpen(q) },
                                onLongClick = { queueMenuTarget = QueueMenuTarget(q, fromUserQueue = true) },
                            )
                            .padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AsyncImage(
                            q.thumbnailUrl, q.title,
                            Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(q.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                q.channelName, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row {
                            Text("\u25B2", Modifier.clickable { nav.moveInQueue(nav.userQueue.indexOf(q), -1) }.padding(8.dp))
                            Text("\u25BC", Modifier.clickable { nav.moveInQueue(nav.userQueue.indexOf(q), 1) }.padding(8.dp))
                            Text("\u2715", Modifier.clickable { nav.userQueue.remove(q) }.padding(8.dp))
                        }
                    }
                }
            }

            // a real playlist if one is playing, otherwise the Mix YouTube offers for this video
            @Suppress("UNUSED_VARIABLE") val panelPluginRev = dev.sparkynox.sparkytube.plugins.api.PluginHooks.dataRevision
            val rawPanel = if (nav.queue.isNotEmpty()) nav.queue else nav.autoMix
            val panel = rawPanel.filter { it.videoId == nav.watchId || !HiddenVideos.isHidden(it) }
            if (panel.isNotEmpty()) {
                item(key = "queue-title") {
                    val idx = panel.indexOfFirst { it.videoId == nav.watchId } + 1
                    val kind = if (nav.queue.isNotEmpty()) "Playlist" else "Mix"
                    Row(
                        Modifier.fillMaxWidth().clickable { queueCollapsed = !queueCollapsed }.padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            kind + " \u2022 " + ((if (nav.queue.isNotEmpty()) nav.currentQueueTitle else nav.autoMixTitle) ?: "Mix") + if (idx > 0) "  ($idx/${panel.size})" else "",
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        androidx.compose.material3.Icon(
                            if (queueCollapsed) Icons.Filled.KeyboardArrowDown
                            else Icons.Filled.KeyboardArrowUp,
                            if (queueCollapsed) "Show list" else "Hide list",
                        )
                    }
                }
                if (!queueCollapsed) items(panel, key = { "q-" + (it.videoId ?: it.playlistId ?: it.title) }) { q ->
                    val current = q.videoId == nav.watchId
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp).clip(RoundedCornerShape(14.dp))
                            .background(if (current) panelColor(MaterialTheme.colorScheme.secondaryContainer, 0.55f) else Color.Transparent)
                            .combinedClickable(
                                onClick = { if (!current) onOpen(q) },
                                onLongClick = { queueMenuTarget = QueueMenuTarget(q, fromUserQueue = false) },
                            )
                            .padding(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AsyncImage(
                            q.thumbnailUrl, q.title,
                            Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp)),
                            contentScale = ContentScale.Crop,
                        )
                        Column(Modifier.weight(1f)) {
                            Text(q.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOf(q.channelName, q.durationText).filter { it.isNotBlank() }.joinToString(" \u2022 "),
                                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        IconButton(onClick = { queueMenuTarget = QueueMenuTarget(q, fromUserQueue = false) }) {
                            androidx.compose.material3.Icon(
                                Icons.Filled.MoreVert, "More options",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            val visibleRelated = HiddenVideos.visible(nav.related)
            if (visibleRelated.isNotEmpty()) item(key = "upnext") {
                Text(
                    "Up next", Modifier.padding(horizontal = 16.dp),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                )
            }
            items(visibleRelated, key = { it.videoId ?: it.playlistId ?: it.title }) { item ->
                VideoCard(item, onOpen = { onOpen(item) }, onMore = { onMore(item) })
            }
            if (nav.relatedLoading) item(key = "more") {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
        }
        }
    }
    val cid = nav.watchId
    if (showComments && cid != null) CommentsSheet(videoId = cid, knownToken = info?.commentsToken, onDismiss = { showComments = false })
    if (showAbout && cid != null) {
        val ytLikesAbout = info?.likeCount?.takeIf { it.isNotBlank() && it != "0" }
        val rydLikesAbout = votes?.likes?.takeIf { it > 0L }
        val rydRawLikesAbout = votes?.rawLikes?.takeIf { it > 0L }
        val likesText = when {
            rydLikesAbout != null -> ReturnYouTubeDislike.compact(rydLikesAbout)
            ytLikesAbout != null -> ytLikesAbout
            rydRawLikesAbout != null -> "${ReturnYouTubeDislike.compact(rydRawLikesAbout)} (RYD)"
            else -> "Hidden"
        }
        val dislikesText = votes?.displayDislikes?.takeIf { it > 0L }?.let { ReturnYouTubeDislike.compact(it) }
            ?: if (rydOn) "Hidden / Unavailable" else "Turn on RYD in Settings"
        val commentsText = info?.commentCount ?: "Tap Comments to view"
        AlertDialog(
            onDismissRequest = { showAbout = false },
            title = { Text("About this video") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AboutRow("Title", info?.title ?: nav.watchTitle)
                    AboutRow("Channel", info?.channelName ?: "—")
                    info?.subscribers?.let { AboutRow("Subscribers", it) }
                    AboutRow("Views", info?.viewCount ?: info?.meta ?: "—")
                    AboutRow("Published", info?.publishDate ?: "—")
                    AboutRow("Likes", likesText)
                    AboutRow("Dislikes", dislikesText)
                    AboutRow("Comments", commentsText)
                    AboutRow("Opened from", nav.watchOriginLabel.ifBlank { "—" })
                    AboutRow("Stream source", nav.watchSourceLabel.ifBlank { "Resolving…" })
                    if (nav.watchPlaylistId != null) AboutRow("Playlist / Mix ID", nav.watchPlaylistId!!)
                    AboutRow("Video ID", cid)
                }
            },
            confirmButton = {
                TextButton(onClick = { showAbout = false }) { Text("Close") }
            },
            dismissButton = {
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("YouTube link", "https://youtu.be/$cid"))
                    Toast.makeText(ctx, "Link copied", Toast.LENGTH_SHORT).show()
                }) { Text("Copy link") }
            },
        )
    }
    queueMenuTarget?.let { t ->
        VideoMenuSheet(
            item = t.item,
            nav = nav,
            onDownload = onDownload,
            onDismiss = { queueMenuTarget = null },
            onRemove = {
                if (t.fromUserQueue) nav.userQueue.remove(t.item)
                else nav.removeFromPanel(t.item)
                Toast.makeText(ctx, if (t.fromUserQueue) "Removed from queue" else "Removed from list", Toast.LENGTH_SHORT).show()
            },
            removeLabel = if (t.fromUserQueue) "Remove from queue" else "Remove from list",
            onCloseList = {
                if (t.fromUserQueue) nav.clearQueue() else nav.dismissPanel()
                Toast.makeText(ctx, if (t.fromUserQueue) "Queue cleared" else "Mix / Playlist closed", Toast.LENGTH_SHORT).show()
            },
            closeListLabel = if (t.fromUserQueue) "Clear queue" else "Close Mix / Playlist",
        )
    }
    if (showTranscript) {
        TranscriptSheet(
            currentPosMs = { PlayerBridge.positionMs?.invoke() ?: 0L },
            onSeek = { ms -> PlayerBridge.seekTo?.invoke(ms) },
            onDismiss = { showTranscript = false },
        )
    }
}

@Composable
private fun AboutRow(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

// icon + label inside the action buttons under the player
@Composable
private fun ActionContent(iconRes: Int, label: String) {
    androidx.compose.material3.Icon(
        androidx.compose.ui.res.painterResource(iconRes), contentDescription = null,
        modifier = Modifier.size(18.dp),
    )
    androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
    Text(label)
}
