@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.sparkynox.sparkytube.R
import dev.sparkynox.sparkytube.homefeed.FeedState
import dev.sparkynox.sparkytube.homefeed.HomeFeedItem
import dev.sparkynox.sparkytube.homefeed.HiddenVideos
import dev.sparkynox.sparkytube.homefeed.HomeFeedViewModel
import dev.sparkynox.sparkytube.homefeed.InnerTubeClient
import dev.sparkynox.sparkytube.lunokit.channels.ChannelScreen

/** Cards and the watch screen call this to open a channel page. Provided by [AppHost]. */
val LocalOpenChannel = staticCompositionLocalOf<(String) -> Unit> { {} }

/** Description & comment timestamps call this to seek the active player (ms). Provided by [AppHost]. */
val LocalSeekTo = staticCompositionLocalOf<(Long) -> Unit> { {} }

/**
 * Root of the app's Compose UI: whichever tab or sub-page is current, with the Watch screen laid
 * over it while a video is open. All the state is in [NavViewModel].
 */
@Composable
fun AppHost(
    nav: NavViewModel,
    home: HomeFeedViewModel,
    onOpen: (HomeFeedItem) -> Unit,
    onDownload: (HomeFeedItem) -> Unit,
    onLogin: () -> Unit,
    onOpenDownloads: () -> Unit,
    onChannel: (String) -> Unit = {},
    onAddAccount: () -> Unit = onLogin,
    onShortsOpened: () -> Unit = {},
    onShortsClosed: () -> Unit = {},
    onSeekTo: (Long) -> Unit = {},
) {
    var menuItem by remember { mutableStateOf<HomeFeedItem?>(null) }
    val onMore: (HomeFeedItem) -> Unit = { menuItem = it }
    SideEffect { BarsScroll.enabled = { nav.watchId == null && !nav.searchVisible } }
    val openShorts: (List<HomeFeedItem>, Int) -> Unit = { list, i -> nav.openShorts(list, i); onShortsOpened() }
    CompositionLocalProvider(
        LocalOpenChannel provides onChannel, LocalOpenMenu provides onMore, LocalOpenShorts provides openShorts,
        LocalOpenItem provides onOpen, LocalSeekTo provides onSeekTo,
    ) {
    Box(Modifier.fillMaxSize().nestedScroll(BarsScroll.connection)) {
        if (nav.showAccounts) AccountsSheet(home, nav, onAddAccount = onAddAccount, onDismiss = { nav.showAccounts = false })
        val page = nav.pages.lastOrNull()
        if (page != null) {
            LaunchedEffect(page) { page.feed.onShown() }
            FeedScreen(
                state = page.feed, title = page.title, onBack = { nav.pop() },
                needsLogin = false, loggedIn = home.loggedIn, emptyHint = "Nothing here.",
                onOpen = onOpen, onMore = onMore, onLogin = onLogin,
            )
        } else androidx.compose.animation.AnimatedContent(
            targetState = nav.tab,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                if (dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) {
                    androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                } else {
                    // slide in from the side the tab sits on, a little scale and fade on top
                    val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                    (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(260, delayMillis = 60)) +
                        androidx.compose.animation.slideInHorizontally(
                            androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 380f),
                        ) { it / 6 * dir } +
                        androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(260), initialScale = 0.96f))
                        .togetherWith(
                            androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(140)) +
                                androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(200)) { -it / 8 * dir },
                        )
                }
            },
            label = "tabs",
        ) { tab -> when (tab) {
            NavViewModel.Tab.HOME -> {
                LaunchedEffect(Unit) { home.onShown() }
                HomeFeedScreen(home, onOpen = onOpen, onMore = onMore, onLogin = onLogin, nav = nav, onAddAccount = onAddAccount)
            }
            NavViewModel.Tab.SHORTS -> {
                LaunchedEffect(Unit) { nav.loadShorts() }
                ShortsScreen(nav, onOpen)
            }
            NavViewModel.Tab.SUBS -> {
                LaunchedEffect(home.loggedIn) { if (home.loggedIn) { nav.subs.onShown(); nav.loadSubChannels() } }
                val strip = nav.subChannels.ifEmpty {
                    nav.subs.items.filter { it.channelId != null }.distinctBy { it.channelId }
                        .map { InnerTubeClient.ChannelItem(it.channelId!!, it.channelName, it.channelAvatarUrl) }
                }
                FeedScreen(
                    state = nav.subs, title = "Subscriptions", onBack = null,
                    needsLogin = !home.loggedIn, loggedIn = home.loggedIn,
                    emptyHint = "No new videos from your subscriptions.",
                    onOpen = onOpen, onMore = onMore, onLogin = onLogin,
                    header = if (strip.isEmpty()) null else ({ ChannelStrip(strip, onChannel) }),
                )
            }
            NavViewModel.Tab.LIBRARY -> LibraryScreen(
                loggedIn = home.loggedIn,
                onLogin = onLogin,
                onOpenPage = { title, browseId -> nav.push(title, FeedState.Source.Browse(browseId)) },
                onDownloads = onOpenDownloads,
            )
        } }

        nav.channels.lastOrNull()?.let { ch ->
            ChannelScreen(
                state = ch, subscribed = nav.subChannels, loggedIn = home.loggedIn,
                onBack = { nav.popChannel() }, onOpen = onOpen, onMore = onMore, onLogin = onLogin,
            )
        }
        val lite = dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion
        androidx.compose.animation.AnimatedVisibility(
            visible = nav.searchVisible,
            enter = if (lite) androidx.compose.animation.EnterTransition.None else {
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) +
                    androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(240)) { it / 12 }
            },
            exit = if (lite) androidx.compose.animation.ExitTransition.None else {
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(140)) +
                    androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(180)) { it / 16 }
            },
        ) { SearchScreen(nav, onOpen = onOpen, onClose = { nav.searchVisible = false }) }
        androidx.compose.animation.AnimatedVisibility(
            visible = nav.watchVisible,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)) +
                androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(280)) { it / 5 },
            exit = androidx.compose.animation.ExitTransition.None,
        ) { WatchScreen(nav, onOpen = onOpen, onMore = onMore, onDownload = onDownload) }
        menuItem?.let { VideoMenuSheet(it, nav, onDownload, onDismiss = { menuItem = null }) }
        // the native Shorts player covers everything, bars included
        if (nav.shortsViewerOpen) dev.sparkynox.sparkytube.ui.shorts.ShortsViewer(nav, onDownload = onDownload, onClose = { nav.closeShorts(); onShortsClosed() })
    }
    }
}

