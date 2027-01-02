package dev.sparkynox.sparkytube.settings

import android.content.Intent
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog as M3AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.foundation.layout.height
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.sparkynox.sparkytube.MainActivity
import dev.sparkynox.sparkytube.download.DownloadQueue
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.ui.SparkyTheme
import kotlinx.coroutines.launch

// Settings, in Compose. Same rows and the same SettingsPrefs calls as the old HTML screen,
// drawn natively: category home first, then one page per category.
class SettingsComposeActivity : AppCompatActivity() {

    private class Item(
        val id: String,
        val type: String,                    // toggle | choice | link | info | css
        val title: String,
        val icon: String,
        val sub: () -> String = { "" },
        val value: () -> Any? = { null },
        val options: List<Pair<String, String>> = emptyList(),
        val enabled: () -> Boolean = { true },
        val set: (String) -> Unit = {},
        val run: () -> Unit = {}
    )

    private class Section(val key: String, val title: String, val icon: String, val sub: String, val items: List<Item>)

    companion object {
        const val EXTRA_OPEN_SECTION = "open_section"
    }

    // bumped whenever a value changed, so rows re-read their summary/value lambdas
    private var tick by mutableIntStateOf(0)
    private var openKey by mutableStateOf<String?>(null)
    private var searchQuery by mutableStateOf("")
    private var choiceFor by mutableStateOf<Item?>(null)
    private var cssOpen by mutableStateOf(false)
    private var lockDialog by mutableStateOf<String?>(null)
    private var iconPickerOpen by mutableStateOf(false)
    private var customIconOpen by mutableStateOf(false)
    private var uiStudioOpen by mutableStateOf(false)
    private var lyricsStudioOpen by mutableStateOf(false)

    private val exportBackupLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        SettingsBackup.exportToUri(this, uri)
            .onSuccess {
                android.widget.Toast.makeText(this, "Settings backup saved", android.widget.Toast.LENGTH_SHORT).show()
            }
            .onFailure { e ->
                android.widget.Toast.makeText(this, "Export failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
    }

    private val importBackupLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        SettingsBackup.importFromUri(this, uri)
            .onSuccess { count ->
                tick++
                android.widget.Toast.makeText(this, "Restored $count setting(s)", android.widget.Toast.LENGTH_SHORT).show()
            }
            .onFailure { e ->
                android.widget.Toast.makeText(this, "Import failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            }
    }

    private val sections: List<Section> by lazy { buildSections() }

    private val developerSection by lazy {
        val prefs = getSharedPreferences("developer", MODE_PRIVATE)
        fun ask(key: String, title: String) {
            val box = android.widget.EditText(this).apply { setText(prefs.getString(key, "")) }
            AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton("Save") { _, _ ->
                    prefs.edit().putString(key, box.text.toString().trim()).apply()
                    tick++
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        val backupOpts = dev.sparkynox.sparkytube.extractor.LazyAria.backupOptions()
        Section("developer", "Developer Options", "code", "Testing & backup yt-dlp servers", listOf(
            toggle("aria_on", "Use LazyAria server", "code", "Testing. Falls back to the normal extractor",
                { prefs.getBoolean("aria_on", false) }, { on -> prefs.edit().putBoolean("aria_on", on).apply(); tick++ }),
            link("aria_url", "Server URL", "code", { prefs.getString("aria_url", "").orEmpty().ifEmpty { "Not set" } }) { ask("aria_url", "Server URL") },
            link("aria_key", "Server key", "code", { if (prefs.getString("aria_key", "").isNullOrEmpty()) "Not set" else "Saved" }) { ask("aria_key", "Server key") },
            toggle("backup_on", "Use BackUp Servers", "code", "Use built-in LazyAria yt-dlp backup servers to resolve videos",
                { prefs.getBoolean(dev.sparkynox.sparkytube.extractor.LazyAria.PREF_BACKUP_ON, false) },
                { on -> prefs.edit().putBoolean(dev.sparkynox.sparkytube.extractor.LazyAria.PREF_BACKUP_ON, on).apply(); tick++ }),
            choice("backup_server", "Backup server", "code", backupOpts,
                get = { prefs.getString(dev.sparkynox.sparkytube.extractor.LazyAria.PREF_BACKUP_CHOICE, "auto").orEmpty().ifBlank { "auto" } },
                set = { v -> prefs.edit().putString(dev.sparkynox.sparkytube.extractor.LazyAria.PREF_BACKUP_CHOICE, v).apply(); tick++ },
                sub = { cur -> backupOpts.firstOrNull { it.first == cur }?.second ?: "Auto (random)" },
                enabled = { prefs.getBoolean(dev.sparkynox.sparkytube.extractor.LazyAria.PREF_BACKUP_ON, false) },
            ),
            link("custom_icon_importer", "Custom App Icon Importer", "image",
                { "Crop, rotate, add YT badge, save PNG or pin a Home Screen shortcut" }) {
                customIconOpen = true
            },
        ))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openKey = intent?.getStringExtra(EXTRA_OPEN_SECTION)?.ifBlank { null }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openKey != null) openKey = null else finish()
            }
        })

        setContentView(ComposeView(this).apply {
            setContent { SparkyTheme { SettingsRoot() } }
        })

        // so "System update" can say up to date / available right away
        lifecycleScope.launch {
            dev.sparkynox.sparkytube.update.UpdateManager.checkNow(this@SettingsComposeActivity)
            tick++
        }
    }

    override fun onResume() {
        super.onResume()
        tick++
    }

    private fun toggle(id: String, title: String, icon: String, sub: String, get: () -> Boolean, set: (Boolean) -> Unit) =
        Item(id, "toggle", title, icon, sub = { sub }, value = get, set = { set(it == "true") })

