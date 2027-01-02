package dev.sparkynox.sparkytube.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sparkynox.sparkytube.extractor.InnerTubeXResolver
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.logs.LogRecorder
import dev.sparkynox.sparkytube.search.NewPipeSearch
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale

/**
 * Single source of truth for YouTube content region (`gl` / NewPipe ContentCountry / suggest `gl`).
 * Default is "AUTO" (device country, falling back to "US").
 *
 * When a custom region is selected and [isolateFeed] is enabled (default true), discovery feeds
 * (Home, Trending, Shorts) skip the signed-in Google account cookie and device `visitorData` so
 * YouTube does not keep serving the account's home-country recommendations. Subscriptions, Library,
 * History, Likes, Comments, and the account avatar stay signed in.
 */
object ContentRegion {
    const val AUTO = "AUTO"

    data class RegionOption(val code: String, val name: String, val flag: String)

    val OPTIONS: List<RegionOption> = listOf(
        RegionOption(AUTO, "Auto (Device)", "\uD83C\uDF10"),
        RegionOption("US", "United States", "\uD83C\uDDFA\uD83C\uDDF8"),
        RegionOption("GB", "United Kingdom", "\uD83C\uDDEC\uD83C\uDDE7"),
        RegionOption("CA", "Canada", "\uD83C\uDDE8\uD83C\uDDE6"),
        RegionOption("AU", "Australia", "\uD83C\uDDE6\uD83C\uDDFA"),
        RegionOption("JP", "Japan", "\uD83C\uDDEF\uD83C\uDDF5"),
        RegionOption("KR", "South Korea", "\uD83C\uDDF0\uD83C\uDDF7"),
        RegionOption("DE", "Germany", "\uD83C\uDDE9\uD83C\uDDEA"),
        RegionOption("FR", "France", "\uD83C\uDDEB\uD83C\uDDF7"),
        RegionOption("SG", "Singapore", "\uD83C\uDDF8\uD83C\uDDEC"),
        RegionOption("NL", "Netherlands", "\uD83C\uDDF3\uD83C\uDDF1"),
        RegionOption("SE", "Sweden", "\uD83C\uDDF8\uD83C\uDDEA"),
        RegionOption("BR", "Brazil", "\uD83C\uDDE7\uD83C\uDDF7"),
        RegionOption("MX", "Mexico", "\uD83C\uDDF2\uD83C\uDDFD"),
        RegionOption("ES", "Spain", "\uD83C\uDDEA\uD83C\uDDF8"),
        RegionOption("IT", "Italy", "\uD83C\uDDEE\uD83C\uDDF9"),
        RegionOption("TW", "Taiwan", "\uD83C\uDDF9\uD83C\uDDFC"),
        RegionOption("PH", "Philippines", "\uD83C\uDDF5\uD83C\uDDED"),
        RegionOption("ID", "Indonesia", "\uD83C\uDDEE\uD83C\uDDE9"),
        RegionOption("IN", "India", "\uD83C\uDDEE\uD83C\uDDF3"),
    )

    private val validCodes = OPTIONS.mapTo(HashSet()) { it.code }

    var selected by mutableStateOf(AUTO)
        private set

    var isolateFeed by mutableStateOf(true)
        private set

    var version by mutableIntStateOf(0)
        private set

    @Volatile
    var dirty: Boolean = false

    fun normalize(raw: String?): String {
        val code = raw?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return if (code in validCodes) code else AUTO
    }

    fun deviceCountry(): String =
        Locale.getDefault().country.uppercase(Locale.ROOT).ifBlank { "US" }

    /** Active ISO 3166-1 alpha-2 country code sent to YouTube (`gl`, `ContentCountry`, `cr`). */
    fun code(): String = if (selected == AUTO) deviceCountry() else selected

    fun isCustom(): Boolean = selected != AUTO

    /** True when discovery feeds (Home, Trending, Shorts) should drop account cookies & visitorData. */
    fun isolateActive(): Boolean = isCustom() && isolateFeed

    fun regionHint(): String = when (code()) {
        "US" -> "USA"
        "GB" -> "UK"
        "KR" -> "Korea"
        else -> optionFor().name
    }

    fun trendingQuery(): String =
        if (isolateActive()) "trending ${regionHint()}" else "trending"

    fun homeFallbackQuery(): String =
        if (isCustom()) "popular videos ${regionHint()} today" else "popular videos today"

    fun shortsQuery(): String =
        if (isolateActive()) "#shorts ${regionHint()}" else "#shorts"

    fun optionFor(code: String = selected): RegionOption {
        val norm = normalize(code)
        return OPTIONS.firstOrNull { it.code == norm } ?: OPTIONS.first()
    }

    fun label(code: String = selected): String {
        val opt = optionFor(code)
        return if (opt.code == AUTO) "${opt.flag} Auto (${deviceCountry()})"
        else "${opt.flag} ${opt.name} (${opt.code})"
    }

    fun settingsOptions(): List<Pair<String, String>> = OPTIONS.map { opt ->
        opt.code to if (opt.code == AUTO) "${opt.flag} Auto (Device)" else "${opt.flag} ${opt.name} (${opt.code})"
    }

    fun init(context: Context) {
        val prev = selected
        val prevIsolate = isolateFeed
        selected = normalize(SettingsPrefs.getContentRegion(context))
        isolateFeed = SettingsPrefs.isRegionIsolateFeedEnabled(context)
        applyToExtractors(clearCaches = false)
        if (prev != selected || prevIsolate != isolateFeed) {
            version++
            dirty = true
        }
    }

    fun set(context: Context, regionCode: String) {
        val next = normalize(regionCode)
        val changed = next != selected
        SettingsPrefs.setContentRegion(context, next)
        selected = next
        applyToExtractors(clearCaches = changed)
        if (changed) {
            version++
            dirty = true
            LogRecorder.i("Region", "content region -> $next (effective gl=${code()}, isolate=$isolateFeed)")
        }
    }

    fun setIsolateFeed(context: Context, on: Boolean) {
        val changed = on != isolateFeed
        SettingsPrefs.setRegionIsolateFeedEnabled(context, on)
        isolateFeed = on
        if (changed) {
            version++
            dirty = true
            LogRecorder.i("Region", "isolateFeed -> $on (selected=$selected, gl=${code()})")
        }
    }

    private fun applyToExtractors(clearCaches: Boolean) {
        val gl = code()
        runCatching {
            NewPipe.setPreferredContentCountry(ContentCountry(gl))
            NewPipe.setPreferredLocalization(Localization("en", gl))
        }
        runCatching { InnerTubeXResolver.updateLocale(gl) }
        if (clearCaches) {
            runCatching { NewPipeSearch.clearSuggestionCache() }
            runCatching { StreamExtractor.clearCache() }
        }
    }
}
