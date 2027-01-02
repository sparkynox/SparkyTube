@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.homefeed.HomeFeedViewModel

/**
 * The home feed, laid out like LunoMusic's Home tab: account header, filter chips, pull to refresh,
 * infinite scroll, rounded cards. Only the presentation is Compose; playback, downloads and the
 * rest of the app still go through MainActivity via the callbacks.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeFeedScreen(
    vm: HomeFeedViewModel,
    onOpen: (HomeFeedItem) -> Unit,
    onMore: (HomeFeedItem) -> Unit,
    onLogin: () -> Unit,
    nav: dev.sparkynox.sparkytube.ui.NavViewModel,
    onAddAccount: () -> Unit,
) {
    val state = rememberLazyListState()

    // infinite scroll, same trigger as Luno: a few rows before the end
    val nearEnd by remember {
        derivedStateOf {
            val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= state.layoutInfo.totalItemsCount - 4
        }
    }
    LaunchedEffect(nearEnd, vm.items.size) { if (nearEnd && vm.items.isNotEmpty()) vm.loadMore() }

    val pullState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = vm.refreshing, onRefresh = { vm.refresh(pull = true) }, state = pullState,
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.LoadingIndicator(
                state = pullState, isRefreshing = vm.refreshing, modifier = Modifier.align(Alignment.TopCenter),
            )
        },
    ) {
        val cardGap = when (dev.sparkynox.sparkytube.settings.UiPrefs.homeCardStyle) {
            UiStyleIds.CARD_COMPACT -> 10.dp
            UiStyleIds.CARD_EDGE -> 12.dp
            else -> 14.dp
        }
        LazyColumn(
            state = state,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(cardGap),
        ) {
            // signed in: no header at all, the avatar lives in the top bar (opens the accounts sheet)
            if (!vm.loggedIn) {
                item(key = "header") {
                    AccountHeader(name = vm.accountName, photo = vm.accountPhoto, loggedIn = false, onClick = onLogin)
                }
                item(key = "login") { LoginCard(onLogin) }
            }

            if (vm.chips.isNotEmpty()) item(key = "chips") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(vm.chips, key = { it.title }) { c ->
                        val on = when {
                            vm.selectedChip != null -> vm.selectedChip?.title == c.title
                            vm.isSubscribedSelected -> c.token == dev.sparkynox.sparkytube.homefeed.InnerTubeClient.SUBSCRIBED_CHIP_TOKEN
                            else -> c.token == null
                        }
                        FilterChip(selected = on, onClick = { vm.selectChip(c) }, label = { Text(c.title) })
                    }
                }
            }

            // Incognito Mode active banner (session-only; auto-resets on app restart)
            if (dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled) {
                item(key = "incognito-banner") {
                    val cs = MaterialTheme.colorScheme
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(18.dp),
                        color = cs.surfaceContainerHighest,
                        contentColor = cs.onSurface,
                        border = sparkyCardBorder(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Incognito mode is on", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "History, searches & telemetry are paused until you turn it off or restart.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { dev.sparkynox.sparkytube.privacy.IncognitoMode.set(false) }) {
                                Text("Turn off")
                            }
                        }
                    }
                }
            }

            // Native DEX plugin UI slots injected at top of Home feed
            val homePluginSlots = dev.sparkynox.sparkytube.plugins.api.PluginHooks.uiSlots("home_top")
            if (homePluginSlots.isNotEmpty()) {
                items(homePluginSlots, key = { "plugin-home-${it.pluginId}-${it.id}" }) { slot ->
                    slot.content(LocalContext.current)
                }
            }

            // live status / announcement banner from SparkyTube Panel v2
            dev.sparkynox.sparkytube.net.PanelClient.banner?.let { b ->
                item(key = "panel-status-${b.updatedAt}") {
                    val ctx = LocalContext.current
                    val cs = MaterialTheme.colorScheme
                    val bg = when (b.level) {
                        "outage" -> cs.errorContainer
                        "warn" -> cs.tertiaryContainer
                        else -> cs.secondaryContainer
                    }
                    val fg = when (b.level) {
                        "outage" -> cs.onErrorContainer
                        "warn" -> cs.onTertiaryContainer
                        else -> cs.onSecondaryContainer
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).clickable(enabled = b.link.isNotEmpty()) {
                            runCatching {
                                ctx.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(b.link)))
                            }
                        },
                        shape = RoundedCornerShape(18.dp),
                        color = bg,
                        contentColor = fg,
                        border = sparkyCardBorder(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (b.title.isNotEmpty()) {
                                    Text(b.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                }
                                if (b.message.isNotEmpty()) {
                                    Text(b.message, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                            TextButton(onClick = { dev.sparkynox.sparkytube.net.PanelClient.dismissBanner(ctx) }) {
                                Text("Dismiss", color = fg)
                            }
                        }
                    }
                }
            }

            // shimmer placeholders shaped like the real cards instead of a lone spinner
            if (vm.loading && vm.items.isEmpty()) items(3, key = { "skeleton$it" }) { SkeletonVideoCard() }

            vm.error?.let { msg ->
                if (vm.items.isEmpty()) item(key = "error") { ErrorCard(msg) { vm.refresh() } }
            }

            val visibleItems = dev.sparkynox.sparkytube.homefeed.HiddenVideos.visible(vm.items)
            if (vm.isTrendingSelected && visibleItems.isNotEmpty()) {
                val shelfVideos = visibleItems.filter { it.videoId != null && it.playlistId == null && it.shortsShelf == null && it.shelf == null && it.post == null }.take(6)
                val shelfIds = shelfVideos.mapNotNull { it.videoId }.toSet()
                if (shelfVideos.size >= 2) {
                    item(key = "trending-shelf") {
                        val reg = dev.sparkynox.sparkytube.settings.ContentRegion
                        val shelfTitle = if (reg.isCustom()) "Trending • ${reg.selected}" else "Trending now"
                        val shelfSub = if (reg.isCustom()) {
                            "${reg.optionFor().name}${if (reg.isolateActive()) " • region-only" else ""}"
                        } else {
                            "Popular right now • separate from your feed"
                        }
                        VideoShelf(
                            dev.sparkynox.sparkytube.homefeed.ShelfData(shelfTitle, shelfSub, shelfVideos),
                            modifier = Modifier.animateItem(),
                        )
                    }
                    items(
                        visibleItems.filterNot { it.videoId != null && it.playlistId == null && it.videoId in shelfIds },
                        key = { it.videoId ?: it.playlistId ?: it.title },
                    ) { item ->
                        VideoCard(item, onOpen = { onOpen(item) }, onMore = { onMore(item) }, modifier = Modifier.animateItem())
                    }
                } else {
                    items(visibleItems, key = { it.videoId ?: it.playlistId ?: it.title }) { item ->
                        VideoCard(item, onOpen = { onOpen(item) }, onMore = { onMore(item) }, modifier = Modifier.animateItem())
                    }
                }
            } else {
                items(visibleItems, key = { it.videoId ?: it.playlistId ?: it.title }) { item ->
                    VideoCard(item, onOpen = { onOpen(item) }, onMore = { onMore(item) }, modifier = Modifier.animateItem())
                }
            }

            if (vm.loadingMore) item(key = "more") {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
        }
    }

}

@Composable
internal fun AccountHeader(name: String, photo: String, loggedIn: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                UiText.get("home_greeting", if (loggedIn && name.isNotBlank()) "Hi, $name" else "Home"),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (loggedIn) "Your feed" else "Not signed in",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Avatar(photo, name.ifBlank { "?" }, 40, Modifier.clickable(onClick = onClick))
    }
}

@Composable
internal fun Avatar(url: String?, fallback: String, sizeDp: Int, modifier: Modifier = Modifier) {
    val shape = CircleShape
    Box(
        modifier.size(sizeDp.dp).clip(shape).background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        if (!url.isNullOrBlank()) {
            AsyncImage(url, null, Modifier.size(sizeDp.dp), contentScale = ContentScale.Crop)
        } else {
            Text(
                fallback.take(1).uppercase(),
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}

@Composable
internal fun LoginCard(onLogin: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        border = sparkyCardBorder(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Your own feed", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "Sign in with your Google account to get recommendations based on what you actually watch, or switch to Subscribed only.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onLogin, shape = RoundedCornerShape(14.dp)) { Text("Sign in") }
        }
    }
}

@Composable
internal fun ErrorCard(msg: String, onRetry: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = sparkyCardBorder(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Couldn't load the feed", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(msg, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = onRetry, shape = RoundedCornerShape(14.dp)) { Text("Retry") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun VideoCard(item: HomeFeedItem, onOpen: () -> Unit, onMore: () -> Unit, modifier: Modifier = Modifier) {
    // a Shorts row or titled shelf sitting between the videos
    item.shortsShelf?.let { ShortsShelf(it, modifier); return }
    item.shelf?.let { VideoShelf(it, modifier); return }
    item.post?.let { PostCard(it, onOpen, modifier); return }

    val openChannel = LocalOpenChannel.current
    val openMenu = LocalOpenMenu.current
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val chId = item.channelId
    val chTap = if (chId != null) Modifier.clickable { openChannel(chId) } else Modifier
    val cardStyle = dev.sparkynox.sparkytube.settings.UiPrefs.homeCardStyle

    val lite = dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val pressScale by androidx.compose.animation.core.animateFloatAsState(
        if (!lite && pressed) 0.975f else 1f,
        androidx.compose.animation.core.spring(dampingRatio = 0.6f, stiffness = 520f),
        label = "cardPress",
    )

    val deArrow by androidx.compose.runtime.produceState(
        initialValue = dev.sparkynox.sparkytube.sponsorblock.DeArrow.peek(item.videoId),
        key1 = item.videoId,
    ) {
        if (value == null && item.videoId != null) {
            value = dev.sparkynox.sparkytube.sponsorblock.DeArrow.fetch(ctx, item.videoId)
        }
    }
    val displayTitle = deArrow?.title ?: item.title
    val displayThumb = deArrow?.thumbnailUrl ?: item.thumbnailUrl
    val progress = remember(item.videoId, item.watchedPercent) {
        maxOf(item.watchedPercent, dev.sparkynox.sparkytube.history.WatchHistoryStore.getProgressPercent(ctx, item.videoId))
    }
    val is18 = remember(item.videoId, item.ageRestricted) {
        item.ageRestricted || dev.sparkynox.sparkytube.history.AgeRestrictedStore.has(ctx, item.videoId)
    }
    val seen = remember(item.videoId, item.watchedPercent, progress) {
        progress >= 5 || dev.sparkynox.sparkytube.history.WatchHistoryStore.isWatched(ctx, item.videoId)
    }
    val badge = item.durationText.ifBlank { item.itemCountText.orEmpty() }
    val meta = listOf(item.channelName, item.viewCountText).filter { it.isNotBlank() }.joinToString(" • ")

    when (cardStyle) {
        UiStyleIds.CARD_COMPACT -> {
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                    .clip(RoundedCornerShape(16.dp))
                    .combinedClickable(
                        interactionSource = press,
                        indication = androidx.compose.foundation.LocalIndication.current,
                        onClick = onOpen,
                        onLongClick = onMore,
                    ),
                shape = RoundedCornerShape(16.dp),
                color = cs.surfaceContainer,
                border = sparkyCardBorder(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .size(width = 148.dp, height = 84.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(cs.surfaceContainerHigh),
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(ctx).data(displayThumb).crossfade(if (lite) 0 else 200).build(),
                            contentDescription = displayTitle,
                            modifier = Modifier.fillMaxWidth().height(84.dp),
                            contentScale = ContentScale.Crop,
                        )
                        if (progress > 0 && item.videoId != null) Box(
                            Modifier.align(Alignment.BottomStart).fillMaxWidth().height(2.5.dp).background(Color(0x66FFFFFF)),
                        ) {
                            Box(Modifier.fillMaxWidth(progress.coerceAtMost(100) / 100f).height(2.5.dp).background(cs.primary))
                        }
                        if (is18 || item.membersOnly) Row(
                            Modifier.align(Alignment.TopStart).padding(5.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (is18) Text(
                                "18+",
                                Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xFFFFC107)).padding(horizontal = 5.dp, vertical = 1.dp),
                                color = Color.Black, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall,
                            )
                            if (item.membersOnly) Text(
                                "Members",
                                Modifier.clip(RoundedCornerShape(6.dp)).background(Color(0xFF2BA640)).padding(horizontal = 5.dp, vertical = 1.dp),
                                color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        if (badge.isNotBlank()) Text(
                            badge,
                            Modifier.align(Alignment.BottomEnd).padding(5.dp)
                                .clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.8f))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                            color = Color.White, style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            displayTitle,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (meta.isNotBlank()) Text(
                            meta,
                            modifier = chTap,
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (seen) Text(
                            "Watched",
                            color = cs.primary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    androidx.compose.material3.IconButton(onClick = { openMenu(item) }, Modifier.size(28.dp)) {
                        androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.MoreVert, "More", Modifier.size(18.dp))
                    }
                }
            }
        }
        UiStyleIds.CARD_EDGE -> {
            Column(
                modifier
                    .fillMaxWidth()
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                    .combinedClickable(
                        interactionSource = press,
                        indication = androidx.compose.foundation.LocalIndication.current,
                        onClick = onOpen,
                        onLongClick = onMore,
                    ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                VideoThumbBox(displayThumb, displayTitle, item.videoId, progress, is18, item.membersOnly, seen, badge, cornerDp = 0, ctx = ctx)
                VideoMetaRow(item, displayTitle, meta, chTap, openMenu, horizontalPad = 14)
                Box(Modifier.fillMaxWidth().height(0.5.dp).background(cs.outlineVariant.copy(alpha = 0.35f)))
            }
        }
        else -> {
            Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                    .clip(RoundedCornerShape(22.dp))
                    .combinedClickable(
                        interactionSource = press,
                        indication = androidx.compose.foundation.LocalIndication.current,
                        onClick = onOpen,
                        onLongClick = onMore,
                    ),
                shape = RoundedCornerShape(22.dp),
                color = cs.surfaceContainer,
                border = sparkyCardBorder(),
            ) {
                Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    VideoThumbBox(displayThumb, displayTitle, item.videoId, progress, is18, item.membersOnly, seen, badge, cornerDp = 18, ctx = ctx)
                    VideoMetaRow(item, displayTitle, meta, chTap, openMenu, horizontalPad = 12)
                }
            }
        }
    }
}

@Composable
private fun VideoThumbBox(
    displayThumb: String,
    displayTitle: String,
    videoId: String?,
    progress: Int,
    is18: Boolean,
    membersOnly: Boolean,
    seen: Boolean,
    badge: String,
    cornerDp: Int,
    ctx: android.content.Context,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(cornerDp.dp))
            .background(cs.surfaceContainerHigh),
    ) {
        AsyncImage(
            model = ImageRequest.Builder(ctx).data(displayThumb).crossfade(if (dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) 0 else 220).build(),
            contentDescription = displayTitle,
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            contentScale = ContentScale.Crop,
        )
        if (progress > 0 && videoId != null) Box(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x66FFFFFF)),
        ) {
            Box(Modifier.fillMaxWidth(progress.coerceAtMost(100) / 100f).height(3.dp).background(cs.primary))
        }
        if (is18 || membersOnly) Row(
            Modifier.align(Alignment.TopStart).padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (is18) Text(
                "18+",
                Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFFFFC107)).padding(horizontal = 7.dp, vertical = 2.dp),
                color = Color.Black, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall,
            )
            if (membersOnly) Text(
                "Members only",
                Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xFF2BA640)).padding(horizontal = 7.dp, vertical = 2.dp),
                color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelSmall,
            )
        }
        if (seen) Text(
            "Watched",
            Modifier.align(Alignment.TopEnd).padding(10.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.78f))
                .padding(horizontal = 7.dp, vertical = 2.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall,
        )
        if (badge.isNotBlank()) Text(
            badge,
            Modifier.align(Alignment.BottomEnd).padding(10.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.80f))
                .padding(horizontal = 7.dp, vertical = 2.dp),
            color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun VideoMetaRow(
    item: HomeFeedItem,
    displayTitle: String,
    meta: String,
    chTap: Modifier,
    openMenu: (HomeFeedItem) -> Unit,
    horizontalPad: Int,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = horizontalPad.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val avatarUrl by androidx.compose.runtime.produceState<String?>(item.channelAvatarUrl, item.channelId) {
            val id = item.channelId
            if (value == null && id != null) value = dev.sparkynox.sparkytube.homefeed.ChannelAvatars.get(id)
        }
        Avatar(avatarUrl, item.channelName.ifBlank { "?" }, 38, chTap)
        Column(Modifier.weight(1f)) {
            Text(
                displayTitle,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (meta.isNotBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    meta,
                    modifier = chTap,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        androidx.compose.material3.IconButton(onClick = { openMenu(item) }, Modifier.size(32.dp)) {
            androidx.compose.material3.Icon(androidx.compose.material.icons.Icons.Filled.MoreVert, "More")
        }
    }
}