    private fun choice(
        id: String, title: String, icon: String, options: List<Pair<String, String>>,
        get: () -> String, set: (String) -> Unit,
        sub: (String) -> String = { "" }, enabled: () -> Boolean = { true }
    ) = Item(id, "choice", title, icon, sub = { sub(get()) }, value = get, options = options, enabled = enabled, set = set)

    private fun link(id: String, title: String, icon: String, sub: () -> String, run: () -> Unit) =
        Item(id, "link", title, icon, sub = sub, run = run)

    private fun info(id: String, title: String, icon: String, sub: () -> String) =
        Item(id, "info", title, icon, sub = sub)

    private fun open(cls: Class<*>) = startActivity(Intent(this, cls))

    private fun buildSections(): List<Section> {
        val p = SettingsPrefs
        return listOf(
            Section("features", "Features", "shield", "Ad blocking, SponsorBlock, dislike counts", listOf(
                toggle("adblock", "Ad blocking", "shield", "Blocks ad and tracker domains, hides ad slots",
                        { p.isAdBlockEnabled(this) }, { p.setAdBlockEnabled(this, it) }),
                toggle("blocklistupdate", "Better ad block list", "shield",
                        "Keeps the block list fresh from GitHub, only changed files download",
                        { p.isBlocklistAutoUpdateEnabled(this) }, {
                            p.setBlocklistAutoUpdateEnabled(this, it)
                            if (it) dev.sparkynox.sparkytube.adblock.BlocklistUpdater.schedule(this)
                        }),
                toggle("sponsorblock", "SponsorBlock", "skip", "Skips sponsors, self-promo and reminders for you",
                        { p.isSponsorBlockEnabled(this) }, { p.setSponsorBlockEnabled(this, it) }),
                toggle("ryd", "Return YouTube Dislike", "zap",
                        "Like and dislike counts on the watch page. Sends the video id to returnyoutubedislikeapi.com",
                        { p.isDislikeCountEnabled(this) }, { p.setDislikeCountEnabled(this, it) }),
                toggle("dearrow", "DeArrow (anti-clickbait)", "zap",
                        "Replaces clickbait titles & thumbnails using SponsorBlock's DeArrow API",
                        { p.isDeArrowEnabled(this) }, { p.setDeArrowEnabled(this, it) }),
                toggle("brainrot_filter", "Filter AI brainrot & slop", "shield",
                        "Hides AI brainrot, slop, and spammy meme titles across Home, Shorts, Up Next, and Mix",
                        { dev.sparkynox.sparkytube.homefeed.HiddenVideos.init(this); dev.sparkynox.sparkytube.homefeed.HiddenVideos.brainrotFilterEnabled },
                        { dev.sparkynox.sparkytube.homefeed.HiddenVideos.setBrainrotFilter(this, it) }),
                toggle("aislist_enabled", "Community AI blocklist (AiSList)", "shield",
                        "Blocks 93k+ community-reported AI slop channels (aisloplist.com, CC BY-NC 4.0)",
                        { dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.init(this); dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.enabled },
                        { dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.setEnabled(this, it) }),
                link("aislist_sync", "Update AI blocklist", "shield", {
                    dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.init(this)
                    dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.statusText()
                }) {
                    android.widget.Toast.makeText(this, "Updating AI slop blocklist…", android.widget.Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val res = dev.sparkynox.sparkytube.homefeed.AiSlopBlocklist.refreshNow(this@SettingsComposeActivity)
                        res.onSuccess { count ->
                            android.widget.Toast.makeText(this@SettingsComposeActivity, "Updated: $count AI slop channels blocked", android.widget.Toast.LENGTH_SHORT).show()
                            tick++
                        }.onFailure { err ->
                            android.widget.Toast.makeText(this@SettingsComposeActivity, "Update failed: ${err.message}", android.widget.Toast.LENGTH_LONG).show()
                            tick++
                        }
                    }
                },
                link("muted_words", "Muted feed words", "shield", {
                    dev.sparkynox.sparkytube.homefeed.HiddenVideos.init(this)
                    val n = dev.sparkynox.sparkytube.homefeed.HiddenVideos.mutedWords.size
                    if (n == 0) "Add words or hashtags to hide from your feed" else "$n muted word(s)"
                }) {
                    dev.sparkynox.sparkytube.homefeed.HiddenVideos.init(this)
                    val box = android.widget.EditText(this).apply {
                        hint = "One word or phrase per line"
                        minLines = 3
                        setText(dev.sparkynox.sparkytube.homefeed.HiddenVideos.mutedWords.joinToString("\n"))
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Muted feed words")
                        .setMessage("Any video or short matching these words (one per line) will be hidden.")
                        .setView(box)
                        .setPositiveButton("Save") { _, _ ->
                            val list = box.text.toString().split('\n', ',')
                            dev.sparkynox.sparkytube.homefeed.HiddenVideos.setMutedWords(this, list)
                            tick++
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                },
            )),
            Section("privacy", "Privacy", "shield", "Incognito, app lock, panic lock", listOf(
                toggle(
                    "incognito", "Incognito mode", "shield",
                    "Anonymous mode: blocks history, likes, subs, comments, playlists, stats & telemetry. Auto-resets on restart.",
                    { dev.sparkynox.sparkytube.privacy.IncognitoMode.enabled },
                    { on ->
                        dev.sparkynox.sparkytube.privacy.IncognitoMode.set(on)
                        tick++
                    },
                ),
                link("applock", "App lock", "shield", {
                    val pv = dev.sparkynox.sparkytube.privacy.Privacy
                    if (pv.lockEnabled(this)) "On · ${pv.mode(this).name.lowercase()}" else "Protect the app with a password, PIN or pattern"
                }) { lockDialog = "lock" },
                link("locklook", "Lock screen look", "image", {
                    val l = dev.sparkynox.sparkytube.privacy.Privacy.look(this)
                    if (l.path == null) "Put a photo or a video behind the lock screen" else if (l.video) "Video background" else "Photo background"
                }) { lockDialog = "look" },
                link("paniclock", "Panic lock", "zap", {
                    if (dev.sparkynox.sparkytube.privacy.Privacy.panicSet(this)) "Set" else "A second code that wipes the app data"
                }) { lockDialog = "panic" },
            )),
            Section("youtube", "YouTube", "ext", "Region switcher, Reina Core v1.0.0, PO token engine, related videos", listOf(
                choice(
                    "content_region",
                    "Content region",
                    "globe",
                    ContentRegion.settingsOptions(),
                    { ContentRegion.selected },
                    { picked ->
                        ContentRegion.set(this, picked)
                        tick++
                        android.widget.Toast.makeText(
                            this,
                            "Region set to ${ContentRegion.label(picked)}",
                            android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    },
                    sub = {
                        "${ContentRegion.label(it)} • Switches Home, Trending, Shorts & Search region"
                    },
                ),
                toggle(
                    "region_isolate",
                    "Region-only feed (ignore account)",
                    "shield",
                    "Skips account cookie & visitorData on Home, Trending & Shorts when a custom region is picked. Likes, Subs & History stay signed in.",
                    { ContentRegion.isolateFeed },
                    { on -> ContentRegion.setIsolateFeed(this, on) },
                ),
                choice(
                    "potengine",
                    "JS / PO Token Engine",
                    "sliders",
                    listOf(
                        "WEBVIEW" to "WebView (default)",
                        "AUTO" to "Auto (Reina -> WebView)",
                        "REINA" to "Reina Engine v1.0.0 (QuickJS)",
                    ),
                    { dev.sparkynox.sparkytube.extractor.PoTokenService.getEngineMode(this).name },
                    { picked ->
                        val mode = dev.sparkynox.sparkytube.extractor.PoTokenService.EngineMode.valueOf(picked)
                        dev.sparkynox.sparkytube.extractor.PoTokenService.setEngineMode(this, mode)
                        tick++
                        android.widget.Toast.makeText(this, "Switched to ${mode.label}", android.widget.Toast.LENGTH_SHORT).show()
                    },
                    sub = {
                        when (it) {
                            "REINA" -> "Experimental QuickJS sandbox (~1 MB RAM). BotGuard PO tokens normally require WebView."
                            "AUTO" -> "Tries Reina Engine v1.0.0 first, then falls back to lightweight WebView automatically"
                            else -> "Lightweight hidden WebView (default, recommended for PO tokens)"
                        }
                    },
                ),
                link("potest", "Test active PO token engine", "play", {
                    val m = dev.sparkynox.sparkytube.extractor.PoTokenService.getEngineMode(this)
                    "Runs on ${m.label} • 6h cached TTL, details in Logs"
                }) {
                    android.widget.Toast.makeText(this, "Testing active engine…", android.widget.Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val r = dev.sparkynox.sparkytube.extractor.PoTokenService.diagnose(this@SettingsComposeActivity)
                        android.widget.Toast.makeText(this@SettingsComposeActivity, r, android.widget.Toast.LENGTH_LONG).show()
                    }
                },
                link("reinatest", "Quick test: Reina Engine v1.0.0", "zap", {
                    "Reina Core v1.0.0 (16 MB QuickJS sandbox) • Verifies Web APIs, timers & heap"
                }) {
                    android.widget.Toast.makeText(this, "Running Reina Core v1.0.0 self-test…", android.widget.Toast.LENGTH_SHORT).show()
                    lifecycleScope.launch {
                        val r = dev.sparkynox.sparkytube.extractor.PoTokenService.runReinaSelfTest()
                        android.widget.Toast.makeText(this@SettingsComposeActivity, r, android.widget.Toast.LENGTH_LONG).show()
                    }
                },
                choice("related", "Related videos fetcher", "list",
                        listOf("AUTO" to "Auto (recommended)", "JAVASCRIPT" to "JavaScript (fastest)", "NEWPIPE" to "NewPipe (most reliable)"),
                        { p.getRelatedVideosFetcher(this).name }, { p.setRelatedVideosFetcher(this, SettingsPrefs.RelatedVideosFetcher.valueOf(it)) },
                        sub = {
                            when (it) {
                                "JAVASCRIPT" -> "JavaScript, fastest, needs the video page loaded"
                                "NEWPIPE" -> "NewPipe, always works, one extra request"
                                else -> "Auto, JavaScript first and NewPipe as backup"
                            }
                        })
            )),
            Section("player", "Player", "play", "Speed, gestures, seekbar, audio and data saver", listOf(
                info("quality", "Video quality", "sliders", { "Smart Auto starts safely (max 360p). Pick 480p–4K manually per video in the player" }),
                toggle("autoquality", "Auto quality switching", "sliders",
                        "Automatically lowers quality on slow networks and upgrades up to 360p when stable",
                        { p.isAutoQualitySwitchEnabled(this) }, { p.setAutoQualitySwitchEnabled(this, it) }),
                toggle("restoresession", "Resume last session on launch", "play",
                        "Reopen the video, queue, and music mode you were watching after closing or crashing the app",
                        { p.isRestoreLastSessionEnabled(this) }, { p.setRestoreLastSessionEnabled(this, it) }),
                toggle("hw_surface_view", "Hardware SurfaceView (low-lag)", "zap",
                        "Direct hardware rendering for smoother video on budget phones (restart app to apply). Keep off for Ambient glow or rounded mini-player",
                        { p.isHardwareSurfaceViewEnabled(this) }, { p.setHardwareSurfaceViewEnabled(this, it) }),
                choice("defspeed", "Default playback speed", "play",
                        listOf("0.5", "0.75", "0.9", "1.0", "1.1", "1.25", "1.5", "1.75", "2.0").map { s ->
                            s to (if (s == "1.0") "1x (Normal)" else "${s.removeSuffix(".0")}x")
                        },
                        { p.getDefaultSpeed(this).toString() },
                        { p.setDefaultSpeed(this, it.toFloatOrNull() ?: 1f) },
                        sub = { "Starting speed for new videos" }),
                toggle("rememberspeed", "Remember last speed", "play",
                        "Automatically save the last playback speed you picked",
                        { p.isRememberSpeedEnabled(this) }, { p.setRememberSpeedEnabled(this, it) }),
                toggle("origaudio", "Always prefer original audio", "play",
                        "Avoid YouTube auto-dubbed tracks when the original audio is available",
                        { p.isPreferOriginalAudioEnabled(this) }, { p.setPreferOriginalAudioEnabled(this, it) }),
                toggle("swipecontrols", "Swipe controls (fullscreen)", "sliders",
                        "Left brightness, right volume, horizontal seek preview",
                        { p.isSwipeControlsEnabled(this) }, { p.setSwipeControlsEnabled(this, it) }),
                toggle("hold2x", "Hold-to-2x speed", "zap",
                        "Long-press the video (0.5s) for temporary 2x playback",
                        { p.isHold2xEnabled(this) }, { p.setHold2xEnabled(this, it) }),
                toggle("gradseek", "Gradient seekbar", "drop",
                        "Draws a Material You gradient along the player progress bar",
                        { p.isGradientSeekbarEnabled(this) }, { p.setGradientSeekbarEnabled(this, it) }),
                toggle("ambientletterbox", "Ambient letterbox fill", "layers",
                        "Soft video-color glow behind fullscreen side bars instead of pure black",
                        { p.isAmbientLetterboxEnabled(this) }, { p.setAmbientLetterboxEnabled(this, it) }),
                toggle("haptics", "Micro-haptics", "pulse",
                        "Subtle vibration ticks on likes, subscribe, skips, and gestures",
                        { p.isHapticsEnabled(this) }, { p.setHapticsEnabled(this, it) }),
                toggle("datasaver", "Data Saver Mode", "pulse",
                        "Blocks telemetry, turns images off, starts at the lowest quality",
                        { p.isDataSaverEnabled(this) }, { p.setDataSaverEnabled(this, it); StreamExtractor.clearCache() })
            )),
            Section("overlays", "Overlay Pills", "layout", "Quick action buttons in fullscreen player", listOf(
                toggle("ov_loop", "Loop video pill", "refresh", "One-tap repeat toggle in fullscreen",
                        { p.isOverlayLoopEnabled(this) }, { p.setOverlayLoopEnabled(this, it) }),
                toggle("ov_mute", "Mute pill", "eyeoff", "One-tap mute/unmute toggle in fullscreen",
                        { p.isOverlayMuteEnabled(this) }, { p.setOverlayMuteEnabled(this, it) }),
                toggle("ov_timestamp", "Copy @time pill", "ext", "Copy video link at the exact current second",
                        { p.isOverlayTimestampEnabled(this) }, { p.setOverlayTimestampEnabled(this, it) }),
                toggle("ov_shot", "Frame screenshot pill", "film", "Save the current video frame to Pictures/SparkyTube",
                        { p.isOverlayScreenshotEnabled(this) }, { p.setOverlayScreenshotEnabled(this, it) }),
                toggle("ov_lock", "Touch lock pill", "shield", "Lock screen touches while watching",
                        { p.isOverlayLockEnabled(this) }, { p.setOverlayLockEnabled(this, it) }),
            )),
            Section("cleanup", "Interface Cleanup", "eyeoff", "Hide Shorts, Music, Movies, Members-only, Live, Mixes, Comments", listOf(
                toggle("only_subscribed_home", "Subscribed channels only on Home", "eyeoff", "Replaces Home recommendations with your Subscriptions feed when signed in",
                        { p.isOnlySubscribedHomeEnabled(this) }, { p.setOnlySubscribedHomeEnabled(this, it) }),
                toggle("hide_music", "Hide Music & Songs", "eyeoff", "Hides official music videos, lyric videos, VEVO, and Topic tracks",
                        { p.isHideMusicEnabled(this) }, { p.setHideMusicEnabled(this, it) }),
                toggle("hide_movies", "Hide Movies & Trailers", "eyeoff", "Hides full movies, dubbed films, trailers, and movie clips",
                        { p.isHideMoviesEnabled(this) }, { p.setHideMoviesEnabled(this, it) }),
                toggle("hide_shorts", "Hide Shorts", "eyeoff", "Removes the Shorts tab and Shorts shelves across feeds",
                        { p.isHideShortsEnabled(this) }, { p.setHideShortsEnabled(this, it) }),
                toggle("hide_members", "Hide Members-only videos", "eyeoff", "Filters out channel-membership locked videos",
                        { p.isHideMembersOnlyEnabled(this) }, { p.setHideMembersOnlyEnabled(this, it) }),
                toggle("hide_live", "Hide Live streams", "eyeoff", "Hides live broadcasts from Home and Up Next",
                        { p.isHideLiveEnabled(this) }, { p.setHideLiveEnabled(this, it) }),
                toggle("hide_mixes", "Hide Mixes", "eyeoff", "Hides auto-generated YouTube Mix playlists",
                        { p.isHideMixesEnabled(this) }, { p.setHideMixesEnabled(this, it) }),
                toggle("hide_comments", "Hide Comments", "eyeoff", "Hides the Comments card on the watch screen",
                        { p.isHideCommentsEnabled(this) }, { p.setHideCommentsEnabled(this, it) }),
            )),
            Section("downloads", "Downloads", "download", "Queue, progress and offline library", listOf(
                toggle("download", "Download button", "download", "Shows the download button on videos",
                        { p.isDownloadEnabled(this) }, { p.setDownloadEnabled(this, it) }),
                link("downloads", "Download manager", "layers", { "See progress, speed, and manage active downloads" }) {
                        open(dev.sparkynox.sparkytube.download.DownloadsActivity::class.java)
                    },
                choice("maxdl", "Simultaneous downloads", "layers",
                        listOf("1", "2", "3", "4").map { it to it },
                        { p.getMaxConcurrentDownloads(this).toString() }, {
                            p.setMaxConcurrentDownloads(this, it.toInt())
                            DownloadQueue.pump()
                        },
                        sub = { "$it at a time, the rest wait in the queue" }),
                link("offline", "Offline Library", "folder", { "Play or delete videos you've already downloaded" }) {
                        open(dev.sparkynox.sparkytube.download.OfflineLibraryActivity::class.java)
                    }
            )),
            Section("appearance", "Appearance", "moon", "UI Studio, themes, cards, nav bar, app icon & AMOLED", listOf(
                link("ui_studio", "UI Studio (Themes, Cards & Nav)", "spark", {
                    val t = dev.sparkynox.sparkytube.ui.UiStyleIds.themeOptions.firstOrNull { it.first == p.getUiThemeStyle(this) }?.second ?: "Obsidian M3"
                    val c = dev.sparkynox.sparkytube.ui.UiStyleIds.cardOptions.firstOrNull { it.first == p.getHomeCardStyle(this) }?.second ?: "Rounded cards"
                    "$t · $c"
                }) { uiStudioOpen = true },
                choice("ui_theme_style", "UI Theme Style", "spark",
                        dev.sparkynox.sparkytube.ui.UiStyleIds.themeOptions,
                        { p.getUiThemeStyle(this) }, { p.setUiThemeStyle(this, it) },
                        sub = { "Obsidian M3, Glass Pro, Minimal YT, or Pastel Anime" }),
                choice("home_card_style", "Home Card Layout", "layout",
                        dev.sparkynox.sparkytube.ui.UiStyleIds.cardOptions,
                        { p.getHomeCardStyle(this) }, { p.setHomeCardStyle(this, it) },
                        sub = { "Rounded cards, Compact list, or Edge-to-edge thumbnails" }),
                choice("nav_bar_style", "Navigation Bar Style", "layout",
                        dev.sparkynox.sparkytube.ui.UiStyleIds.navOptions,
                        { p.getNavBarStyle(this) }, { p.setNavBarStyle(this, it) },
                        sub = { "Floating pill or Classic docked bottom bar" }),
                toggle("lite_motion", "Lite motion (low-end phones)", "zap",
                        "Disables extra blur, shadows & spring animations for smoother scrolling",
                        { p.isLiteMotionEnabled(this) }, { p.setLiteMotionEnabled(this, it) }),
                link("app_icon", "App icon", "image", {
                    "${AppIconManager.currentIconLabel(this)} · ${AppIconManager.options.size} icons"
                }) { iconPickerOpen = true },
                choice("theme", "Theme", "moon",
                        listOf("DARK" to "Dark", "LIGHT" to "Light", "SYSTEM" to "Follow system"),
                        { p.getThemeMode(this).name }, {
                            p.setThemeMode(this, SettingsPrefs.ThemeMode.valueOf(it))
                            // flips night mode, AppCompat recreates this screen in the new colors
                            p.applyThemeMode(this)
                        },
                        sub = { "Dark, Light, or follow your phone" }),
                toggle("amoled", "Pure AMOLED black", "moon",
                        "Uses true #000000 backgrounds in dark mode (saves OLED battery)",
                        { p.isAmoledEnabled(this) }, { p.setAmoledEnabled(this, it) }),
                toggle("dynamiccolor", "Dynamic color (Material You)", "drop",
                        "Colors from your wallpaper, Android 12+. Restart the app to apply",
                        { p.isDynamicColorEnabled(this) }, { p.setDynamicColorEnabled(this, it) }),
                toggle("lunoglass", "Luno Glass", "drop",
                        "Frosted sheets and a blurred video backdrop. Needs Android 12+ with window blur",
                        { dev.sparkynox.sparkytube.lunokit.glass.LunoGlass.isOn() }, { dev.sparkynox.sparkytube.lunokit.glass.LunoGlass.setEnabled(this, it) }),
                toggle("customcss", "Custom CSS", "code", "Your own CSS, applied on top of SparkyTube's",
                        { p.isCustomCssEnabled(this) }, { p.setCustomCssEnabled(this, it) }),
                Item("cssedit", "css", "Edit CSS", "code", sub = { "Write or paste your CSS" }, value = { p.getCustomCss(this) })
            )),
            Section("experimental", "Experimental", "spark", "Lumi AI", listOf(
                toggle("lumiai", "Experimental features (Lumi AI)", "spark",
                        "Staff only for now",
                        { false }, { on ->
                            if (on) {
                                AlertDialog.Builder(this)
                                    .setTitle("Coming soon")
                                    .setMessage("Lumi AI is still being worked on and is staff only for now (Owner/Mod/Admin). It isn't available to regular users yet.")
                                    .setPositiveButton("OK", null)
                                    .show()
                            }
                        })
            )),
            Section("update", "Update", "refresh", "Updates and notifications", listOf(
                link("sysupdate", "System update", "refresh", {
                        val m = dev.sparkynox.sparkytube.update.UpdateManager
                        val l = m.latest
                        when {
                            l != null && m.hasUpdate(this) -> "Version ${l.versionName} is ready, tap to update"
                            l != null -> "Up to date"
                            else -> "Tap to check"
                        }
                    }) { open(dev.sparkynox.sparkytube.update.UpdateActivity::class.java) },
                info("version", "Version", "file", {
                        "${dev.sparkynox.sparkytube.update.UpdateManager.installedName(this)} " +
                            "(${dev.sparkynox.sparkytube.update.UpdateManager.installedCode(this)})"
                    }),
                toggle("updater", "Automatic update check", "refresh", "Looks for a new version in the background and on open",
                        { p.isUpdaterEnabled(this) }, { p.setUpdaterEnabled(this, it) }),
                toggle("updatenotif", "Update notifications", "bell", "A notification when a version or a message arrives",
                        { p.isUpdateNotificationsEnabled(this) }, { p.setUpdateNotificationsEnabled(this, it) })
            )),
            Section("app", "App", "file", "UI Studio, stats, backup, plugins, popups and logs", listOf(
                link("ui_studio_app", "UI Studio (Customize UI/UX)", "spark", {
                    "Switch between Obsidian M3, Glass Pro, Minimal YT, Pastel Anime, card layouts & nav bar"
                }) { uiStudioOpen = true },
                link("stats", "Stats & Resource Monitor", "pulse", { "Live RAM, CPU, storage, sponsor time skipped & ads blocked" }) {
                        open(dev.sparkynox.sparkytube.lunokit.stats.StatsActivity::class.java)
                    },
                link("backup_export", "Export settings (JSON)", "download", { "Save all toggles, hidden channels, and filters to a file" }) {
                        exportBackupLauncher.launch("sparkytube-settings-backup.json")
                    },
                link("backup_import", "Import settings (JSON)", "refresh", { "Restore settings and filters from a backup file" }) {
                        importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    },
                toggle("popups", "Block all popups", "eyeoff", "Hides the contact, update and welcome dialogs",
                        { p.arePopupsBlocked(this) }, { p.setPopupsBlocked(this, it) }),
                toggle("cronet", "HTTP/3 network (Cronet)", "pulse", "Loads video through Chromium's network stack. Needs Google Play services, restart to apply",
                        { dev.sparkynox.sparkytube.net.NetCache.isCronetEnabled(this) }, { dev.sparkynox.sparkytube.net.NetCache.setCronetEnabled(this, it) }),
                toggle("lyrics", "Lyrics in Music Mode", "file", "Synced lyrics over the music picture. Title and channel are sent to lrclib.net and lyrics-api.boidu.dev",
                        { p.isLyricsEnabled(this) }, { p.setLyricsEnabled(this, it) }),
                link("lyrics_studio", "Lyrics Studio (V3.0)", "spark", {
                    dev.sparkynox.sparkytube.lunokit.lyrics.LyricsPrefs.ensureLoaded(this)
                    dev.sparkynox.sparkytube.lunokit.lyrics.LyricsPrefs.summary()
                }) { lyricsStudioOpen = true },
                toggle("ambient", "Ambient glow", "layers", "A soft glow in the video's colors behind the watch page",
                        { p.isAmbientEnabled(this) }, { p.setAmbientEnabled(this, it) }),
                link("videofx", "Anime upscaler", "sliders", { "Sharper, cleaner anime from low-resolution video (GPU)" }) {
                        open(dev.sparkynox.sparkytube.fx.VideoFxActivity::class.java)
                    },
                link("audiofx", "Audio FX", "sliders", { "Equalizer, reverb, 8D audio, bass boost, volume normalizer" }) {
                        open(dev.sparkynox.sparkytube.fx.AudioFxActivity::class.java)
                    },
                link("plugins", "Plugins", "layers", { "DEX Plugin Store, install and manage plugins" }) {
                        open(dev.sparkynox.sparkytube.plugins.PluginsActivity::class.java)
                    },
                link("logs", "Logs", "file", {
                        if (dev.sparkynox.sparkytube.logs.LogRecorder.getLastCrash(this) != null) "⚠ Last session crashed — tap to view"
                        else "Session log + crash reports"
                    }) { open(dev.sparkynox.sparkytube.logs.LogsActivity::class.java) }
            )),
            *(dev.sparkynox.sparkytube.plugins.api.PluginHooks.pluginSettings().takeIf { it.isNotEmpty() }?.let { list ->
                arrayOf(
                    Section(
                        "plugin_settings",
                        "Plugin settings",
                        "layers",
                        "Added by installed DEX plugins",
                        list.map { ps ->
                            when (ps) {
                                is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Toggle ->
                                    toggle("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle(), ps.get) { v ->
                                        ps.set(v); tick++
                                    }
                                is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Action ->
                                    link("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle) {
                                        ps.onClick(this); tick++
                                    }
                                is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Info ->
                                    info("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle)
                            }
                        },
                    )
                )
            } ?: emptyArray()),
            Section("about", "About", "file", "Version, developer and links", listOf(
                link("about", "About SparkyTube", "file", { "Version ${appVersion()}, credits, links and licenses" }) {
                    open(AboutActivity::class.java)
                }
            ))
        )
    }

    private fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }


    // ---------- UI

    private fun iconFor(name: String): ImageVector = when (name) {
        "shield" -> Icons.Filled.Lock
        "skip", "play" -> Icons.Filled.PlayArrow
        "film", "spark" -> Icons.Filled.Star
        "ext" -> Icons.Filled.Share
        "list", "layers", "folder" -> Icons.Filled.Menu
        "sliders" -> Icons.Filled.Settings
        "pulse" -> Icons.Filled.Favorite
        "code", "server" -> Icons.Filled.Build
        "globe", "file" -> Icons.Filled.Info
        "zap" -> Icons.Filled.Warning
        "download" -> Icons.Filled.KeyboardArrowDown
        "moon" -> Icons.Filled.Face
        "drop" -> Icons.Filled.Create
        "layout" -> Icons.Filled.Home
        "refresh" -> Icons.Filled.Refresh
        "bell" -> Icons.Filled.Notifications
        "eyeoff" -> Icons.Filled.Clear
        else -> Icons.Filled.Settings
    }

    // each category has its own tint
    @Composable
    private fun accentFor(key: String): Pair<Color, Color> {
        val cs = MaterialTheme.colorScheme
        return when (key) {
            "privacy", "appearance", "about" -> cs.tertiaryContainer to cs.onTertiaryContainer
            "youtube" -> cs.errorContainer to cs.onErrorContainer
            "player", "experimental", "app" -> cs.secondaryContainer to cs.onSecondaryContainer
            else -> cs.primaryContainer to cs.onPrimaryContainer
        }
    }

    // rises and fades in on a spring, one after the other
    @Composable
    private fun Stagger(index: Int, content: @Composable () -> Unit) {
        if (dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) {
            content()
            return
        }
        val a = remember { androidx.compose.animation.core.Animatable(0f) }
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay((index * 40L).coerceAtMost(400L))
            a.animateTo(1f, androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 220f))
        }
        Box(Modifier.graphicsLayer {
            alpha = a.value.coerceIn(0f, 1f)
            translationY = (1f - a.value) * 36f
        }) { content() }
    }

    @Composable
    private fun SettingsRoot() {
        @Suppress("UNUSED_VARIABLE") val t = tick
        @Suppress("UNUSED_VARIABLE") val pRev = dev.sparkynox.sparkytube.plugins.api.PluginHooks.dataRevision
        val key = openKey
        val devEnabled = getSharedPreferences("developer", MODE_PRIVATE).getBoolean("enabled", false)
        val builtInKeys = (if (devEnabled) listOf(developerSection) + sections else sections).map { it.key }.toSet()
        val allPluginSettings = dev.sparkynox.sparkytube.plugins.api.PluginHooks.pluginSettings()
        fun toItem(ps: dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting): Item = when (ps) {
            is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Toggle ->
                toggle("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle(), ps.get) { v ->
                    ps.set(v); tick++
                }
            is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Action ->
                link("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle) {
                    ps.onClick(this); tick++
                }
            is dev.sparkynox.sparkytube.plugins.api.PluginHooks.PluginSetting.Info ->
                info("ps_${ps.pluginId}_${ps.id}", ps.title, "layers", ps.subtitle)
        }
        val baseList = (if (devEnabled) listOf(developerSection) + sections else sections).filter { it.key != "plugin_settings" }.map { sec ->
            val extra = allPluginSettings.filter { it.section.trim().lowercase() == sec.key }
            if (extra.isEmpty()) sec else Section(sec.key, sec.title, sec.icon, sec.sub, sec.items + extra.map(::toItem))
        }
        val generalPluginRows = allPluginSettings.filter {
            val k = it.section.trim().lowercase()
            k.isEmpty() || k == "plugin_settings" || k !in builtInKeys
        }
        val shown = if (generalPluginRows.isEmpty()) baseList else {
            val idxAbout = baseList.indexOfFirst { it.key == "about" }.takeIf { it >= 0 } ?: baseList.size
            baseList.toMutableList().apply {
                add(
                    idxAbout,
                    Section(
                        "plugin_settings",
                        "Plugin settings",
                        "layers",
                        "Added by installed DEX plugins",
                        generalPluginRows.map(::toItem),
                    ),
                )
            }
        }
        val section = shown.firstOrNull { it.key == key }
        val cs = MaterialTheme.colorScheme

        Surface(Modifier.fillMaxSize(), color = cs.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (openKey != null) openKey = null else finish() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    if (section != null) Text(
                        section.title,
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
                androidx.compose.animation.AnimatedContent(
                    targetState = section?.key,
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        val deeper = targetState != null
                        (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240, delayMillis = 40)) +
                            androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(280)) { if (deeper) it / 5 else -it / 5 })
                            .togetherWith(
                                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) +
                                    androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(220)) { if (deeper) -it / 6 else it / 6 },
                            )
                    },
                    label = "settingsPage",
                ) { k ->
                    val sec = shown.firstOrNull { it.key == k }
                    if (sec == null) {
                        val q = searchQuery.trim().lowercase()
                        val matches = if (q.isEmpty()) emptyList() else shown.flatMap { s ->
                            s.items.filter { item ->
                                item.title.lowercase().contains(q) ||
                                    item.sub().lowercase().contains(q) ||
                                    s.title.lowercase().contains(q)
                            }.map { s to it }
                        }
                        val topSlots = dev.sparkynox.sparkytube.plugins.api.PluginHooks.uiSlots("settings_top")
                        LazyColumn(
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            item(key = "hero") { Hero() }
                            if (topSlots.isNotEmpty()) {
                                items(topSlots.size, key = { i -> "plugin-set-${topSlots[i].pluginId}-${topSlots[i].id}" }) { i ->
                                    topSlots[i].content(this@SettingsComposeActivity)
                                }
                            }
                            item(key = "search") {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    placeholder = { Text("Search settings…") },
                                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                                    trailingIcon = {
                                        if (searchQuery.isNotEmpty()) IconButton(onClick = { searchQuery = "" }) {
                                            Icon(Icons.Filled.Clear, "Clear")
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(22.dp),
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                                )
                            }
                            if (q.isEmpty()) {
                                items(shown.size, key = { shown[it].key }) { i ->
                                    Stagger(i) {
                                        Column {
                                            CategoryCard(shown[i])
                                            SettingDivider(horizontalPadding = 12.dp, topPadding = 8.dp)
                                        }
                                    }
                                }
                                item(key = "feedback") {
                                    androidx.compose.material3.FilledTonalButton(
                                        onClick = { startActivity(android.content.Intent(this@SettingsComposeActivity, dev.sparkynox.sparkytube.telemetry.FeedbackActivity::class.java)) },
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    ) { Text("Feedback / Report") }
                                }
                            } else if (matches.isEmpty()) {
                                item(key = "nomatch") {
                                    Text(
                                        "No settings match \"$searchQuery\".",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 20.dp),
                                    )
                                }
                            } else {
                                item(key = "search_results") {
                                    Surface(shape = RoundedCornerShape(28.dp), color = cs.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(bottom = 6.dp)) {
                                            matches.forEach { (parentSec, item) ->
                                                SettingRow(item, parentSec.key)
                                                SettingDivider(horizontalPadding = 16.dp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                        ) {
                            item(key = sec.key) { Stagger(0) { SettingGroup(sec) } }
                        }
                    }
                }
            }
        }

        choiceFor?.let { ChoiceDialog(it) }
        if (cssOpen) CssDialog()
        lockDialog?.let { k ->
            if (k == "look") dev.sparkynox.sparkytube.ui.LockLookDialog(onDismiss = { lockDialog = null; tick++ })
            else dev.sparkynox.sparkytube.ui.LockSettingsDialog(panic = k == "panic", onDismiss = { lockDialog = null; tick++ })
        }
        if (iconPickerOpen) {
            AppIconPickerDialog(
                onDismiss = { iconPickerOpen = false },
                onApplied = { opt ->
                    iconPickerOpen = false
                    tick++
                    android.widget.Toast.makeText(
                        this,
                        "Icon changed to ${opt.label}. Launcher may take a moment to update.",
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                },
            )
        }
        if (customIconOpen) {
            CustomIconEditorDialog(onDismiss = { customIconOpen = false })
        }
        if (uiStudioOpen) {
            dev.sparkynox.sparkytube.ui.UiStudioDialog(
                onDismiss = { uiStudioOpen = false },
                onChanged = { tick++ },
            )
        }
        if (lyricsStudioOpen) {
            dev.sparkynox.sparkytube.lunokit.lyrics.LyricsStudioDialog(
                onDismiss = { lyricsStudioOpen = false },
                onChanged = { tick++ },
            )
        }
    }

    @Composable
    private fun SettingDivider(horizontalPadding: androidx.compose.ui.unit.Dp = 16.dp, topPadding: androidx.compose.ui.unit.Dp = 0.dp) {
        androidx.compose.material3.HorizontalDivider(
            modifier = Modifier.fillMaxWidth().padding(start = horizontalPadding, end = horizontalPadding, top = topPadding),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
        )
    }

    @Composable
    private fun Hero() {
        val cs = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().padding(start = 8.dp, top = 4.dp, bottom = 14.dp)) {
            Text(
                dev.sparkynox.sparkytube.ui.UiText.get("settings_title", "Settings"),
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "SparkyTube ${appVersion()}",
                style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }

    @Composable
    private fun CategoryCard(s: Section) {
        @Suppress("UNUSED_VARIABLE") val t = tick
        val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        val pressed by press.collectIsPressedAsState()
        val scale by androidx.compose.animation.core.animateFloatAsState(
            if (pressed) 0.97f else 1f,
            androidx.compose.animation.core.spring(dampingRatio = 0.55f, stiffness = 500f),
            label = "catPress",
        )
        Surface(
            modifier = Modifier.fillMaxWidth().graphicsLayer { scaleX = scale; scaleY = scale }
                .clip(RoundedCornerShape(26.dp))
                .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current) { openKey = s.key },
            shape = RoundedCornerShape(26.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundIcon(s.icon, s.key, 48)
                Column(Modifier.padding(horizontal = 16.dp).weight(1f)) {
                    Text(s.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        s.sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun RoundIcon(name: String, key: String, size: Int = 40) {
        val (bg, fg) = accentFor(key)
        Box(
            Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.36f).dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(iconFor(name), null, Modifier.size((size * 0.5f).dp), tint = fg)
        }
    }

    // all rows of a page in one rounded card, crisp divider beneath every row
    @Composable
    private fun SettingGroup(sec: Section) {
        val cs = MaterialTheme.colorScheme
        Surface(shape = RoundedCornerShape(28.dp), color = cs.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(bottom = 6.dp)) {
                sec.items.forEach { item ->
                    SettingRow(item, sec.key)
                    SettingDivider(horizontalPadding = 16.dp)
                }
            }
        }
    }

    @Composable
    private fun SettingRow(item: Item, sectionKey: String) {
        @Suppress("UNUSED_VARIABLE") val t = tick
        val cs = MaterialTheme.colorScheme
        val enabled = item.enabled()
        val onClick: (() -> Unit)? = when (item.type) {
            "toggle" -> {
                { item.set(((item.value() as? Boolean) != true).toString()); tick++ }
            }
            "choice" -> {
                { choiceFor = item }
            }
            "css" -> {
                { cssOpen = true }
            }
            "link" -> {
                { item.run() }
            }
            else -> null
        }
        Row(
            Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.45f)
                .then(if (onClick != null && enabled) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIcon(item.icon, sectionKey, 40)
            Column(Modifier.padding(horizontal = 16.dp).weight(1f)) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                val sub = item.sub()
                if (sub.isNotBlank()) Text(
                    sub, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            when (item.type) {
                "toggle" -> Switch(
                    checked = (item.value() as? Boolean) == true,
                    enabled = enabled,
                    onCheckedChange = { item.set(it.toString()); tick++ },
                )
                "choice" -> {
                    val cur = item.value()?.toString()
                    val label = item.options.firstOrNull { it.first == cur }?.second
                    if (label != null) Surface(shape = RoundedCornerShape(50), color = cs.secondaryContainer) {
                        Text(
                            label.substringBefore(" ("), style = MaterialTheme.typography.labelLarge, color = cs.onSecondaryContainer,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
                "link", "css" -> Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = cs.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun ChoiceDialog(item: Item) {
        val current = item.value()?.toString()
        M3AlertDialog(
            onDismissRequest = { choiceFor = null },
            title = { Text(item.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    item.options.forEach { (v, label) ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                item.set(v)
                                choiceFor = null
                                tick++
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = v == current, onClick = null)
                            Text(label, Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp))
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { choiceFor = null }) { Text("Cancel") } },
        )
    }

    @Composable
    private fun CssDialog() {
        var text by remember { mutableStateOf(SettingsPrefs.getCustomCss(this)) }
        M3AlertDialog(
            onDismissRequest = { cssOpen = false },
            title = { Text("Custom CSS") },
            text = {
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(), minLines = 6, maxLines = 12,
                )
            },
            confirmButton = {
                TextButton(onClick = { SettingsPrefs.setCustomCss(this, text); cssOpen = false; tick++ }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { cssOpen = false }) { Text("Cancel") } },
        )
    }
}