@Composable
private fun rememberNearEnd(state: LazyListState): Boolean {
    val nearEnd by remember {
        derivedStateOf {
            val last = state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            last >= state.layoutInfo.totalItemsCount - 4
        }
    }
    return nearEnd
}

/** A plain video list: subscriptions, history, search results, playlists. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FeedScreen(
    state: FeedState,
    title: String,
    onBack: (() -> Unit)?,
    needsLogin: Boolean,
    loggedIn: Boolean,
    emptyHint: String,
    onOpen: (HomeFeedItem) -> Unit,
    onMore: (HomeFeedItem) -> Unit,
    onLogin: () -> Unit,
    header: (@Composable () -> Unit)? = null,
) {
    val list = rememberLazyListState()
    val nearEnd = rememberNearEnd(list)
    LaunchedEffect(nearEnd, state.items.size) { if (nearEnd && state.items.isNotEmpty()) state.loadMore() }
    val cardGap = when (dev.sparkynox.sparkytube.settings.UiPrefs.homeCardStyle) {
        UiStyleIds.CARD_COMPACT -> 10.dp
        UiStyleIds.CARD_EDGE -> 12.dp
        else -> 14.dp
    }

    val pullState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = state.refreshing, onRefresh = { state.refresh(pull = true) }, state = pullState,
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.LoadingIndicator(
                state = pullState, isRefreshing = state.refreshing, modifier = Modifier.align(Alignment.TopCenter),
            )
        },
    ) {
        LazyColumn(
            state = list,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(cardGap),
        ) {
            item(key = "title") {
                Row(
                    Modifier.fillMaxWidth().padding(start = if (onBack != null) 4.dp else 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) {
                        androidx.compose.material3.IconButton(onClick = onBack) {
                            Icon(
                                androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    }
                    Text(
                        title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (header != null && loggedIn) item(key = "header") { header() }
            if (needsLogin && !loggedIn) {
                item(key = "login") { LoginCard(onLogin) }
            } else {
                if (state.loading && state.items.isEmpty()) item(key = "loading") {
                    Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) { LunoLoader() }
                }
                state.error?.let { msg ->
                    if (state.items.isEmpty()) item(key = "error") { ErrorCard(msg) { state.refresh() } }
                }
                if (!state.loading && state.error == null && state.items.isEmpty()) item(key = "empty") {
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = sparkyCardBorder(),
                    ) {
                        Text(
                            emptyHint, Modifier.padding(20.dp),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(HiddenVideos.visible(state.items), key = { it.videoId ?: it.playlistId ?: it.title }) { item ->
                    VideoCard(item, onOpen = { onOpen(item) }, onMore = { onMore(item) })
                }
                if (state.loadingMore) item(key = "more") {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShortsScreen(nav: NavViewModel, onOpen: (HomeFeedItem) -> Unit) {
    val openShorts = LocalOpenShorts.current
    PullToRefreshBox(isRefreshing = nav.shortsLoading, onRefresh = { nav.loadShorts(force = true) }) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 28.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    UiText.get("shorts_title", "Shorts"), Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                )
            }
            if (nav.shortsLoading && nav.shorts.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().height(240.dp), contentAlignment = Alignment.Center) { LunoLoader() }
            }
            val visibleShorts = HiddenVideos.visible(nav.shorts)
            if (!nav.shortsLoading && visibleShorts.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = sparkyCardBorder(),
                ) {
                    Text(
                        nav.shortsError ?: "No Shorts found in your feed right now. Pull down to try again.",
                        Modifier.padding(20.dp),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(visibleShorts, key = { it.videoId ?: it.title }) { s ->
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = sparkyCardBorder(),
                    modifier = Modifier.fillMaxWidth().aspectRatio(9f / 16f)
                        .clip(RoundedCornerShape(18.dp))
                        .clickable { openShorts(visibleShorts, visibleShorts.indexOf(s)) },
                ) {
                    Box(Modifier.fillMaxSize()) {
                        AsyncImage(s.thumbnailUrl, s.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(110.dp)
                                .background(
                                    androidx.compose.ui.graphics.Brush.verticalGradient(
                                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)),
                                    ),
                                ),
                        )
                        Column(
                            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                s.title, color = Color.White, style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                            if (s.viewCountText.isNotBlank()) Text(
                                s.viewCountText, color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LibraryScreen(
    loggedIn: Boolean,
    onLogin: () -> Unit,
    onOpenPage: (title: String, browseId: String) -> Unit,
    onDownloads: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text(
                UiText.get("library_title", "Library"), Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
            )
        }
        val librarySlots = dev.sparkynox.sparkytube.plugins.api.PluginHooks.uiSlots("library_top")
        if (librarySlots.isNotEmpty()) {
            items(librarySlots.size, key = { i -> "plugin-lib-${librarySlots[i].pluginId}-${librarySlots[i].id}" }) { i ->
                librarySlots[i].content(androidx.compose.ui.platform.LocalContext.current)
            }
        }
        if (!loggedIn) item { LoginCard(onLogin) }
        if (loggedIn) {
            item {
                LibraryRow(
                    "History", "Videos you've watched",
                    androidx.compose.material.icons.Icons.Filled.Refresh,
                    cs.primaryContainer, cs.onPrimaryContainer,
                ) { onOpenPage("History", "FEhistory") }
            }
            item {
                LibraryRow(
                    "Playlists", "Your saved and created playlists",
                    androidx.compose.material.icons.Icons.Filled.Menu,
                    cs.secondaryContainer, cs.onSecondaryContainer,
                ) { onOpenPage("Playlists", "FEplaylist_aggregation") }
            }
            item {
                LibraryRow(
                    "Liked videos", "Everything you've liked",
                    androidx.compose.material.icons.Icons.Filled.Favorite,
                    cs.tertiaryContainer, cs.onTertiaryContainer,
                ) { onOpenPage("Liked videos", "VLLL") }
            }
            item {
                LibraryRow(
                    "Watch later", "Your saved queue",
                    androidx.compose.material.icons.Icons.Filled.PlayArrow,
                    cs.primaryContainer, cs.onPrimaryContainer,
                ) { onOpenPage("Watch later", "VLWL") }
            }
        }
        item {
            LibraryRow(
                "Downloads", "Videos saved on this device",
                androidx.compose.material.icons.Icons.Filled.KeyboardArrowDown,
                cs.secondaryContainer, cs.onSecondaryContainer,
                onDownloads,
            )
        }
    }
}

@Composable
private fun LibraryRow(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    badgeBg: Color,
    badgeFg: Color,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(22.dp)).clickable(onClick = onClick),
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = sparkyCardBorder(),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(badgeBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(22.dp), tint = badgeFg)
            }
            Column(Modifier.padding(horizontal = 14.dp).weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(
                androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Dual-style bottom navigation bar: live switch between Floating Pill and Classic Docked Bar. */
