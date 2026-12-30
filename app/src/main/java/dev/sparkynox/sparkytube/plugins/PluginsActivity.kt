package dev.sparkynox.sparkytube.plugins

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.sparkynox.sparkytube.ui.SparkyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// plugin manager: install from a file, a link or pasted code, switch on/off, remove
class PluginsActivity : AppCompatActivity() {

    private var busy by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var errorPopup by mutableStateOf<String?>(null)
    private var messageOk by mutableStateOf(true)
    private var tick by mutableIntStateOf(0)
    private var consent by mutableStateOf<PluginStore.NativeConsent?>(null)

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runInstall { PluginStore.installAuto(this, bytes(uri), nameOf(uri)) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(ComposeView(this).apply {
            setContent { SparkyTheme { PluginsScreen() } }
        })
        dev.sparkynox.sparkytube.net.RemoteConfig.gate(this, "plugins") { finish() }
    }

    private fun nameOf(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) { null }

    private fun bytes(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("Couldn't open the file")
        input.use {
            val data = it.readBytes()
            if (data.size > 8 * 1024 * 1024) throw IllegalArgumentException("File is too big")
            return data
        }
    }

    private fun runInstall(work: () -> PluginStore.Plugin) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                val p = withContext(Dispatchers.IO) { work() }
                message = "Installed ${p.name} ${p.version}"
                messageOk = true
            } catch (e: PluginStore.NativeConsent) {
                consent = e
            } catch (e: Exception) {
                message = e.message ?: "Install failed"
                messageOk = false
                errorPopup = message
            }
            busy = false
            tick++
        }
    }

    private var tab by mutableIntStateOf(0) // 0 = Installed, 1 = Store
    private var storeLoading by mutableStateOf(false)
    private var storeLoaded by mutableStateOf(false)
    private var storeItems by mutableStateOf<List<dev.sparkynox.sparkytube.net.PanelClient.StorePlugin>>(emptyList())
    private var storeError by mutableStateOf("")

    private fun refreshStore() {
        if (storeLoading) return
        storeLoading = true
        storeError = ""
        lifecycleScope.launch {
            val remote = withContext(Dispatchers.IO) { dev.sparkynox.sparkytube.net.PanelClient.fetchPlugins() }
            val bundled = withContext(Dispatchers.IO) { NativePlugins.bundledStoreEntries(this@PluginsActivity) }
            val remoteIds = remote.map { it.id }.toSet()
            val merged = bundled.filter { it.id !in remoteIds } + remote
            storeItems = merged
            storeLoaded = true
            storeLoading = false
            if (merged.isEmpty()) storeError = "No plugins in the store yet (or panel unreachable)."
        }
    }

    @Composable
    private fun PluginIcon(model: String, name: String) {
        val cs = MaterialTheme.colorScheme
        val mod = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(cs.secondaryContainer)
        if (model.isNotBlank()) {
            val data: Any = if (model.startsWith("/")) java.io.File(model) else model
            coil.compose.AsyncImage(
                model = data,
                contentDescription = name,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = mod,
            )
        } else {
            Box(mod, contentAlignment = Alignment.Center) {
                Text(
                    name.take(1).uppercase().ifBlank { "P" },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSecondaryContainer,
                )
            }
        }
    }

    @Composable
    private fun PluginsScreen() {
        @Suppress("UNUSED_VARIABLE") val t = tick
        val plugins = PluginStore.list(this)
        val installedIds = remember(plugins) { plugins.map { it.id }.toSet() }
        var urlDialog by remember { mutableStateOf(false) }
        var codeDialog by remember { mutableStateOf(false) }
        var removing by remember { mutableStateOf<PluginStore.Plugin?>(null) }

        androidx.compose.runtime.LaunchedEffect(tab) {
            if (tab == 1 && !storeLoaded) refreshStore()
        }

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Text(
                        "Plugins", Modifier.weight(1f).padding(start = 4.dp),
                        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
                    )
                    if (tab == 1) {
                        TextButton(onClick = { refreshStore() }, enabled = !storeLoading) {
                            Text(if (storeLoading) "Loading…" else "Refresh")
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val isInstalled = tab == 0
                    if (isInstalled) {
                        Button(onClick = { tab = 0 }, Modifier.weight(1f)) { Text("Installed (${plugins.size})") }
                        FilledTonalButton(onClick = { tab = 1 }, Modifier.weight(1f)) { Text("Store") }
                    } else {
                        FilledTonalButton(onClick = { tab = 0 }, Modifier.weight(1f)) { Text("Installed (${plugins.size})") }
                        Button(onClick = { tab = 1 }, Modifier.weight(1f)) { Text("Store") }
                    }
                }

                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (tab == 0) {
                        item(key = "install") {
                            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("Install a DEX plugin", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "Native Kotlin/DEX plugins (.dex, .zip, .jar with classes.dex + optional icon.png) run directly inside Compose SparkyTube. Only install ones you trust.",
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        FilledTonalButton(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !busy) { Text("File") }
                                        FilledTonalButton(onClick = { urlDialog = true }, enabled = !busy) { Text("Link") }
                                        FilledTonalButton(onClick = { tab = 1 }, enabled = !busy) { Text("Store") }
                                    }
                                    if (busy) Text("Installing…", style = MaterialTheme.typography.bodySmall)
                                    if (message.isNotBlank()) Text(
                                        message, style = MaterialTheme.typography.bodySmall,
                                        color = if (messageOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                        if (plugins.isEmpty()) item(key = "empty") {
                            Text(
                                "Nothing installed yet. Check the Store tab or install a .dex/.zip/.jar file.",
                                Modifier.padding(8.dp),
                                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        items(plugins, key = { it.id }) { p ->
                            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        PluginIcon(p.icon, p.name)
                                        Column(Modifier.weight(1f)) {
                                            Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                listOf(p.version, p.author, if (p.kind == "native") "DEX" else p.kind.uppercase())
                                                    .filter { it.isNotBlank() }.joinToString(" • "),
                                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Switch(checked = p.enabled, onCheckedChange = {
                                            PluginStore.setEnabled(this@PluginsActivity, p.id, it)
                                            tick++
                                        })
                                    }
                                    if (p.description.isNotBlank()) Text(p.description, style = MaterialTheme.typography.bodyMedium)
                                    if (p.permissions.isNotEmpty()) Text(
                                        "Can use: " + p.permissions.joinToString(", "),
                                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    TextButton(onClick = { removing = p }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
                                }
                            }
                        }
                    } else {
                        if (message.isNotBlank()) item(key = "store-msg") {
                            Text(
                                message, Modifier.padding(horizontal = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (messageOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        }
                        if (storeLoading && storeItems.isEmpty()) item(key = "store-loading") {
                            Text("Loading plugin store…", Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else if (storeItems.isEmpty()) item(key = "store-empty") {
                            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Plugin Store", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        storeError.ifBlank { "No plugins available yet." },
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FilledTonalButton(onClick = { refreshStore() }, enabled = !storeLoading) { Text("Retry") }
                                }
                            }
                        }
                        items(storeItems, key = { it.id }) { sp ->
                            val already = sp.id in installedIds
                            Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        PluginIcon(sp.iconUrl, sp.name)
                                        Column(Modifier.weight(1f)) {
                                            Text(sp.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                            Text(
                                                listOf("v${sp.version}", sp.author, sp.kind.uppercase())
                                                    .filter { it.isNotBlank() }.joinToString(" • "),
                                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        Button(
                                            onClick = {
                                                runInstall {
                                                    if (sp.url.startsWith(NativePlugins.BUNDLED_URL_PREFIX)) {
                                                        PluginStore.installFromAsset(this@PluginsActivity, sp.url.removePrefix(NativePlugins.BUNDLED_URL_PREFIX))
                                                    } else {
                                                        PluginStore.installFromUrl(this@PluginsActivity, sp.url, sp.iconUrl)
                                                    }
                                                }
                                            },
                                            enabled = !busy,
                                        ) {
                                            Text(if (already) "Update" else "Install")
                                        }
                                    }
                                    if (sp.description.isNotBlank()) Text(sp.description, style = MaterialTheme.typography.bodyMedium)
                                    if (sp.permissions.isNotEmpty()) Text(
                                        "Permissions: " + sp.permissions.joinToString(", "),
                                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (urlDialog) {
            var url by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { urlDialog = false },
                title = { Text("Install from link") },
                text = {
                    OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("https://…") }, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = {
                    TextButton(onClick = {
                        urlDialog = false
                        val u = url.trim()
                        if (u.isNotEmpty()) runInstall { PluginStore.installFromUrl(this@PluginsActivity, u) }
                    }) { Text("Install") }
                },
                dismissButton = { TextButton(onClick = { urlDialog = false }) { Text("Cancel") } },
            )
        }
        if (codeDialog) {
            var code by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { codeDialog = false },
                title = { Text("Paste userscript") },
                text = {
                    OutlinedTextField(code, { code = it }, minLines = 6, maxLines = 12, modifier = Modifier.fillMaxWidth())
                },
                confirmButton = {
                    TextButton(onClick = {
                        codeDialog = false
                        if (code.isNotBlank()) runInstall { PluginStore.install(this@PluginsActivity, PluginStore.parseUserscript(code)) }
                    }) { Text("Install") }
                },
                dismissButton = { TextButton(onClick = { codeDialog = false }) { Text("Cancel") } },
            )
        }
        errorPopup?.let { text ->
            dev.sparkynox.sparkytube.ui.MessagePopup(
                emote = dev.sparkynox.sparkytube.ui.Emote.PLUGIN_ERROR,
                title = "Plugin error",
                message = text,
                onConfirm = { errorPopup = null },
            )
        }
        consent?.let { c ->
            AlertDialog(
                onDismissRequest = { consent = null },
                title = { Text("Native DEX plugin") },
                text = { Text("This DEX plugin gets full access to SparkyTube: the screen, the player, files, network and your login. Nothing is restricted. Install only if you trust where it came from.") },
                confirmButton = {
                    TextButton(onClick = {
                        consent = null
                        runInstall { PluginStore.installAuto(this@PluginsActivity, c.bytes, c.name, allowNative = true, iconUrl = c.iconUrl) }
                    }) { Text("Install") }
                },
                dismissButton = { TextButton(onClick = { consent = null }) { Text("Cancel") } },
            )
        }
        removing?.let { p ->
            AlertDialog(
                onDismissRequest = { removing = null },
                title = { Text("Remove ${p.name}?") },
                text = { Text("Its data is deleted too.") },
                confirmButton = {
                    TextButton(onClick = {
                        PluginStore.remove(this@PluginsActivity, p.id)
                        removing = null
                        tick++
                    }) { Text("Remove") }
                },
                dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
            )
        }
    }
}
