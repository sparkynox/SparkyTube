package dev.sparkynox.sparkytube.lunokit.lyrics

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import dev.sparkynox.sparkytube.R
import java.io.File
import java.io.FileOutputStream

/** Background option shown in Lyrics Studio V3.0. */
class LyricsBgOption(
    val id: String,
    val label: String,
    val pack: String, // "anime" | "voxel" | "special"
    val drawableRes: Int? = null,
    val accent: Color = Color(0xFFF9A8D4),
    val defaultEffect: String = "sakura",
    val defaultFont: String = "cinema",
    val defaultBlur: Int = 2,
    val defaultDim: Int = 34,
)

class LyricsAnimOption(val id: String, val label: String, val desc: String)
class LyricsEffectOption(val id: String, val label: String, val desc: String)
class LyricsFontOption(
    val id: String,
    val label: String,
    val fontFamily: FontFamily,
    val fontStyle: FontStyle = FontStyle.Normal,
    val sizeScale: Float = 1f,
)
class LyricsPreset(
    val label: String,
    val bgId: String,
    val animId: String,
    val effectId: String,
    val fontId: String,
    val blurDp: Int,
    val dimPercent: Int,
    val align: String,
)

/**
 * Live Compose-observable preferences for SparkyTube V3.0 Music Mode Lyrics.
 * Every toggle updates LyricsLayer immediately without restarting playback.
 */
object LyricsPrefs {
    private const val PREFS = "sparky_lyrics_v3"
    private const val CUSTOM_BG_FILE = "lyrics_custom_bg.jpg"

    private const val K_BG = "bg_id"
    private const val K_ANIM = "anim_id"
    private const val K_FX = "fx_id"
    private const val K_FONT = "font_id"
    private const val K_BLUR = "blur_dp"
    private const val K_DIM = "dim_pct"
    private const val K_SIZE = "font_sp"
    private const val K_ALIGN = "align"
    private const val K_KB = "ken_burns"
    private const val K_PULSE = "beat_pulse"
    private const val K_HEADER = "show_header"
    private const val K_TS = "show_ts"

    val bgOptions: List<LyricsBgOption> = listOf(
        LyricsBgOption("torii", "Torii Sunset", "anime", R.drawable.lyrics_bg_torii, Color(0xFFF9A8D4), "sakura", "cinema", 1, 32),
        LyricsBgOption("river", "River Breeze", "anime", R.drawable.lyrics_bg_river, Color(0xFF6EE7B7), "sunbeams", "poetic", 2, 42),
        LyricsBgOption("twilight", "Twilight Horizon", "anime", R.drawable.lyrics_bg_twilight, Color(0xFFFDBA74), "stars", "cinema", 1, 36),
        LyricsBgOption("clouds", "Summer Clouds", "anime", R.drawable.lyrics_bg_clouds, Color(0xFF7DD3FC), "bokeh", "rounded", 2, 46),
        LyricsBgOption("blossom", "Blossom Valley", "voxel", R.drawable.lyrics_bg_blossom, Color(0xFFFBCFE8), "sakura", "pixel", 2, 38),
        LyricsBgOption("village", "Village Dusk", "voxel", R.drawable.lyrics_bg_village, Color(0xFFFCD34D), "fireflies", "pixel", 1, 40),
        LyricsBgOption("lantern", "Lantern Path", "voxel", R.drawable.lyrics_bg_lantern, Color(0xFFFDE047), "fireflies", "modern", 2, 42),
        LyricsBgOption("lotus", "Lotus Pond", "voxel", R.drawable.lyrics_bg_lotus, Color(0xFFF9A8D4), "sunbeams", "poetic", 2, 38),
        LyricsBgOption("cover", "Cover Aura", "special", null, Color(0xFFC4B5FD), "bokeh", "modern", 0, 26),
        LyricsBgOption("amoled", "AMOLED Pure", "special", null, Color(0xFFFF453A), "none", "modern", 0, 0),
        LyricsBgOption("custom", "Custom Photo", "special", null, Color(0xFFE9D5FF), "bokeh", "cinema", 2, 36),
    )

    val animOptions: List<LyricsAnimOption> = listOf(
        LyricsAnimOption("cinema", "Cinema Blur Reveal", "Words glide up & unblur smoothly like an anime ED"),
        LyricsAnimOption("wave", "Lyric Wave", "Active words bounce upward with a glowing ripple"),
        LyricsAnimOption("neon", "Liquid Karaoke Fill", "Smooth L→R gradient sweep across the letters"),
        LyricsAnimOption("pill", "Glass Focus Card", "Frosted glass card with glowing accent bar"),
        LyricsAnimOption("typewriter", "Typewriter Beam", "Letter-by-letter reveal with glowing caret"),
        LyricsAnimOption("deck", "3D Float Deck", "Active line lifts forward with 3D perspective"),
    )

