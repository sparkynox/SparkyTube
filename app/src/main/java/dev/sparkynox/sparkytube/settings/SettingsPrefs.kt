package dev.sparkynox.sparkytube.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * One place for every v1.7 settings toggle instead of scattering raw
 * SharedPreferences keys/gets across MainActivity. Everything here reads
 * live off SharedPreferences (no caching), since SettingsActivity and
 * MainActivity are separate screens and prefs need to reflect whatever
 * was last saved, not a stale in-memory copy.
 */
object SettingsPrefs {

    // Single shared-prefs file for everyone -- the per-profile system that
    // used to swap this file based on the active profile has been removed
    // entirely, so this is now just a normal fixed-name prefs file. The
    // old default profile's file was "sparkytube_settings_default" --
    // migrated once below so existing users don't lose their toggles.
    private const val PREFS_FILE_NAME = "sparkytube_settings"
    private const val OLD_DEFAULT_PROFILE_PREFS_NAME = "sparkytube_settings_default"
    private const val KEY_POPUPS_BLOCKED = "popups_blocked"
    private const val KEY_UPDATER_ENABLED = "updater_enabled"
    private const val KEY_LYRICS_ENABLED = "lyrics_enabled"
    private const val KEY_AMBIENT_ENABLED = "ambient_enabled"
    private const val KEY_UPDATE_NOTIFICATIONS = "update_notifications"
    private const val KEY_EXPERIMENTAL_FEATURES = "experimental_features"
    private const val KEY_ADBLOCK_ENABLED = "adblock_enabled"
    private const val KEY_DATA_SAVER_ENABLED = "data_saver_enabled"
    private const val KEY_NATIVE_HOME_FEED_ENABLED = "native_home_feed_enabled"
    private const val KEY_FEED_STYLE = "feed_style"
    private const val KEY_DOWNLOAD_ENABLED = "download_enabled"
    private const val KEY_CUSTOM_CSS = "custom_css"
    private const val KEY_CUSTOM_CSS_ENABLED = "custom_css_enabled"
    private const val KEY_RELATED_VIDEOS_FETCHER = "related_videos_fetcher"
    private const val KEY_EXTRACTOR_METHOD = "extractor_method"
    private const val KEY_PIPED_FALLBACK_ENABLED = "piped_fallback_enabled"
    private const val KEY_RYD_ENABLED = "ryd_enabled"
    private const val KEY_DEARROW_ENABLED = "dearrow_enabled"
    private const val KEY_ITX_FALLBACK_ENABLED = "innertubex_fallback_enabled"
    private const val KEY_BLOCKLIST_AUTO_UPDATE = "blocklist_auto_update"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_SETTINGS_UI = "settings_ui"
    private const val KEY_THEME_CHOSEN = "theme_mode_chosen"
    private const val KEY_MAX_DOWNLOADS = "max_concurrent_downloads"
    private const val KEY_DYNAMIC_COLOR_ENABLED = "dynamic_color_enabled"
    private const val KEY_SPONSORBLOCK_ENABLED = "sponsorblock_enabled"
    private const val KEY_SPONSORBLOCK_CATEGORIES = "sponsorblock_categories"
    private const val KEY_DEFAULT_QUALITY = "default_quality_value"
    private const val KEY_MUSIC_MODE_ACTIVE = "music_mode_active"
    private const val KEY_INNERTUBE_HISTORY = "innertube_history_enabled"
    private const val KEY_WEBVIEW_HISTORY = "webview_history_enabled"
    private const val KEY_FULLSCREEN_RESIZE_MODE = "fullscreen_resize_mode"
    private const val KEY_AUTO_QUALITY_SWITCH = "auto_quality_switch_enabled"
    private const val KEY_AMOLED_ENABLED = "amoled_enabled"
    private const val KEY_DEFAULT_SPEED = "default_playback_speed"
    private const val KEY_REMEMBER_SPEED = "remember_playback_speed"
    private const val KEY_PREFER_ORIGINAL_AUDIO = "prefer_original_audio"
    private const val KEY_SWIPE_CONTROLS_ENABLED = "swipe_controls_enabled"
    private const val KEY_HOLD_2X_ENABLED = "hold_2x_enabled"
    private const val KEY_GRADIENT_SEEKBAR_ENABLED = "gradient_seekbar_enabled"
    private const val KEY_AMBIENT_LETTERBOX_ENABLED = "ambient_letterbox_enabled"
    private const val KEY_HAPTICS_ENABLED = "haptics_enabled"
    private const val KEY_OVERLAY_LOOP = "overlay_loop_btn"
    private const val KEY_OVERLAY_MUTE = "overlay_mute_btn"
    private const val KEY_OVERLAY_LOCK = "overlay_lock_btn"
    private const val KEY_OVERLAY_TIMESTAMP = "overlay_timestamp_btn"
    private const val KEY_OVERLAY_SCREENSHOT = "overlay_screenshot_btn"
    private const val KEY_HIDE_SHORTS = "hide_shorts"
    private const val KEY_HIDE_MEMBERS_ONLY = "hide_members_only"
    private const val KEY_HIDE_LIVE = "hide_live"
    private const val KEY_HIDE_MIXES = "hide_mixes"
    private const val KEY_HIDE_COMMENTS = "hide_comments"
    private const val KEY_HIDE_MUSIC = "hide_music"
    private const val KEY_HIDE_MOVIES = "hide_movies"
    private const val KEY_ONLY_SUBSCRIBED_HOME = "only_subscribed_home"
    private const val KEY_UI_THEME_STYLE = "ui_theme_style"
    private const val KEY_HOME_CARD_STYLE = "home_card_style"
    private const val KEY_NAV_BAR_STYLE = "nav_bar_style"
    private const val KEY_LITE_MOTION = "lite_motion"
    private const val KEY_RESTORE_LAST_SESSION = "restore_last_session"
    private const val KEY_HW_SURFACE_VIEW = "hw_surface_view"
    private const val KEY_CONTENT_REGION = "content_region"
    private const val KEY_REGION_ISOLATE_FEED = "region_isolate_feed"

