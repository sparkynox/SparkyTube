package dev.sparkynox.sparkytube.settings

import android.content.Context
import android.net.Uri
import dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist
import dev.sparkynox.sparkytube.homefeed.HiddenVideos
import dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs
import dev.sparkynox.sparkytube.lunokit.glass.LunoGlass
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exports and restores SparkyTube settings, hidden-feed filters, SponsorBlock
 * categories, ambient glow, Luno Glass, and network preferences as a single JSON file.
 */
object SettingsBackup {

    private val PREF_FILES = listOf(
        "sparkytube_settings",
        "sparky_hidden_videos",
        "sparky_ambient",
        "sparky_glass",
        "sparky_net",
    )

    fun exportToJson(context: Context): String {
        val root = JSONObject()
        root.put("format", "sparkytube-backup-v1")
        root.put("exportedAt", System.currentTimeMillis())

        val files = JSONObject()
        for (name in PREF_FILES) {
            val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val entries = JSONObject()
            for ((key, value) in sp.all) {
                val entry = JSONObject()
                when (value) {
                    is Boolean -> { entry.put("t", "b"); entry.put("v", value) }
                    is Int -> { entry.put("t", "i"); entry.put("v", value) }
                    is Long -> { entry.put("t", "l"); entry.put("v", value) }
                    is Float -> { entry.put("t", "f"); entry.put("v", value.toDouble()) }
                    is String -> { entry.put("t", "s"); entry.put("v", value) }
                    is Set<*> -> {
                        entry.put("t", "ss")
                        val arr = JSONArray()
                        value.filterIsInstance<String>().forEach { arr.put(it) }
                        entry.put("v", arr)
                    }
                    else -> continue
                }
                entries.put(key, entry)
            }
            files.put(name, entries)
        }
        root.put("prefs", files)
        return root.toString(2)
    }

    fun exportToUri(context: Context, uri: Uri): Result<Unit> = runCatching {
        val json = exportToJson(context)
        val out = context.contentResolver.openOutputStream(uri)
            ?: error("Couldn't open destination file")
        out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
    }

    fun importFromUri(context: Context, uri: Uri): Result<Int> = runCatching {
        val input = context.contentResolver.openInputStream(uri)
            ?: error("Couldn't read selected file")
        val text = input.use { it.readBytes().toString(Charsets.UTF_8) }
        importFromJson(context, text)
    }

    fun importFromJson(context: Context, rawJson: String): Int {
        val root = JSONObject(rawJson)
        val files = root.optJSONObject("prefs") ?: error("Invalid backup file")
        var restoredCount = 0

        for (name in PREF_FILES) {
            val entries = files.optJSONObject(name) ?: continue
            val sp = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val ed = sp.edit()
            val keys = entries.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = entries.optJSONObject(key) ?: continue
                when (entry.optString("t")) {
                    "b" -> ed.putBoolean(key, entry.optBoolean("v"))
                    "i" -> ed.putInt(key, entry.optInt("v"))
                    "l" -> ed.putLong(key, entry.optLong("v"))
                    "f" -> ed.putFloat(key, entry.optDouble("v", 0.0).toFloat())
                    "s" -> ed.putString(key, entry.optString("v"))
                    "ss" -> {
                        val arr = entry.optJSONArray("v") ?: JSONArray()
                        val set = HashSet<String>()
                        for (i in 0 until arr.length()) set.add(arr.optString(i))
                        ed.putStringSet(key, set)
                    }
                    else -> continue
                }
                restoredCount++
            }
            ed.apply()
        }

        // Refresh in-memory reactive state so toggles update live without restarting.
        UiPrefs.load(context)
        SettingsPrefs.applyThemeMode(context)
        HiddenVideos.reload(context)
        AiSlopBlocklist.init(context)
        AmbientPrefs.init(context)
        LunoGlass.init(context)
        ContentRegion.init(context)
        return restoredCount
    }
}