    val effectOptions: List<LyricsEffectOption> = listOf(
        LyricsEffectOption("sakura", "Sakura Petals", "Drifting petals"),
        LyricsEffectOption("fireflies", "Fireflies", "Warm golden glow"),
        LyricsEffectOption("rain", "Soft Rain", "Moody streaks"),
        LyricsEffectOption("stars", "Shooting Stars", "Twinkles + meteor"),
        LyricsEffectOption("sunbeams", "Sunbeams", "Golden rays"),
        LyricsEffectOption("bokeh", "Bokeh Orbs", "Soft light float"),
        LyricsEffectOption("none", "Clean", "No particles"),
    )

    val fontOptions: List<LyricsFontOption> by lazy {
        listOf(
            LyricsFontOption("modern", "Modern Sans", FontFamily(Font(R.font.poppins, FontWeight.Bold)), FontStyle.Normal, 0.96f),
            LyricsFontOption("cinema", "Cinema Serif", FontFamily(Font(R.font.lyrics_cinema, FontWeight.Normal)), FontStyle.Normal, 1.04f),
            LyricsFontOption("poetic", "Poetic Italic", FontFamily(Font(R.font.lyrics_poetic, FontWeight.Normal)), FontStyle.Italic, 1.18f),
            LyricsFontOption("pixel", "Voxel Pixel", FontFamily(Font(R.font.lyrics_pixel, FontWeight.Bold)), FontStyle.Normal, 0.78f),
            LyricsFontOption("poster", "Poster Caps", FontFamily(Font(R.font.lyrics_poster, FontWeight.Normal)), FontStyle.Normal, 1.16f),
            LyricsFontOption("rounded", "Soft Rounded", FontFamily(Font(R.font.lyrics_rounded, FontWeight.Normal)), FontStyle.Normal, 0.96f),
        )
    }

    val presets: List<LyricsPreset> = listOf(
        LyricsPreset("Torii Dream", "torii", "cinema", "sakura", "cinema", 1, 32, "center"),
        LyricsPreset("Voxel Fireflies", "village", "typewriter", "fireflies", "pixel", 1, 40, "left"),
        LyricsPreset("Rainy Twilight", "twilight", "neon", "rain", "poetic", 2, 38, "left"),
        LyricsPreset("Lotus Sunbeams", "lotus", "wave", "sunbeams", "rounded", 2, 38, "center"),
        LyricsPreset("Lantern Glass", "lantern", "pill", "fireflies", "modern", 3, 42, "left"),
    )

    @Volatile private var loaded = false

    var bgId by mutableStateOf("torii"); private set
    var animId by mutableStateOf("cinema"); private set
    var effectId by mutableStateOf("sakura"); private set
    var fontId by mutableStateOf("cinema"); private set
    var blurDp by mutableIntStateOf(1); private set
    var dimPercent by mutableIntStateOf(32); private set
    var fontSizeSp by mutableIntStateOf(22); private set
    var align by mutableStateOf("center"); private set
    var kenBurns by mutableStateOf(true); private set
    var beatPulse by mutableStateOf(true); private set
    var showHeader by mutableStateOf(true); private set
    var showTimestamps by mutableStateOf(false); private set
    var customBgVersion by mutableIntStateOf(0); private set

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ensureLoaded(ctx: Context) {
        if (!loaded) load(ctx)
    }

    fun load(ctx: Context) {
        val p = sp(ctx)
        bgId = p.getString(K_BG, "torii") ?: "torii"
        animId = p.getString(K_ANIM, "cinema") ?: "cinema"
        effectId = p.getString(K_FX, "sakura") ?: "sakura"
        fontId = p.getString(K_FONT, "cinema") ?: "cinema"
        blurDp = p.getInt(K_BLUR, 1).coerceIn(0, 16)
        dimPercent = p.getInt(K_DIM, 32).coerceIn(0, 80)
        fontSizeSp = p.getInt(K_SIZE, 22).coerceIn(16, 30)
        align = if (p.getString(K_ALIGN, "center") == "left") "left" else "center"
        kenBurns = p.getBoolean(K_KB, true)
        beatPulse = p.getBoolean(K_PULSE, true)
        showHeader = p.getBoolean(K_HEADER, true)
        showTimestamps = p.getBoolean(K_TS, false)
        loaded = true
    }

    fun setBg(ctx: Context, id: String, applyDefaults: Boolean = false) {
        bgId = id
        val ed = sp(ctx).edit().putString(K_BG, id)
        if (applyDefaults) {
            val opt = bgOptions.firstOrNull { it.id == id }
            if (opt != null) {
                effectId = opt.defaultEffect
                fontId = opt.defaultFont
                blurDp = opt.defaultBlur
                dimPercent = opt.defaultDim
                ed.putString(K_FX, effectId)
                    .putString(K_FONT, fontId)
                    .putInt(K_BLUR, blurDp)
                    .putInt(K_DIM, dimPercent)
            }
        }
        ed.apply()
    }