    @Volatile
    private var migrated = false

    private fun prefs(context: Context): SharedPreferences {
        val current = context.getSharedPreferences(PREFS_FILE_NAME, Context.MODE_PRIVATE)
        if (!migrated) {
            migrateFromOldProfilePrefsIfNeeded(context, current)
            migrated = true
        }
        return current
    }

    /**
     * One-time copy of every key from the old "sparkytube_settings_default"
     * file (the default profile's settings, back when the profile system
     * existed) into the new fixed file, so people upgrading from a version
     * with profiles don't have all their toggles silently reset. Only
     * copies keys the new file doesn't already have -- safe to call every
     * process start, effectively a no-op after the first run since the new
     * file will already contain everything.
     */
    private fun migrateFromOldProfilePrefsIfNeeded(context: Context, current: SharedPreferences) {
        if (current.getBoolean("__migrated_from_profile_prefs", false)) return

        val old = context.getSharedPreferences(OLD_DEFAULT_PROFILE_PREFS_NAME, Context.MODE_PRIVATE)
        val oldEntries = old.all
        if (oldEntries.isNotEmpty()) {
            current.edit().apply {
                oldEntries.forEach { (key, value) ->
                    when (value) {
                        is Boolean -> putBoolean(key, value)
                        is String -> putString(key, value)
                        is Int -> putInt(key, value)
                        is Long -> putLong(key, value)
                        is Float -> putFloat(key, value)
                    }
                }
                putBoolean("__migrated_from_profile_prefs", true)
                apply()
            }
        } else {
            current.edit().putBoolean("__migrated_from_profile_prefs", true).apply()
        }
    }

    // Blocks the every-launch contact-reminder popup, the update-available
    // dialog, and the first-launch welcome dialog. Does NOT block error
    // dialogs (download failed, can't play this video, etc.) — those are
    // direct feedback about something the user just did, not unsolicited
    // messaging, so silencing them would hide real problems instead of
    // just reducing noise.
    fun arePopupsBlocked(context: Context) =
        prefs(context).getBoolean(KEY_POPUPS_BLOCKED, false)

    fun setPopupsBlocked(context: Context, blocked: Boolean) {
        prefs(context).edit().putBoolean(KEY_POPUPS_BLOCKED, blocked).apply()
    }

    fun isUpdaterEnabled(context: Context) =
        prefs(context).getBoolean(KEY_UPDATER_ENABLED, true)

