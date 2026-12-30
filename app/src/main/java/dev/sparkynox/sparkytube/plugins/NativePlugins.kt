package dev.sparkynox.sparkytube.plugins

import android.content.Context
import android.os.Handler
import android.os.Looper
import dalvik.system.DexClassLoader
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.ui.UiText
import dev.sparkynox.sparkytube.plugins.api.PluginHost
import dev.sparkynox.sparkytube.plugins.api.SparkyPlugin
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

// native plugins: a .dex, or a .jar/.zip/.apk with classes.dex inside (+ optional plugin.json).
// they run inside the app process with the app's full access, no permission checks
object NativePlugins {

    const val DEFAULT_MAIN = "SparkyPluginMain"
    private const val TAG = "NativePlugin"

    class Parsed(
        val id: String,
        val name: String,
        val version: String,
        val author: String,
        val description: String,
        val permissions: List<String>,
        val main: String,
        val jar: ByteArray,
        val iconUrl: String = "",
        val iconBytes: ByteArray? = null,
    )

    // kotlin.* comes from the plugin's own dex first. the app's copy is shrunk by R8,
    // so it can't be trusted to have what the plugin needs
    private class PluginClassLoader(path: String, parent: ClassLoader) :
        DexClassLoader(path, null, null, parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            if (name.startsWith("kotlin.") || name.startsWith("kotlinx.")) {
                synchronized(this) {
                    findLoadedClass(name)?.let { return it }
                    try {
                        return findClass(name)
                    } catch (_: ClassNotFoundException) {
                    }
                }
            }
            return super.loadClass(name, resolve)
        }
    }

    private class Loaded(val id: String, val plugin: SparkyPlugin)

    private val lock = Any()
    private val loaded = ArrayList<Loaded>()
    private val main = Handler(Looper.getMainLooper())

    private fun isDex(b: ByteArray) =
        b.size > 8 && b[0] == 'd'.code.toByte() && b[1] == 'e'.code.toByte() && b[2] == 'x'.code.toByte() && b[3] == '\n'.code.toByte()

    private fun isZip(b: ByteArray) =
        b.size > 3 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()

    fun looksNative(bytes: ByteArray): Boolean {
        if (isDex(bytes)) return true
        if (!isZip(bytes)) return false
        var n = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (n++ < 5000) {
                val e = z.nextEntry ?: break
                if (e.name == "classes.dex") return true
            }
        }
        return false
    }

    private fun idFromName(fileName: String?): String {
        val base = (fileName ?: "").substringAfterLast('/').substringBeforeLast('.').lowercase()
            .replace(Regex("[^a-z0-9._-]"), "-").trim('-', '.', '_')
        if (base.length < 3) throw IllegalArgumentException("Can't tell the plugin id. Add a plugin.json with an id, or name the file like my-plugin.dex")
        return base.take(40)
    }

    fun parse(bytes: ByteArray, fileName: String?): Parsed {
        if (isDex(bytes)) {
            val id = idFromName(fileName)
            val bos = ByteArrayOutputStream()
            ZipOutputStream(bos).use { z ->
                z.putNextEntry(ZipEntry("classes.dex"))
                z.write(bytes)
                z.closeEntry()
            }
            return Parsed(id, id, "1.0", "", "", emptyList(), DEFAULT_MAIN, bos.toByteArray())
        }

        var manifest: String? = null
        var iconBytes: ByteArray? = null
        var hasDex = false
        var n = 0
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (n++ < 5000) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val base = e.name.substringAfterLast('/').lowercase()
                if (e.name == "classes.dex") hasDex = true
                if (e.name == "plugin.json") {
                    val d = z.readBytes()
                    if (d.size > 64 * 1024) throw IllegalArgumentException("plugin.json is too big")
                    manifest = String(d, Charsets.UTF_8)
                } else if (iconBytes == null && base in setOf("icon.png", "icon.webp", "icon.jpg", "icon.jpeg")) {
                    val d = z.readBytes()
                    if (d.size in 1..(512 * 1024)) iconBytes = d
                }
            }
        }
        if (!hasDex) throw IllegalArgumentException("classes.dex is missing in the file")

        val m = manifest?.let { JSONObject(it) }
        val perms = ArrayList<String>()
        val arr = m?.optJSONArray("permissions") ?: JSONArray()
        for (i in 0 until arr.length()) perms.add(arr.getString(i))
        val id = m?.optString("id").orEmpty().ifBlank { idFromName(fileName) }
        val iconUrl = m?.optString("iconUrl").orEmpty().ifBlank { m?.optString("icon").orEmpty() }
            .trim().takeIf { it.startsWith("https://") }.orEmpty()
        return Parsed(
            id = id,
            name = m?.optString("name").orEmpty().ifBlank { id },
            version = m?.optString("version", "1.0") ?: "1.0",
            author = m?.optString("author", "") ?: "",
            description = m?.optString("description", "") ?: "",
            permissions = perms,
            main = m?.optString("main").orEmpty().ifBlank { DEFAULT_MAIN },
            jar = bytes,
            iconUrl = iconUrl,
            iconBytes = iconBytes,
        )
    }

    // ad / tracker domains found inside a plugin file (dex, js, json), checked against the block lists
    fun adHosts(c: Context, jar: ByteArray): List<String> {
        val engine = dev.sparkynox.sparkytube.adblock.AdBlockEngine.getInstance(c)
        val found = LinkedHashSet<String>()
        var n = 0
        ZipInputStream(ByteArrayInputStream(jar)).use { z ->
            while (n++ < 5000 && found.size < 5) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                val name = e.name.lowercase()
                val dex = name.endsWith(".dex")
                val text = name.endsWith(".js") || name.endsWith(".json") || name.endsWith(".html") || name.endsWith(".txt")
                if (!dex && !text) continue
                val data = z.readBytes()
                if (data.size > 32 * 1024 * 1024) continue
                found.addAll(if (dex) engine.findBlockedHostsInBytes(data) else engine.findBlockedHosts(String(data, Charsets.UTF_8)))
            }
        }
        return found.toList().take(5)
    }

    // makes sure the main class exists and really extends SparkyPlugin before we keep anything
    fun validate(c: Context, jar: File, mainClass: String) {
        val cl = PluginClassLoader(jar.absolutePath, c.classLoader)
        val cls = try {
            cl.loadClass(mainClass)
        } catch (e: ClassNotFoundException) {
            throw IllegalArgumentException("Main class \"$mainClass\" not found in the dex")
        } catch (e: Throwable) {
            throw IllegalArgumentException("Couldn't load \"$mainClass\": ${e.javaClass.simpleName} ${e.message}")
        }
        if (!SparkyPlugin::class.java.isAssignableFrom(cls)) {
            throw IllegalArgumentException("\"$mainClass\" must extend SparkyPlugin")
        }
    }

    // no permission checks here, native plugins already run with the app's full access
    private class Host(
        private val c: Context,
        private val id: String,
        private val base: PluginBridge.Host
    ) : PluginHost {
        override fun context(): Context = c.applicationContext
        override fun toast(message: String) { main.post { base.toast(message.take(200)) } }
        override fun videoInfoJson(): String = base.videoInfoJson()
        override fun downloadCurrent() { main.post { base.downloadCurrent() } }
        override fun openUrl(url: String) { main.post { base.openUrl(url) } }
        override fun runOnUi(r: Runnable) { main.post(r) }
        override fun evaluateJs(js: String) { main.post { base.webView().evaluateJavascript(js, null) } }
        override fun setUiText(key: String, value: String?) { main.post { UiText.set(key, value) } }
        override fun activity() = base.activity()
        override fun webView() = base.webView()
        override fun player() = base.controller()
        override fun log(message: String) { LogRecorder.i(TAG, "$id: ${message.take(300)}") }
        override fun storageGet(key: String): String? = PluginStore.dataGet(c, id, key)
        override fun storageSet(key: String, value: String): Boolean = PluginStore.dataSet(c, id, key, value)
    }

    // (re)loads every enabled native plugin. call on the main thread
    fun start(c: Context, base: PluginBridge.Host) {
        synchronized(lock) {
            unloadAll()
            // the admin can switch plugins, or just native ones, off in remote_config.json
            if (!dev.sparkynox.sparkytube.net.RemoteConfig.isEnabled("plugins") ||
                !dev.sparkynox.sparkytube.net.RemoteConfig.isEnabled("native_plugins")) return
            PluginStore.list(c).filter { it.enabled && it.kind == "native" }.forEach { p ->
                try {
                    val d = PluginStore.dirOf(c, p.id)
                    val mainClass = JSONObject(File(d, "meta.json").readText()).optString("main", DEFAULT_MAIN)
                    val cl = PluginClassLoader(File(d, "plugin.jar").absolutePath, c.classLoader)
                    val plugin = cl.loadClass(mainClass).getDeclaredConstructor().newInstance() as SparkyPlugin
                    plugin.onLoad(Host(c, p.id, base))
                    loaded.add(Loaded(p.id, plugin))
                    LogRecorder.i(TAG, "loaded ${p.id}")
                } catch (t: Throwable) {
                    LogRecorder.w(TAG, "${p.id} failed to load", t)
                }
            }
        }
    }

    private fun unloadAll() {
        loaded.forEach {
            try { it.plugin.onUnload() } catch (t: Throwable) { LogRecorder.w(TAG, "${it.id} onUnload failed", t) }
        }
        loaded.clear()
        dev.sparkynox.sparkytube.plugins.api.PluginHooks.clearAll()
        // text a plugin changed goes back to normal, plugins that are still on set it again in onLoad
        UiText.clearAll()
    }

    const val BUNDLED_DIR = "default_plugins"
    const val BUNDLED_URL_PREFIX = "bundled://"

    /** Auto-installs bundled default DEX plugins once per version (unless the user explicitly removed them). */
    fun installBundledDefaults(c: Context) {
        val names = try {
            c.assets.list(BUNDLED_DIR)?.filter { it.endsWith(".zip") || it.endsWith(".jar") || it.endsWith(".dex") }.orEmpty()
        } catch (_: Throwable) {
            return
        }
        if (names.isEmpty()) return
        for (fileName in names) {
            try {
                val bytes = c.assets.open("$BUNDLED_DIR/$fileName").use { it.readBytes() }
                val parsed = parse(bytes, fileName)
                if (PluginStore.wasUserRemoved(c, parsed.id)) continue
                val alreadyDir = PluginStore.dirOf(c, parsed.id)
                val installedVer = PluginStore.installedBundledVersion(c, parsed.id)
                if (alreadyDir.exists() && installedVer == parsed.version) continue
                PluginStore.installNative(c, parsed)
                PluginStore.markBundledInstalled(c, parsed.id, parsed.version)
                LogRecorder.i(TAG, "installed bundled default plugin ${parsed.id} v${parsed.version}")
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "failed to install bundled plugin $fileName", t)
            }
        }
    }

    /** Lists bundled plugins for the Store tab so users can see/reinstall them even without a Panel entry. */
    fun bundledStoreEntries(c: Context): List<dev.sparkynox.sparkytube.net.PanelClient.StorePlugin> {
        val names = try {
            c.assets.list(BUNDLED_DIR)?.filter { it.endsWith(".zip") || it.endsWith(".jar") || it.endsWith(".dex") }.orEmpty()
        } catch (_: Throwable) {
            return emptyList()
        }
        if (names.isEmpty()) return emptyList()
        val iconDir = File(c.cacheDir, "bundled_plugin_icons").apply { mkdirs() }
        return names.mapNotNull { fileName ->
            try {
                val bytes = c.assets.open("$BUNDLED_DIR/$fileName").use { it.readBytes() }
                val parsed = parse(bytes, fileName)
                val iconPath = if (parsed.iconBytes != null && parsed.iconBytes.isNotEmpty()) {
                    val f = File(iconDir, "${parsed.id}.img")
                    if (!f.exists() || f.length().toInt() != parsed.iconBytes.size) f.writeBytes(parsed.iconBytes)
                    f.absolutePath
                } else parsed.iconUrl
                dev.sparkynox.sparkytube.net.PanelClient.StorePlugin(
                    id = parsed.id,
                    name = parsed.name,
                    version = parsed.version,
                    author = parsed.author,
                    description = parsed.description,
                    url = "$BUNDLED_URL_PREFIX$fileName",
                    permissions = parsed.permissions,
                    iconUrl = iconPath,
                    kind = "dex",
                )
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "failed to read bundled store entry $fileName", t)
                null
            }
        }
    }

    fun emit(name: String, dataJson: String) {
        val list = synchronized(lock) { ArrayList(loaded) }
        for (l in list) {
            try {
                l.plugin.onEvent(name, dataJson)
            } catch (t: Throwable) {
                LogRecorder.w(TAG, "${l.id} crashed on $name", t)
            }
        }
    }
}
