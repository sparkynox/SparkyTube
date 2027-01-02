package dev.sparkynox.sparkytube.plugins.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import dev.sparkynox.sparkytube.plugins.api.PluginHooks
import dev.sparkynox.sparkytube.ui.SparkyTheme

/**
 * Native Material 3 Compose manager UI hosted by SparkyTube for DEX channel-filter plugins
 * (e.g. Channel BlackList v1.0.1). Uses Coil (HTTP/2 + disk cache + WebP + redirects) and
 * lazy avatar backfill so channel avatars load reliably without bloating the plugin DEX.
 */
class ChannelManagerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val callbacks = PluginHooks.activeChannelManagerCallbacks
        val title = PluginHooks.activeChannelManagerTitle.ifBlank { "Channel BlackList" }
        if (callbacks == null) {
            finish()
            return
        }
        setContent {
            SparkyTheme {
                ChannelManagerScreen(
                    title = title,
                    callbacks = callbacks,
                    onBack = { finish() },
                    onToast = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() },
                )
            }
        }
    }
}

private data class ChannelRowModel(
    val key: String,
    val id: String,
    val name: String,
    val handle: String,
    val avatarUrl: String,
    val subscribed: Boolean,
    val blocked: Boolean,
)

private fun normHandle(raw: String): String {
    val h = raw.trim().lowercase()
    if (h.isEmpty()) return ""
    return if (h.startsWith("@")) h else "@$h"
}

private fun normName(raw: String): String = raw.trim().lowercase()

private fun rowKeyFor(id: String, name: String, handle: String): String {
    val cid = id.trim()
    if (cid.isNotEmpty()) return "id:$cid"
    val h = normHandle(handle)
    if (h.isNotEmpty()) return "h:$h"
    return "n:${normName(name)}"
}