    fun setAnim(ctx: Context, id: String) {
        animId = id
        sp(ctx).edit().putString(K_ANIM, id).apply()
    }

    fun setEffect(ctx: Context, id: String) {
        effectId = id
        sp(ctx).edit().putString(K_FX, id).apply()
    }

    fun setFont(ctx: Context, id: String) {
        fontId = id
        sp(ctx).edit().putString(K_FONT, id).apply()
    }

    fun setBlur(ctx: Context, dp: Int) {
        val v = dp.coerceIn(0, 16)
        blurDp = v
        sp(ctx).edit().putInt(K_BLUR, v).apply()
    }

    fun setDim(ctx: Context, pct: Int) {
        val v = pct.coerceIn(0, 80)
        dimPercent = v
        sp(ctx).edit().putInt(K_DIM, v).apply()
    }

    fun setFontSize(ctx: Context, spVal: Int) {
        val v = spVal.coerceIn(16, 30)
        fontSizeSp = v
        sp(ctx).edit().putInt(K_SIZE, v).apply()
    }

    fun setAlignMode(ctx: Context, value: String) {
        val v = if (value == "left") "left" else "center"
        align = v
        sp(ctx).edit().putString(K_ALIGN, v).apply()
    }

    fun setKenBurnsEnabled(ctx: Context, on: Boolean) {
        kenBurns = on
        sp(ctx).edit().putBoolean(K_KB, on).apply()
    }

    fun setBeatPulseEnabled(ctx: Context, on: Boolean) {
        beatPulse = on
        sp(ctx).edit().putBoolean(K_PULSE, on).apply()
    }

    fun setShowHeaderEnabled(ctx: Context, on: Boolean) {
        showHeader = on
        sp(ctx).edit().putBoolean(K_HEADER, on).apply()
    }

    fun setShowTimestampsEnabled(ctx: Context, on: Boolean) {
        showTimestamps = on
        sp(ctx).edit().putBoolean(K_TS, on).apply()
    }

    fun applyPreset(ctx: Context, preset: LyricsPreset) {
        bgId = preset.bgId
        animId = preset.animId
        effectId = preset.effectId
        fontId = preset.fontId
        blurDp = preset.blurDp
        dimPercent = preset.dimPercent
        align = preset.align
        sp(ctx).edit()
            .putString(K_BG, preset.bgId)
            .putString(K_ANIM, preset.animId)
            .putString(K_FX, preset.effectId)
            .putString(K_FONT, preset.fontId)
            .putInt(K_BLUR, preset.blurDp)
            .putInt(K_DIM, preset.dimPercent)
            .putString(K_ALIGN, preset.align)
            .apply()
    }

    fun bgOption(id: String = bgId): LyricsBgOption =
        bgOptions.firstOrNull { it.id == id } ?: bgOptions.first()

    fun fontOption(id: String = fontId): LyricsFontOption =
        fontOptions.firstOrNull { it.id == id } ?: fontOptions.first()

    fun animOption(id: String = animId): LyricsAnimOption =
        animOptions.firstOrNull { it.id == id } ?: animOptions.first()

    fun effectOption(id: String = effectId): LyricsEffectOption =
        effectOptions.firstOrNull { it.id == id } ?: effectOptions.first()

    fun customBgFile(ctx: Context): File = File(ctx.applicationContext.filesDir, CUSTOM_BG_FILE)

    fun hasCustomBg(ctx: Context): Boolean = customBgFile(ctx).let { it.exists() && it.length() > 100L }

    /**
     * Downscales a user-selected gallery image to max 1280px so low-RAM phones never OOM,
     * saves it into app-private storage, and activates the "custom" background live.
     */
    fun saveCustomBackground(ctx: Context, uri: Uri): Boolean {
        return try {
            val cr = ctx.applicationContext.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            val opened = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds); true } ?: false
            if (!opened || bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
            var sample = 1
            val maxRaw = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxRaw / sample > 2048) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return false
            val maxDim = 1280f
            val ratio = minOf(1f, maxDim / maxOf(decoded.width, decoded.height).toFloat())
            val outBmp = if (ratio < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * ratio).toInt().coerceAtLeast(1),
                    (decoded.height * ratio).toInt().coerceAtLeast(1),
                    true,
                ).also { if (it !== decoded) decoded.recycle() }
            } else {
                decoded
            }
            val dest = customBgFile(ctx)
            val tmp = File(dest.parentFile, "$CUSTOM_BG_FILE.tmp")
            FileOutputStream(tmp).use { outBmp.compress(Bitmap.CompressFormat.JPEG, 84, it) }
            outBmp.recycle()
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            setBg(ctx, "custom", applyDefaults = false)
            customBgVersion++
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun summary(): String =
        "${bgOption().label} · ${animOption().label} · ${effectOption().label} · ${fontOption().label}"
}