    fun setUpdaterEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_UPDATER_ENABLED, enabled).apply()
    }

    fun isAmbientEnabled(context: Context) =
        prefs(context).getBoolean(KEY_AMBIENT_ENABLED, true)

    fun setAmbientEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AMBIENT_ENABLED, enabled).apply()
    }

    fun isLyricsEnabled(context: Context) =
        prefs(context).getBoolean(KEY_LYRICS_ENABLED, true)

    fun setLyricsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LYRICS_ENABLED, enabled).apply()
    }

    fun isUpdateNotificationsEnabled(context: Context) =
        prefs(context).getBoolean(KEY_UPDATE_NOTIFICATIONS, true)

    fun setUpdateNotificationsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_UPDATE_NOTIFICATIONS, enabled).apply()
    }

    // Gate for features still being tried out — off by default so nobody
    // gets an experimental feature without opting in first.
    fun areExperimentalFeaturesEnabled(context: Context) =
        prefs(context).getBoolean(KEY_EXPERIMENTAL_FEATURES, false)

    fun setExperimentalFeaturesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_EXPERIMENTAL_FEATURES, enabled).apply()
    }

    fun isAdBlockEnabled(context: Context) =
        prefs(context).getBoolean(KEY_ADBLOCK_ENABLED, true)

    fun setAdBlockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ADBLOCK_ENABLED, enabled).apply()
    }

    // Data Saver: blocks YouTube's own telemetry/prefetch beacons (see
    // blocklist.json's dataSaverPaths) and defaults the default playback
    // quality lower -- separate switch from ad-blocking above, since
    // these aren't ads and some people may want them for smoother
    // scrubbing/hover-preview even with ads blocked.
    fun isDataSaverEnabled(context: Context) =
        prefs(context).getBoolean(KEY_DATA_SAVER_ENABLED, false)

    fun setDataSaverEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DATA_SAVER_ENABLED, enabled).apply()
    }

    // v1.8 test flag: native (authenticated InnerTube) Home feed instead
    // of the WebView-rendered one. On by default now that it has a real login flow (auth/LoginActivity) -- originally a fresh,
    // hand-written client (see homefeed/InnerTubeClient.kt) being tested
    // on Home only before any decision to expand it further.
    fun isNativeHomeFeedEnabled(context: Context) =
        prefs(context).getBoolean(KEY_NATIVE_HOME_FEED_ENABLED, true)

    fun setNativeHomeFeedEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_NATIVE_HOME_FEED_ENABLED, enabled).apply()
    }

    // Once native feed is on, this picks HOW it's rendered. KOTLIN_NATIVE
    // is the Compose one (ui/HomeFeed.kt, styled after LunoMusic). The other two both render inside the existing WebView
    // instead: YOUTUBE_SKIN just restyles YouTube's own real page with
    // injected CSS/JS (real DOM, real YT behavior, just reskinned).
    // CUSTOM_HTML throws YouTube's page away entirely and builds a fresh
    // HTML page from InnerTubeClient's data (feed_template.html) -- full
    // control over layout/animation, but every interaction (tap to play,
    // scroll pagination) has to be hand-wired in JS since there's no real
    // YouTube page underneath anymore.
    enum class FeedStyle { KOTLIN_NATIVE, YOUTUBE_SKIN }

    fun getFeedStyle(context: Context): FeedStyle {
        val raw = prefs(context).getString(KEY_FEED_STYLE, FeedStyle.KOTLIN_NATIVE.name)
        return try { FeedStyle.valueOf(raw ?: FeedStyle.KOTLIN_NATIVE.name) } catch (e: Exception) { FeedStyle.KOTLIN_NATIVE }
    }

    fun setFeedStyle(context: Context, style: FeedStyle) {
        prefs(context).edit().putString(KEY_FEED_STYLE, style.name).apply()
    }

    fun isDownloadEnabled(context: Context) =
        prefs(context).getBoolean(KEY_DOWNLOAD_ENABLED, true)

    fun setDownloadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DOWNLOAD_ENABLED, enabled).apply()
    }

    fun isCustomCssEnabled(context: Context) =
        prefs(context).getBoolean(KEY_CUSTOM_CSS_ENABLED, false)

    fun setCustomCssEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_CUSTOM_CSS_ENABLED, enabled).apply()
    }

    fun getCustomCss(context: Context): String =
        prefs(context).getString(KEY_CUSTOM_CSS, "") ?: ""

    fun setCustomCss(context: Context, css: String) {
        prefs(context).edit().putString(KEY_CUSTOM_CSS, css).apply()
    }

    /**
     * Which method the suggestions panel uses to fetch related videos.
     * JAVASCRIPT reads the WebView's own already-rendered DOM (fast, no
     * extra network call, but only works when the watch page is actually
     * loaded there — fails in mini-player mode with WebView elsewhere).
     * NEWPIPE always uses NewPipeExtractor's getRelatedItems() (works
     * everywhere, slower, one more network round-trip). AUTO tries
     * JavaScript first and falls back to NewPipe only if that comes back
     * empty — the default, since it gets the JS speed win in the common
     * case without breaking the mini-player scenario.
     */
    enum class RelatedVideosFetcher { JAVASCRIPT, NEWPIPE, AUTO }

    fun getRelatedVideosFetcher(context: Context): RelatedVideosFetcher {
        val stored = prefs(context).getString(KEY_RELATED_VIDEOS_FETCHER, RelatedVideosFetcher.AUTO.name)
        return try {
            RelatedVideosFetcher.valueOf(stored ?: RelatedVideosFetcher.AUTO.name)
        } catch (e: IllegalArgumentException) {
            RelatedVideosFetcher.AUTO
        }
    }

    fun setRelatedVideosFetcher(context: Context, fetcher: RelatedVideosFetcher) {
        prefs(context).edit().putString(KEY_RELATED_VIDEOS_FETCHER, fetcher.name).apply()
    }

    /**
     * Which method resolveAndPlayNative uses to get a playable stream URL.
     * AUTO tries the local server first (if enabled and reachable), then
     * the in-app JS fast path, then NewPipeExtractor -- same layered
     * fallback shape as RelatedVideosFetcher.AUTO above. LOCAL_SERVER and
     * NEWPIPE force a single method with no fallback, for people who want
     * predictable behavior (e.g. always use the phone's local server, or
     * always use NewPipe because the local server isn't running).
     */
    enum class ExtractorMethod { AUTO, NEWPIPE, INNERTUBEX, LAZYLUNO }

    // The extractor is not a user choice any more: everyone is on LazyLuno (NewPipe stays inside it as the
    // upgrade and fallback). Whatever an old install has stored, NewPipe / Auto / InnerTubeX included, is ignored.
    @Suppress("UNUSED_PARAMETER")
    fun getExtractorMethod(context: Context): ExtractorMethod = ExtractorMethod.LAZYLUNO

    @Suppress("unused")
    private fun getStoredExtractorMethod(context: Context): ExtractorMethod {
        // LazyLuno is the default (NewPipe stays as its fallback). yt-dlp is gone, so anyone who still
        // has it stored lands on the default too
        val stored = prefs(context).getString(KEY_EXTRACTOR_METHOD, ExtractorMethod.LAZYLUNO.name)
            .let { if (it == "YT_DLP") ExtractorMethod.LAZYLUNO.name else it }
        return try {
            ExtractorMethod.valueOf(stored ?: ExtractorMethod.LAZYLUNO.name)
        } catch (e: IllegalArgumentException) {
            ExtractorMethod.LAZYLUNO
        }
    }

    fun setExtractorMethod(context: Context, method: ExtractorMethod) {
        prefs(context).edit().putString(KEY_EXTRACTOR_METHOD, method.name).apply()
    }

    // Piped fallback: on by default -- it's a free network call to a
    // public instance, no extra APK weight, so there's no real downside
    // to leaving it on for everyone. Mainly fixes age-restricted videos
    // that NewPipeExtractor's anonymous scraping can't get past.
    // retired: the Piped fallback never worked, no setting any more
    @Suppress("UNUSED_PARAMETER")
    fun isPipedFallbackEnabled(context: Context) = false

    fun setPipedFallbackEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PIPED_FALLBACK_ENABLED, enabled).apply()
    }

    // InnerTubeX as the last link of the NewPipe chain. OFF by default (needs a PO token, experimental)
    // retired together with the Extraction settings
    @Suppress("UNUSED_PARAMETER")
    fun isInnerTubeXFallbackEnabled(context: Context) = false

    fun setInnerTubeXFallbackEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ITX_FALLBACK_ENABLED, enabled).apply()
    }

    // weekly-ish block list refresh from GitHub on app start (version.json check, tiny when nothing changed)
    fun isBlocklistAutoUpdateEnabled(context: Context) =
        prefs(context).getBoolean(KEY_BLOCKLIST_AUTO_UPDATE, true)

    fun setBlocklistAutoUpdateEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BLOCKLIST_AUTO_UPDATE, enabled).apply()
    }

    fun getMaxConcurrentDownloads(context: Context): Int =
        prefs(context).getInt(KEY_MAX_DOWNLOADS, 2).coerceIn(1, 4)

    fun setMaxConcurrentDownloads(context: Context, n: Int) {
        prefs(context).edit().putInt(KEY_MAX_DOWNLOADS, n.coerceIn(1, 4)).apply()
    }

    // which Settings screen opens: the stock Kotlin one (default) or the
    // animated HTML one (HtmlSettingsActivity)
    enum class SettingsUi { STOCK, HTML }

    fun getSettingsUi(context: Context): SettingsUi = try {
        SettingsUi.valueOf(prefs(context).getString(KEY_SETTINGS_UI, SettingsUi.HTML.name) ?: SettingsUi.HTML.name)
    } catch (e: IllegalArgumentException) {
        SettingsUi.HTML
    }

    fun setSettingsUi(context: Context, ui: SettingsUi) {
        prefs(context).edit().putString(KEY_SETTINGS_UI, ui.name).apply()
    }

    // Theme: Dark stays the default so nobody's app suddenly turns light after an update
    enum class ThemeMode { DARK, LIGHT, SYSTEM }

    fun getThemeMode(context: Context): ThemeMode = try {
        ThemeMode.valueOf(prefs(context).getString(KEY_THEME_MODE, ThemeMode.DARK.name) ?: ThemeMode.DARK.name)
    } catch (e: IllegalArgumentException) {
        ThemeMode.DARK
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.name).putBoolean(KEY_THEME_CHOSEN, true).apply()
    }

    // true once the user picked something on the Appearance screen, until then
    // we leave YouTube's own theme cookie alone
    fun hasChosenTheme(context: Context) = prefs(context).getBoolean(KEY_THEME_CHOSEN, false)

    fun applyThemeMode(context: Context) {
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(
            when (getThemeMode(context)) {
                ThemeMode.DARK -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                ThemeMode.LIGHT -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.SYSTEM -> androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }

    // Dynamic Color (Material You wallpaper theming, Android 12+). Off by
    // default -- see SparkyTubeApp.onCreate for why. Requires an app
    // restart to take/undo effect since DynamicColors.applyToActivitiesIfAvailable
    // hooks in at Application startup, not per-Activity.
    fun isDynamicColorEnabled(context: Context) =
        prefs(context).getBoolean(KEY_DYNAMIC_COLOR_ENABLED, false)

    fun setDynamicColorEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DYNAMIC_COLOR_ENABLED, enabled).apply()
    }

    // Default video quality -- every extractor's "which quality do I pick
    // when the video first loads" logic reads this instead of a hardcoded
    // 360. Stored as the target resolution number (e.g. 144/240/360/480/
    // 720/1080); each resolver still does closest-match against whatever
    // qualities that particular video actually has available, same as
    // before, just against this target instead of a fixed 360.
    fun getDefaultQualityValue(context: Context): Int =
        prefs(context).getInt(KEY_DEFAULT_QUALITY, 360)

    fun setDefaultQualityValue(context: Context, value: Int) {
        prefs(context).edit().putInt(KEY_DEFAULT_QUALITY, value).apply()
    }

    // Music/audio mode is a global toggle -- once turned on, it applies
    // to every video played until the user turns it off again, not just
    // the current one. Persisted so it survives app restarts too.
    fun isMusicModeActive(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MUSIC_MODE_ACTIVE, false)

    fun setMusicModeActive(context: Context, active: Boolean) {
        prefs(context).edit().putBoolean(KEY_MUSIC_MODE_ACTIVE, active).apply()
    }

    // SponsorBlock: auto-skips sponsor/self-promo/intro/outro/etc segments
    // using the community-maintained sponsor.ajay.app database, same as
    // the browser extension. Default categories match the extension's
    // own defaults (sponsor + self-promo + interaction-reminder on;
    // intro/outro/preview/filler/music-offtopic off, since those are
    // more subjective about what counts as "skippable").
    private val DEFAULT_SPONSORBLOCK_CATEGORIES = setOf(
        dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category.SPONSOR,
        dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category.SELFPROMO,
        dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category.INTERACTION
    )

    fun isSponsorBlockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SPONSORBLOCK_ENABLED, true)

    fun setSponsorBlockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SPONSORBLOCK_ENABLED, enabled).apply()
    }

    // Return YouTube Dislike counts on the watch screen (sends the video id to returnyoutubedislikeapi.com)
    fun isDislikeCountEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RYD_ENABLED, true)

    fun setDislikeCountEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RYD_ENABLED, enabled).apply()
    }

    // DeArrow anti-clickbait titles & thumbnails (sponsor.ajay.app/api/branding)
    fun isDeArrowEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DEARROW_ENABLED, true)

    fun setDeArrowEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEARROW_ENABLED, enabled).apply()
    }

    fun getSponsorBlockCategories(context: Context): Set<dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category> {
        val stored = prefs(context).getStringSet(KEY_SPONSORBLOCK_CATEGORIES, null) ?: return DEFAULT_SPONSORBLOCK_CATEGORIES
        return stored.mapNotNull { name ->
            dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category.entries.firstOrNull { it.name == name }
        }.toSet()
    }

    fun setSponsorBlockCategories(context: Context, categories: Set<dev.sparkynox.sparkytube.sponsorblock.SponsorBlockManager.Category>) {
        prefs(context).edit().putStringSet(KEY_SPONSORBLOCK_CATEGORIES, categories.map { it.name }.toSet()).apply()
    }

    // history sync: native stats pings (InnerTube) and the hidden WebView watch page, each on its own switch
    // always on, not a setting: the hidden WebView history is gone, this is the only history sync
    @Suppress("UNUSED_PARAMETER")
    fun isInnerTubeHistoryEnabled(context: Context): Boolean = true

    fun setInnerTubeHistoryEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_INNERTUBE_HISTORY, enabled).apply()
    }

    @Suppress("UNUSED_PARAMETER")
    fun isWebViewHistoryEnabled(context: Context): Boolean = false

    fun setWebViewHistoryEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WEBVIEW_HISTORY, enabled).apply()
    }

    /** Fullscreen video scaling mode selected from the player's Compose settings sheet. */
    enum class FullscreenResizeMode(val label: String, val subtitle: String) {
        FIT("Fit", "Shows whole video, keeps aspect ratio"),
        ZOOM("Zoom", "Crops edges to fill screen"),
        STRETCH("Stretch", "Stretches video to fill screen"),
        FILL("Fill", "Fills width, keeps aspect ratio"),
    }

    fun getFullscreenResizeMode(context: Context): FullscreenResizeMode {
        val raw = prefs(context).getString(KEY_FULLSCREEN_RESIZE_MODE, FullscreenResizeMode.ZOOM.name)
        return FullscreenResizeMode.entries.firstOrNull { it.name == raw } ?: FullscreenResizeMode.ZOOM
    }

    fun setFullscreenResizeMode(context: Context, mode: FullscreenResizeMode) {
        prefs(context).edit().putString(KEY_FULLSCREEN_RESIZE_MODE, mode.name).apply()
    }

    /** Smart Auto quality switching (downgrade on slow network, upgrade up to 480p when stable). */
    fun isAutoQualitySwitchEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_QUALITY_SWITCH, true)

    fun setAutoQualitySwitchEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_QUALITY_SWITCH, enabled).apply()
    }

    /** Pure AMOLED black (#000000) dark theme. */
    fun isAmoledEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AMOLED_ENABLED, false)

    fun setAmoledEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AMOLED_ENABLED, enabled).apply()
        UiPrefs.amoled = enabled
    }

    /** Default playback speed applied when opening a video. */
    fun getDefaultSpeed(context: Context): Float =
        prefs(context).getFloat(KEY_DEFAULT_SPEED, 1f).coerceIn(0.25f, 3f)

    fun setDefaultSpeed(context: Context, speed: Float) {
        prefs(context).edit().putFloat(KEY_DEFAULT_SPEED, speed.coerceIn(0.25f, 3f)).apply()
    }

    /** Remember the last manually picked playback speed across videos. */
    fun isRememberSpeedEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REMEMBER_SPEED, false)

    fun setRememberSpeedEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REMEMBER_SPEED, enabled).apply()
    }

    /** Always prefer the video's original audio track instead of auto-dubbed tracks. */
    fun isPreferOriginalAudioEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PREFER_ORIGINAL_AUDIO, true)

    fun setPreferOriginalAudioEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREFER_ORIGINAL_AUDIO, enabled).apply()
    }

    /** Fullscreen swipe gestures: left brightness, right volume, horizontal seek preview. */
    fun isSwipeControlsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SWIPE_CONTROLS_ENABLED, true)

    fun setSwipeControlsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SWIPE_CONTROLS_ENABLED, enabled).apply()
    }

    /** Long-press hold on player for temporary 2x speed. */
    fun isHold2xEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HOLD_2X_ENABLED, true)

    fun setHold2xEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HOLD_2X_ENABLED, enabled).apply()
    }

    /** Gradient seekbar track in player controls. */
    fun isGradientSeekbarEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GRADIENT_SEEKBAR_ENABLED, true)

    fun setGradientSeekbarEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GRADIENT_SEEKBAR_ENABLED, enabled).apply()
        UiPrefs.gradientSeekbar = enabled
    }

    /** Soft video-color glow behind fullscreen letterbox bars. */
    fun isAmbientLetterboxEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AMBIENT_LETTERBOX_ENABLED, true)

    fun setAmbientLetterboxEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AMBIENT_LETTERBOX_ENABLED, enabled).apply()
        UiPrefs.ambientLetterbox = enabled
    }

    /** Subtle micro-haptics on likes, subscribe, skips, and gestures. */
    fun isHapticsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAPTICS_ENABLED, true)

    fun setHapticsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HAPTICS_ENABLED, enabled).apply()
        UiPrefs.haptics = enabled
    }

    // Customizable quick-action overlay pills on the player
    fun isOverlayLoopEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OVERLAY_LOOP, true)
    fun setOverlayLoopEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_LOOP, enabled).apply(); UiPrefs.overlayLoop = enabled
    }

    fun isOverlayMuteEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OVERLAY_MUTE, false)
    fun setOverlayMuteEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_MUTE, enabled).apply(); UiPrefs.overlayMute = enabled
    }

    fun isOverlayLockEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OVERLAY_LOCK, true)
    fun setOverlayLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_LOCK, enabled).apply(); UiPrefs.overlayLock = enabled
    }

    fun isOverlayTimestampEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OVERLAY_TIMESTAMP, true)
    fun setOverlayTimestampEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_TIMESTAMP, enabled).apply(); UiPrefs.overlayTimestamp = enabled
    }

    fun isOverlayScreenshotEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_OVERLAY_SCREENSHOT, true)
    fun setOverlayScreenshotEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_OVERLAY_SCREENSHOT, enabled).apply(); UiPrefs.overlayScreenshot = enabled
    }

    // Interface Cleanup ("Hide" toggles)
    fun isHideShortsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_SHORTS, false)
    fun setHideShortsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_SHORTS, enabled).apply(); UiPrefs.hideShorts = enabled
    }

    fun isHideMembersOnlyEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_MEMBERS_ONLY, false)
    fun setHideMembersOnlyEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_MEMBERS_ONLY, enabled).apply(); UiPrefs.hideMembersOnly = enabled
    }

    fun isHideLiveEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_LIVE, false)
    fun setHideLiveEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_LIVE, enabled).apply(); UiPrefs.hideLive = enabled
    }

    fun isHideMixesEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_MIXES, false)
    fun setHideMixesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_MIXES, enabled).apply(); UiPrefs.hideMixes = enabled
    }

    fun isHideCommentsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_COMMENTS, false)
    fun setHideCommentsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_COMMENTS, enabled).apply(); UiPrefs.hideComments = enabled
    }

    fun isHideMusicEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_MUSIC, false)
    fun setHideMusicEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_MUSIC, enabled).apply(); UiPrefs.hideMusic = enabled
    }

    fun isHideMoviesEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_HIDE_MOVIES, false)
    fun setHideMoviesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_MOVIES, enabled).apply(); UiPrefs.hideMovies = enabled
    }

    fun isOnlySubscribedHomeEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ONLY_SUBSCRIBED_HOME, false)
    fun setOnlySubscribedHomeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONLY_SUBSCRIBED_HOME, enabled).apply(); UiPrefs.onlySubscribedHome = enabled
    }

    fun getUiThemeStyle(context: Context): String =
        prefs(context).getString(KEY_UI_THEME_STYLE, "OBSIDIAN") ?: "OBSIDIAN"
    fun setUiThemeStyle(context: Context, style: String) {
        prefs(context).edit().putString(KEY_UI_THEME_STYLE, style).apply(); UiPrefs.uiThemeStyle = style
    }

    fun getHomeCardStyle(context: Context): String =
        prefs(context).getString(KEY_HOME_CARD_STYLE, "ROUNDED_CARD") ?: "ROUNDED_CARD"
    fun setHomeCardStyle(context: Context, style: String) {
        prefs(context).edit().putString(KEY_HOME_CARD_STYLE, style).apply(); UiPrefs.homeCardStyle = style
    }

    fun getNavBarStyle(context: Context): String =
        prefs(context).getString(KEY_NAV_BAR_STYLE, "FLOATING_PILL") ?: "FLOATING_PILL"
    fun setNavBarStyle(context: Context, style: String) {
        prefs(context).edit().putString(KEY_NAV_BAR_STYLE, style).apply(); UiPrefs.navBarStyle = style
    }

    private const val LOW_RAM_BYTES_THRESHOLD = 2_600L * 1024L * 1024L
    @Volatile private var cachedLowRam: Boolean? = null

    /** True on Android Go / low-RAM devices or phones with ~2.5 GB usable RAM or less (e.g. 2 GB Redmi 6A). */
    fun isLowRamHardware(context: Context): Boolean {
        cachedLowRam?.let { return it }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val low = if (am == null) {
            false
        } else if (am.isLowRamDevice) {
            true
        } else {
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            mi.totalMem in 1L..LOW_RAM_BYTES_THRESHOLD
        }
        cachedLowRam = low
        return low
    }

    fun isLiteMotionEnabled(context: Context): Boolean {
        val sp = prefs(context)
        return if (sp.contains(KEY_LITE_MOTION)) sp.getBoolean(KEY_LITE_MOTION, false)
        else isLowRamHardware(context)
    }
    fun setLiteMotionEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LITE_MOTION, enabled).apply(); UiPrefs.liteMotion = enabled
    }

    /** Reopen the last watched video/queue/music mode on launch after closing or crashing (default off). */
    fun isRestoreLastSessionEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_RESTORE_LAST_SESSION, false)
    fun setRestoreLastSessionEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_RESTORE_LAST_SESSION, enabled).apply()
    }

    /** Optional direct Hardware Composer SurfaceView for smoother playback on budget phones (requires restart). */
    fun isHardwareSurfaceViewEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HW_SURFACE_VIEW, false)
    fun setHardwareSurfaceViewEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HW_SURFACE_VIEW, enabled).apply()
    }

    /** YouTube content region override ("AUTO" = device locale, or ISO-3166-1 alpha-2 code like "US", "JP"). */
    fun getContentRegion(context: Context): String =
        prefs(context).getString(KEY_CONTENT_REGION, ContentRegion.AUTO) ?: ContentRegion.AUTO
    fun setContentRegion(context: Context, code: String) {
        prefs(context).edit().putString(KEY_CONTENT_REGION, code).apply()
    }

    /** When a custom region is selected, skip account cookie & visitorData on discovery feeds (Home, Trending, Shorts). */
    fun isRegionIsolateFeedEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REGION_ISOLATE_FEED, true)
    fun setRegionIsolateFeedEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_REGION_ISOLATE_FEED, enabled).apply()
    }
}