private fun isEntryBlocked(
    id: String,
    name: String,
    handle: String,
    blockedIds: Set<String>,
    blockedHandles: Set<String>,
    blockedNames: Set<String>,
): Boolean {
    val cid = id.trim()
    if (cid.isNotEmpty() && cid in blockedIds) return true
    val h = normHandle(handle)
    if (h.isNotEmpty() && h in blockedHandles) return true
    val n = normName(name)
    if (n.length >= 2 && n in blockedNames) return true
    return false
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChannelManagerScreen(
    title: String,
    callbacks: PluginHooks.ChannelManagerCallbacks,
    onBack: () -> Unit,
    onToast: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var version by remember { mutableIntStateOf(0) }
    var activeTab by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val fetchedAvatars = remember { mutableStateMapOf<String, String>() }

    @Suppress("UNUSED_VARIABLE") val pluginRev = PluginHooks.dataRevision

    LaunchedEffect(Unit) {
        refreshing = true
        PluginHooks.refreshSubscribedChannelsAsync {
            refreshing = false
            version++
        }
    }

    val allChannels = remember(version, pluginRev, fetchedAvatars.size) {
        val blockedList = runCatching { callbacks.getBlocked() }.getOrElse { emptyList() }
        val blockedIds = blockedList.mapNotNull { it.id.trim().ifEmpty { null } }.toSet()
        val blockedHandles = blockedList.mapNotNull { normHandle(it.handle).ifEmpty { null } }.toSet()
        val blockedNames = blockedList.mapNotNull { normName(it.name).takeIf { n -> n.length >= 2 } }.toSet()

        val merged = LinkedHashMap<String, ChannelRowModel>()
        for (b in blockedList) {
            val k = rowKeyFor(b.id, b.name, b.handle)
            val resolvedAv = b.avatarUrl.ifBlank { fetchedAvatars[b.id].orEmpty() }
            merged[k] = ChannelRowModel(k, b.id, b.name, b.handle, resolvedAv, b.subscribed, blocked = true)
        }
        val known = runCatching { PluginHooks.knownChannels() }.getOrElse { emptyList() }
        for (c in known) {
            val k = rowKeyFor(c.id, c.name, c.handle)
            val blocked = isEntryBlocked(c.id, c.name, c.handle, blockedIds, blockedHandles, blockedNames)
            val prev = merged[k]
            val fetched = fetchedAvatars[c.id].orEmpty()
            val av = c.avatarUrl.ifBlank { prev?.avatarUrl.orEmpty() }.ifBlank { fetched }
            if (prev != null) {
                merged[k] = prev.copy(
                    id = prev.id.ifEmpty { c.id },
                    name = prev.name.ifEmpty { c.name },
                    handle = c.handle.ifEmpty { prev.handle },
                    avatarUrl = av,
                    subscribed = c.subscribed || prev.subscribed,
                    blocked = blocked || prev.blocked,
                )
            } else {
                merged[k] = ChannelRowModel(k, c.id, c.name, c.handle, av, c.subscribed, blocked)
            }
        }
        merged.values.sortedWith(
            compareByDescending<ChannelRowModel> { it.blocked }
                .thenByDescending { it.subscribed }
                .thenBy { it.name.lowercase() },
        )
    }

    val blockedCount = allChannels.count { it.blocked }
    val availableCount = allChannels.count { !it.blocked }
    val subAvail = allChannels.count { !it.blocked && it.subscribed }
    val normAvail = allChannels.count { !it.blocked && !it.subscribed }

    val filtered = remember(allChannels, activeTab, query) {
        val q = query.trim().lowercase()
        allChannels.filter { ch ->
            val tabOk = when (activeTab) {
                "blocked" -> ch.blocked
                "subscribed" -> ch.subscribed
                "normal" -> !ch.subscribed
                else -> true
            }
            if (!tabOk) return@filter false
            if (q.isEmpty()) true
            else ch.name.lowercase().contains(q) ||
                ch.handle.lowercase().contains(q) ||
                ch.id.lowercase().contains(q)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            "$blockedCount blocked • $availableCount available",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showAddDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Add @handle")
                    }
                    IconButton(
                        onClick = {
                            if (!refreshing) {
                                refreshing = true
                                onToast("Refreshing subscribed channels…")
                                PluginHooks.refreshSubscribedChannelsAsync {
                                    refreshing = false
                                    version++
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = "Refresh subscriptions")
                    }
                },
            )
        },
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(horizontal = 14.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = cs.surfaceContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "Blocked: $blockedCount   •   Can block: $availableCount",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Subscribed: $subAvail   •   Normal: $normAvail  (hidden from Feed, Search, Mix, Up Next & Shorts)",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text("Search channel or @handle…") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "Clear")
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(8.dp))

            val tabs = listOf(
                "all" to "All (${allChannels.size})",
                "blocked" to "Blocked ($blockedCount)",
                "subscribed" to "Subscribed (${allChannels.count { it.subscribed }})",
                "normal" to "Normal (${allChannels.count { !it.subscribed }})",
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(tabs, key = { it.first }) { (id, label) ->
                    FilterChip(
                        selected = activeTab == id,
                        onClick = { activeTab = id },
                        label = { Text(label) },
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            if (filtered.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            activeTab == "blocked" -> "No channels blocked yet.\nTap Block on any channel to hide it everywhere."
                            query.isNotBlank() -> "No channels match \"$query\"."
                            else -> "No channels discovered yet.\nBrowse Home, Subscriptions, or Search once and channels will appear here."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.key }) { ch ->
                        LaunchedEffect(ch.id, ch.avatarUrl) {
                            if (ch.avatarUrl.isBlank() && ch.id.startsWith("UC") && ch.id.length >= 20 && ch.id !in fetchedAvatars) {
                                PluginHooks.fetchMissingChannelAvatarAsync(ch.id) { url ->
                                    if (url.isNotBlank()) fetchedAvatars[ch.id] = url
                                }
                            }
                        }
                        ChannelRowCard(
                            ch = ch,
                            onToggle = {
                                val entry = PluginHooks.ChannelEntry(ch.id, ch.name, ch.handle, ch.avatarUrl, ch.subscribed)
                                if (ch.blocked) callbacks.unblock(entry) else callbacks.block(entry)
                                version++
                            },
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        var raw by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Block a channel") },
            text = {
                Column {
                    Text(
                        "Enter a channel @handle (e.g. @example), exact channel name, or UC... channel ID.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = raw,
                        onValueChange = { raw = it },
                        singleLine = true,
                        placeholder = { Text("@handle, name, or UC...") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = raw.trim()
                        if (trimmed.isNotEmpty()) {
                            val isId = trimmed.startsWith("UC") && trimmed.length >= 20
                            val isHandle = trimmed.startsWith("@")
                            callbacks.block(
                                PluginHooks.ChannelEntry(
                                    id = if (isId) trimmed else "",
                                    name = if (isHandle) trimmed.removePrefix("@") else trimmed,
                                    handle = if (isHandle) trimmed else "",
                                    avatarUrl = "",
                                    subscribed = false,
                                ),
                            )
                            version++
                        }
                        showAddDialog = false
                    },
                ) { Text("Block") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Cancel") }
            },
        )
    }
}

private val avatarPalette = listOf(
    Color(0xFF3B82F6),
    Color(0xFF8B5CF6),
    Color(0xFFEC4899),
    Color(0xFF10B981),
    Color(0xFFF59E0B),
    Color(0xFF06B6D4),
)

@Composable
private fun ChannelRowCard(
    ch: ChannelRowModel,
    onToggle: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val fallbackBg = avatarPalette[(ch.name.hashCode() and 0x7fffffff) % avatarPalette.size]
    val handleText = when {
        ch.handle.isNotBlank() -> if (ch.handle.startsWith("@")) ch.handle else "@${ch.handle}"
        ch.id.isNotBlank() -> "@${ch.name.replace(Regex("\\s+"), "").take(18)} • ${ch.id.take(10)}…"
        else -> "Channel"
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = cs.surfaceContainerLow,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(fallbackBg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    ch.name.trim().take(1).uppercase().ifEmpty { "?" },
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                if (ch.avatarUrl.startsWith("http")) {
                    AsyncImage(
                        model = ch.avatarUrl,
                        contentDescription = ch.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape),
                    )
                }
            }

            Spacer(Modifier.width(10.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    ch.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    handleText,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BadgePill(
                        text = if (ch.subscribed) "Subscribed" else "Normal",
                        bg = if (ch.subscribed) cs.primaryContainer else cs.surfaceContainerHigh,
                        fg = if (ch.subscribed) cs.onPrimaryContainer else cs.onSurfaceVariant,
                    )
                    if (ch.blocked) {
                        BadgePill(
                            text = "Blocked",
                            bg = cs.errorContainer,
                            fg = cs.onErrorContainer,
                        )
                    }
                }
            }

            Spacer(Modifier.width(8.dp))

            FilledTonalButton(
                onClick = onToggle,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                colors = if (ch.blocked) {
                    ButtonDefaults.filledTonalButtonColors(
                        containerColor = cs.secondaryContainer,
                        contentColor = cs.onSecondaryContainer,
                    )
                } else {
                    ButtonDefaults.filledTonalButtonColors(
                        containerColor = cs.errorContainer,
                        contentColor = cs.onErrorContainer,
                    )
                },
            ) {
                Text(if (ch.blocked) "Unhide" else "Block", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun BadgePill(text: String, bg: Color, fg: Color) {
    Surface(shape = RoundedCornerShape(8.dp), color = bg) {
        Text(
            text = text,
            color = fg,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}
