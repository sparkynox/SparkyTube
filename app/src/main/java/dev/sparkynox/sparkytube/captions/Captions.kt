package dev.sparkynox.sparkytube.captions

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.session.MediaController
import androidx.media3.ui.PlayerView
import dev.sparkynox.sparkytube.extractor.StreamExtractor
import dev.sparkynox.sparkytube.logs.LogRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.ServiceList

// CC / subtitles. Tracks come from the extractor, the text is parsed here and drawn in a TextView
// inside the player's overlay, so it follows the player into the mini player and fullscreen.
object Captions {

    class Track(val label: String, val lang: String, val url: String, val auto: Boolean)
    data class Cue(val start: Long, val end: Long, val text: String)

    val tracks = mutableStateListOf<Track>()
    val transcriptCues = mutableStateListOf<Cue>()
    var selected by mutableIntStateOf(-1); private set
    var loading by mutableStateOf(false); private set
    var transcriptLoading by mutableStateOf(false); private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val http by lazy { dev.sparkynox.sparkytube.net.SharedHttp.base }
    private var cues: List<Cue> = emptyList()
    private var transcriptTrackIndex = -1
    private var job: Job? = null
    private var transcriptJob: Job? = null
    private var videoId: String? = null
    private var view: TextView? = null
    private var controller: (() -> MediaController?)? = null
    private var prefs: android.content.SharedPreferences? = null

    private var wantOn: Boolean
        get() = prefs?.getBoolean("on", false) ?: false
        set(v) { prefs?.edit()?.putBoolean("on", v)?.apply() }
    private var wantLang: String
        get() = prefs?.getString("lang", "en") ?: "en"
        set(v) { prefs?.edit()?.putString("lang", v)?.apply() }