@Composable
fun AppNavBar(selected: NavViewModel.Tab, onSelect: (NavViewModel.Tab) -> Unit) {
    @Suppress("UNUSED_VARIABLE") val pluginRev = dev.sparkynox.sparkytube.plugins.api.PluginHooks.dataRevision
    val hideShorts = dev.sparkynox.sparkytube.settings.UiPrefs.hideShorts || !dev.sparkynox.sparkytube.plugins.api.PluginHooks.isFeatureEnabled("shorts")
    val navStyle = dev.sparkynox.sparkytube.settings.UiPrefs.navBarStyle
    val allTabs = listOf(
        Triple(NavViewModel.Tab.HOME, R.drawable.nav_home, "Home"),
        Triple(NavViewModel.Tab.SHORTS, R.drawable.nav_shorts, "Shorts"),
        Triple(NavViewModel.Tab.SUBS, R.drawable.nav_subs, "Subs"),
        Triple(NavViewModel.Tab.LIBRARY, R.drawable.nav_library, "Library"),
    )
    val tabs = if (hideShorts) allTabs.filterNot { it.first == NavViewModel.Tab.SHORTS } else allTabs
    LaunchedEffect(hideShorts, selected) {
        if (hideShorts && selected == NavViewModel.Tab.SHORTS) onSelect(NavViewModel.Tab.HOME)
    }
    val idx = tabs.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val cs = MaterialTheme.colorScheme

    if (navStyle == UiStyleIds.NAV_CLASSIC) {
        Column(Modifier.fillMaxWidth().background(cs.surfaceContainer)) {
            Box(Modifier.fillMaxWidth().height(0.75.dp).background(cs.outlineVariant.copy(alpha = 0.45f)))
            Row(Modifier.fillMaxWidth().height(64.dp), verticalAlignment = Alignment.CenterVertically) {
                tabs.forEachIndexed { i, (tab, icon, label) ->
                    val active = i == idx
                    Column(
                        Modifier.weight(1f).fillMaxHeight()
                            .clickable(
                                interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(tab) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            Modifier.width(56.dp).height(30.dp).clip(RoundedCornerShape(50))
                                .background(if (active) cs.primaryContainer else Color.Transparent),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painterResource(icon), label, Modifier.size(22.dp),
                                tint = if (active) cs.onPrimaryContainer else cs.onSurfaceVariant,
                            )
                        }
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) cs.onSurface else cs.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
        }
        return
    }

    // Floating glass pill (default)
    val lite = dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
        Surface(
            shape = RoundedCornerShape(30.dp),
            color = dev.sparkynox.sparkytube.lunokit.glass.glassColor(cs.surfaceContainerHigh, 0.88f),
            border = sparkyCardBorder(),
            tonalElevation = if (lite) 0.dp else 2.dp,
            shadowElevation = if (lite) 0.dp else 10.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().height(62.dp).padding(5.dp)) {
                val itemW = maxWidth / tabs.size
                val x by androidx.compose.animation.core.animateDpAsState(
                    itemW * idx,
                    if (lite) androidx.compose.animation.core.snap() else androidx.compose.animation.core.spring(dampingRatio = 0.6f, stiffness = 320f),
                    label = "navX",
                )
                Box(
                    Modifier.offset(x = x).width(itemW).fillMaxHeight()
                        .clip(RoundedCornerShape(26.dp)).background(cs.primaryContainer),
                )
                Row(Modifier.fillMaxSize()) {
                    tabs.forEachIndexed { i, (tab, icon, label) ->
                        val sel by androidx.compose.animation.core.animateFloatAsState(
                            if (i == idx) 1f else 0f,
                            if (lite) androidx.compose.animation.core.snap() else androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 400f),
                            label = "navSel",
                        )
                        Column(
                            Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(26.dp))
                                .clickable(
                                    interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                                    indication = null,
                                ) { onSelect(tab) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                painterResource(icon), label,
                                Modifier.size(24.dp).graphicsLayer {
                                    val sc = 1f + 0.14f * sel
                                    scaleX = sc; scaleY = sc
                                    translationY = 7.dp.toPx() * (1f - sel)
                                },
                                tint = androidx.compose.ui.graphics.lerp(cs.onSurfaceVariant, cs.onPrimaryContainer, sel.coerceIn(0f, 1f)),
                            )
                            Text(
                                label, style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold, color = cs.onPrimaryContainer,
                                modifier = Modifier.graphicsLayer {
                                    alpha = sel.coerceIn(0f, 1f)
                                    translationY = 5.dp.toPx() * (1f - sel)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChannelStrip(channels: List<InnerTubeClient.ChannelItem>, onChannel: (String) -> Unit) {
    val cs = MaterialTheme.colorScheme
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(channels, key = { it.id }) { c ->
            Column(
                Modifier.width(70.dp).clip(RoundedCornerShape(14.dp)).clickable { onChannel(c.id) }.padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier
                        .size(60.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(cs.primary.copy(alpha = 0.18f))
                        .padding(2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Avatar(c.avatar, c.name, 56)
                }
                Text(
                    c.name, Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