/** Compose-observable mirror of visual/filter settings so toggles apply live without restarting. */
object UiPrefs {
    @Volatile private var loaded = false
    var amoled by mutableStateOf(false)
    var gradientSeekbar by mutableStateOf(true)
    var ambientLetterbox by mutableStateOf(true)
    var haptics by mutableStateOf(true)
    var overlayLoop by mutableStateOf(true)
    var overlayMute by mutableStateOf(false)
    var overlayLock by mutableStateOf(true)
    var overlayTimestamp by mutableStateOf(true)
    var overlayScreenshot by mutableStateOf(true)
    var hideShorts by mutableStateOf(false)
    var hideMembersOnly by mutableStateOf(false)
    var hideLive by mutableStateOf(false)
    var hideMixes by mutableStateOf(false)
    var hideComments by mutableStateOf(false)
    var hideMusic by mutableStateOf(false)
    var hideMovies by mutableStateOf(false)
    var onlySubscribedHome by mutableStateOf(false)
    var uiThemeStyle by mutableStateOf("OBSIDIAN")
    var homeCardStyle by mutableStateOf("ROUNDED_CARD")
    var navBarStyle by mutableStateOf("FLOATING_PILL")
    var liteMotion by mutableStateOf(false)

    fun ensureLoaded(context: Context) {
        if (!loaded) load(context)
    }