    fun attach(playerView: PlayerView, ctl: () -> MediaController?) {
        val ctx = playerView.context
        prefs = ctx.getSharedPreferences("sparkytube_cc", Context.MODE_PRIVATE)
        controller = ctl
        val overlay = playerView.overlayFrameLayout ?: return
        val d = ctx.resources.displayMetrics.density
        val tv = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xAA000000.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setPadding((8 * d).toInt(), (2 * d).toInt(), (8 * d).toInt(), (2 * d).toInt())
            visibility = android.view.View.GONE
            isClickable = false
        }
        overlay.addView(
            tv,
            FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = (44 * d).toInt()
                marginStart = (24 * d).toInt()
                marginEnd = (24 * d).toInt()
            }
        )
        view = tv
        main.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val tv = view
            val c = controller?.invoke()
            if (tv != null && selected >= 0 && c != null && cues.isNotEmpty()) {
                val pos = c.currentPosition
                val cue = cues.firstOrNull { pos >= it.start && pos < it.end }
                if (cue == null) tv.visibility = android.view.View.GONE
                else {
                    if (tv.text.toString() != cue.text) tv.text = cue.text
                    tv.visibility = android.view.View.VISIBLE
                }
            } else tv?.visibility = android.view.View.GONE
            main.postDelayed(this, 250L)
        }
    }

    // a new video started: forget the old tracks and look for this one's
    fun onVideo(id: String?) {
        if (id == null || id == videoId) return
        videoId = id
        job?.cancel()
        transcriptJob?.cancel()
        tracks.clear(); transcriptCues.clear(); cues = emptyList(); selected = -1; transcriptTrackIndex = -1
        transcriptLoading = false
        view?.visibility = android.view.View.GONE
        loading = true
        job = scope.launch {
            try {
                var found = fetchViaInnerTube(id)
                if (found.isEmpty()) {
                    StreamExtractor.init()
                    val ex = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$id")
                    ex.fetchPage()
                    found = ex.getSubtitles(MediaFormat.VTT).filter { it.isUrl }.map {
                        val name = it.displayLanguageName ?: it.languageTag ?: "?"
                        Track(if (it.isAutoGenerated) "$name (auto)" else name, it.languageTag ?: "", it.content, it.isAutoGenerated)
                    }.sortedBy { it.auto }
                }
                if (videoId != id) return@launch
                main.post {
                    if (videoId != id) return@post
                    tracks.clear(); tracks.addAll(found)
                    loading = false
                    LogRecorder.i("CC", "${found.size} caption tracks for $id")
                    if (wantOn && found.isNotEmpty()) {
                        val i = found.indexOfFirst { it.lang.startsWith(wantLang) && !it.auto }
                            .takeIf { it >= 0 } ?: found.indexOfFirst { it.lang.startsWith(wantLang) }.takeIf { it >= 0 } ?: 0
                        select(i)
                    }
                }
            } catch (e: Exception) {
                LogRecorder.w("CC", "tracks failed for $id: ${e.message}")
                main.post { if (videoId == id) loading = false }
            }
        }
    }

    private fun fetchViaInnerTube(videoId: String): List<Track> {
        for ((client, nameId) in listOf("MWEB" to "2", "WEB" to "1")) {
            try {
                val body = org.json.JSONObject()
                    .put("videoId", videoId)
                    .put("contentCheckOk", true)
                    .put("racyCheckOk", true)
                val root = dev.sparkynox.sparkytube.homefeed.InnerTubeClient.post("player", body, client, nameId)
                val arr = root.optJSONObject("captions")
                    ?.optJSONObject("playerCaptionsTracklistRenderer")
                    ?.optJSONArray("captionTracks") ?: continue
                val out = ArrayList<Track>(arr.length())
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val rawUrl = t.optString("baseUrl", "").takeIf { it.isNotBlank() } ?: continue
                    val url = if (rawUrl.contains("fmt=")) rawUrl
                        else rawUrl + (if (rawUrl.contains('?')) "&" else "?") + "fmt=vtt"
                    val lang = t.optString("languageCode", "")
                    val nameObj = t.optJSONObject("name")
                    val name = nameObj?.optString("simpleText")?.takeIf { it.isNotBlank() }
                        ?: nameObj?.optJSONArray("runs")?.let { r ->
                            (0 until r.length()).joinToString("") { r.optJSONObject(it)?.optString("text").orEmpty() }
                        }?.takeIf { it.isNotBlank() }
                        ?: lang.ifBlank { "?" }
                    val auto = t.optString("kind") == "asr"
                    out.add(Track(if (auto) "$name (auto)" else name, lang, url, auto))
                }
                if (out.isNotEmpty()) {
                    LogRecorder.d("CC", "got ${out.size} track(s) via signed-in InnerTube ($client)")
                    return out.sortedBy { it.auto }
                }
            } catch (e: Exception) {
                LogRecorder.d("CC", "InnerTube($client) captions failed: ${e.message}")
            }
        }
        return emptyList()
    }

    fun select(index: Int) {
        if (index < 0 || index >= tracks.size) {
            selected = -1; wantOn = false; cues = emptyList()
            view?.visibility = android.view.View.GONE
            return
        }
        val t = tracks[index]
        selected = index
        wantOn = true
        wantLang = t.lang.substringBefore('-').ifBlank { "en" }
        val id = videoId
        scope.launch {
            try {
                val body = http.newCall(Request.Builder().url(t.url).build()).execute().use { r ->
                    if (!r.isSuccessful) error("http ${r.code}") else r.body?.string().orEmpty()
                }
                val parsed = parse(body)
                LogRecorder.i("CC", "${t.label}: ${parsed.size} cues")
                main.post {
                    if (videoId == id && selected == index) {
                        cues = parsed
                        transcriptTrackIndex = index
                        transcriptCues.clear()
                        transcriptCues.addAll(parsed)
                    }
                }
            } catch (e: Exception) {
                LogRecorder.w("CC", "load ${t.label} failed: ${e.message}")
                main.post { if (videoId == id) { selected = -1; android.widget.Toast.makeText(view?.context ?: return@post, "Couldn't load captions", android.widget.Toast.LENGTH_SHORT).show() } }
            }
        }
    }

    /** Loads cues into transcriptCues without turning on the video overlay captions. */
    fun ensureLoadedForTranscript() {
        if (transcriptCues.isNotEmpty() || transcriptLoading || tracks.isEmpty()) return
        val idx = when {
            selected >= 0 && selected < tracks.size -> selected
            else -> tracks.indexOfFirst { it.lang.startsWith(wantLang) && !it.auto }
                .takeIf { it >= 0 }
                ?: tracks.indexOfFirst { it.lang.startsWith(wantLang) }.takeIf { it >= 0 }
                ?: 0
        }
        val t = tracks[idx]
        if (selected == idx && cues.isNotEmpty()) {
            transcriptTrackIndex = idx
            transcriptCues.clear()
            transcriptCues.addAll(cues)
            return
        }
        val id = videoId
        transcriptLoading = true
        transcriptJob?.cancel()
        transcriptJob = scope.launch {
            try {
                val body = http.newCall(Request.Builder().url(t.url).build()).execute().use { r ->
                    if (!r.isSuccessful) error("http ${r.code}") else r.body?.string().orEmpty()
                }
                val parsed = parse(body)
                main.post {
                    if (videoId == id) {
                        transcriptTrackIndex = idx
                        transcriptCues.clear()
                        transcriptCues.addAll(parsed)
                        transcriptLoading = false
                    }
                }
            } catch (e: Exception) {
                LogRecorder.w("CC", "transcript load failed: ${e.message}")
                main.post { if (videoId == id) transcriptLoading = false }
            }
        }
    }

    private fun parse(body: String): List<Cue> =
        if (body.trimStart().startsWith("<")) parseTtml(body) else parseVtt(body)

    private fun parseVtt(body: String): List<Cue> {
        val out = ArrayList<Cue>()
        for (block in body.replace("\r", "").split("\n\n")) {
            val lines = block.lines().filter { it.isNotBlank() }
            val ti = lines.indexOfFirst { it.contains("-->") }
            if (ti < 0) continue
            val parts = lines[ti].split("-->")
            val s = time(parts[0]); val e = time(parts[1].trim().substringBefore(' '))
            val text = lines.drop(ti + 1).joinToString("\n") { it.replace(Regex("<[^>]*>"), "") }.trim()
            if (text.isEmpty() || s < 0 || e <= s) continue
            // auto captions roll the same line again and again, keep each once
            if (out.isNotEmpty() && out.last().text == text) continue
            out.add(Cue(s, e, text))
        }
        return out
    }

    private fun parseTtml(body: String): List<Cue> {
        val out = ArrayList<Cue>()
        Regex("<p[^>]*begin=\"([^\"]+)\"[^>]*end=\"([^\"]+)\"[^>]*>(.*?)</p>", RegexOption.DOT_MATCHES_ALL).findAll(body).forEach {
            val s = time(it.groupValues[1]); val e = time(it.groupValues[2])
            val text = it.groupValues[3].replace(Regex("<br\\s*/?>"), "\n").replace(Regex("<[^>]*>"), "")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'").replace("&quot;", "\"").trim()
            if (text.isNotEmpty() && s >= 0 && e > s) out.add(Cue(s, e, text))
        }
        return out
    }

    // 00:01:02.500 / 01:02.500 / 62.5s
    private fun time(raw: String): Long {
        val t = raw.trim().removeSuffix("s").replace(',', '.')
        val p = t.split(':')
        return try {
            when (p.size) {
                3 -> ((p[0].toLong() * 3600 + p[1].toLong() * 60) * 1000 + (p[2].toDouble() * 1000).toLong())
                2 -> (p[0].toLong() * 60 * 1000 + (p[1].toDouble() * 1000).toLong())
                else -> (t.toDouble() * 1000).toLong()
            }
        } catch (e: Exception) { -1L }
    }
}