    fun load(context: Context) {
        val p = SettingsPrefs
        amoled = p.isAmoledEnabled(context)
        gradientSeekbar = p.isGradientSeekbarEnabled(context)
        ambientLetterbox = p.isAmbientLetterboxEnabled(context)
        haptics = p.isHapticsEnabled(context)
        overlayLoop = p.isOverlayLoopEnabled(context)
        overlayMute = p.isOverlayMuteEnabled(context)
        overlayLock = p.isOverlayLockEnabled(context)
        overlayTimestamp = p.isOverlayTimestampEnabled(context)
        overlayScreenshot = p.isOverlayScreenshotEnabled(context)
        hideShorts = p.isHideShortsEnabled(context)
        hideMembersOnly = p.isHideMembersOnlyEnabled(context)
        hideLive = p.isHideLiveEnabled(context)
        hideMixes = p.isHideMixesEnabled(context)
        hideComments = p.isHideCommentsEnabled(context)
        hideMusic = p.isHideMusicEnabled(context)
        hideMovies = p.isHideMoviesEnabled(context)
        onlySubscribedHome = p.isOnlySubscribedHomeEnabled(context)
        uiThemeStyle = p.getUiThemeStyle(context)
        homeCardStyle = p.getHomeCardStyle(context)
        navBarStyle = p.getNavBarStyle(context)
        liteMotion = p.isLiteMotionEnabled(context)
        loaded = true
    }
}
