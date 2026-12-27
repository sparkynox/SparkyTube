package dev.sparkynox.sparkytube.lunokit.lyrics

import android.content.Context
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.Player
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import dev.sparkynox.sparkytube.R
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import dev.sparkynox.sparkytube.settings.UiPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class LyricsUiState {
    var active by mutableStateOf(false)
    var fullscreen by mutableStateOf(false)
}

private class Track(val id: String?, val title: String, val channel: String?)

@Composable
fun LyricsLayer(
    ui: LyricsUiState,
    controller: () -> Player?,
    videoId: () -> String?,
    title: () -> String,
    channel: () -> String?,
) {
    if (!ui.active) return
    val ctx = LocalContext.current
    remember(ctx) { LyricsPrefs.ensureLoaded(ctx); true }

    var enabled by remember { mutableStateOf(SettingsPrefs.isLyricsEnabled(ctx)) }
    var isPlaying by remember { mutableStateOf(true) }
    var track by remember { mutableStateOf<Track?>(null) }
    var lyrics by remember { mutableStateOf<Lyrics?>(null) }

    // what is playing now, checked twice a second, cheap
    LaunchedEffect(Unit) {
        while (true) {
            enabled = SettingsPrefs.isLyricsEnabled(ctx)
            isPlaying = controller()?.isPlaying ?: true
            val id = videoId()
            val t = title()
            val cur = track
            if (t.isNotBlank() && (cur == null || cur.id != id || cur.title != t)) track = Track(id, t, channel())
            delay(500)
        }
    }

    LaunchedEffect(track, enabled) {
        val t = track ?: return@LaunchedEffect
        lyrics = null
        if (!enabled) return@LaunchedEffect
        // duration shows up a moment after prepare()
        var dur = controller()?.duration ?: 0L
        var tries = 0
        while (dur <= 0 && tries < 10) { delay(300); dur = controller()?.duration ?: 0L; tries++ }
        lyrics = LunoLyrics.get(ctx, t.id, t.title, t.channel, dur)
    }

    val l = lyrics ?: return
    if (!enabled) return

    val pos = remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            androidx.compose.runtime.withFrameNanos { }
            pos.longValue = controller()?.currentPosition ?: 0L
        }
    }
    val active by remember(l) { derivedStateOf { l.indexAt(pos.longValue + 150) } }

    val id = track?.id
    var tint by remember { mutableStateOf(Color(0xFF4A4A4A)) }
    LaunchedEffect(id) {
        if (id != null) coverColor(ctx, "https://i.ytimg.com/vi/$id/mqdefault.jpg")?.let { tint = it }
    }
    val bgTint by animateColorAsState(tint, tween(900), label = "tint")

    val bgOpt = LyricsPrefs.bgOption()
    val fontOpt = LyricsPrefs.fontOption()
    val animId = LyricsPrefs.animId
    val fxId = LyricsPrefs.effectId
    val accent = if (bgOpt.id == "cover") lerp(bgTint, Color.White, 0.25f) else bgOpt.accent
    val lite = UiPrefs.liteMotion

    val kbTransition = rememberInfiniteTransition(label = "kb")
    val kbScale by kbTransition.animateFloat(
        initialValue = 1.02f,
        targetValue = 1.13f,
        animationSpec = infiniteRepeatable(tween(22_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "kbScale",
    )
    val kbShift by kbTransition.animateFloat(
        initialValue = -14f,
        targetValue = 14f,
        animationSpec = infiniteRepeatable(tween(18_000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "kbShift",
    )
    val pulseAlpha by kbTransition.animateFloat(
        initialValue = 0.14f,
        targetValue = 0.42f,
        animationSpec = infiniteRepeatable(tween(1_800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "pulse",
    )

    BoxWithConstraints(Modifier.fillMaxSize().clip(RoundedCornerShape(0.dp))) {
        val landscape = maxWidth > maxHeight
        val compact = !ui.fullscreen && maxHeight < 280.dp

        // 1. Background wallpaper / Cover Aura / AMOLED / Custom photo
        val bgModifier = Modifier
            .fillMaxSize()
            .then(
                if (LyricsPrefs.kenBurns && isPlaying && !lite && bgOpt.id != "amoled" && bgOpt.id != "cover") {
                    Modifier.graphicsLayer {
                        scaleX = kbScale
                        scaleY = kbScale
                        translationX = kbShift
                        translationY = -kbShift * 0.5f
                    }
                } else {
                    Modifier
                }
            )
            .then(
                if (LyricsPrefs.blurDp > 0 && !lite && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && bgOpt.id != "amoled" && bgOpt.id != "cover") {
                    Modifier.blur(LyricsPrefs.blurDp.dp, BlurredEdgeTreatment.Rectangle)
                } else {
                    Modifier
                }
            )

        when (bgOpt.id) {
            "amoled" -> Box(Modifier.fillMaxSize().background(Color.Black))
            "cover" -> {
                val aura = Brush.verticalGradient(
                    listOf(
                        lerp(Color.Black, bgTint, 0.36f),
                        lerp(Color.Black, bgTint, 0.84f),
                        lerp(Color.Black, bgTint, 0.28f),
                    )
                )
                Box(Modifier.fillMaxSize().background(aura))
            }
            "custom" -> {
                val customFile = remember(LyricsPrefs.customBgVersion) { LyricsPrefs.customBgFile(ctx) }
                if (customFile.exists() && customFile.length() > 100L) {
                    AsyncImage(
                        model = ImageRequest.Builder(ctx)
                            .data(customFile)
                            .memoryCacheKey("lyrics_custom_${LyricsPrefs.customBgVersion}")
                            .diskCacheKey("lyrics_custom_${LyricsPrefs.customBgVersion}")
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = bgModifier,
                    )
                } else {
                    Image(
                        painter = painterResource(R.drawable.lyrics_bg_torii),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = bgModifier,
                    )
                }
            }
            else -> {
                val res = bgOpt.drawableRes ?: R.drawable.lyrics_bg_torii
                Image(
                    painter = painterResource(res),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = bgModifier,
                )
            }
        }

        // 2. Beat-reactive radial glow vignette
        if (LyricsPrefs.beatPulse && bgOpt.id != "amoled") {
            val glowA = if (isPlaying && !lite) pulseAlpha else 0.18f
            Box(
                Modifier.fillMaxSize().background(
                    Brush.radialGradient(
                        0f to Color.Transparent,
                        0.45f to Color.Transparent,
                        1f to accent.copy(alpha = glowA),
                    )
                )
            )
        }

        // 3. Readability dim scrim (stronger at top & bottom edges)
        val dim = (LyricsPrefs.dimPercent / 100f).coerceIn(0f, 0.85f)
        if (dim > 0.01f && bgOpt.id != "amoled") {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to Color(0xFF06060C).copy(alpha = (dim + 0.16f).coerceAtMost(0.92f)),
                        0.45f to Color(0xFF06060C).copy(alpha = dim),
                        1f to Color(0xFF06060C).copy(alpha = (dim + 0.24f).coerceAtMost(0.94f)),
                    )
                )
            )
        }

        // 4. Live Canvas particle & lighting effects
        LyricsEffectsCanvas(
            effectId = fxId,
            accent = accent,
            playing = isPlaying,
            modifier = Modifier.fillMaxSize(),
        )

        // 5. Foreground layout (Fullscreen Landscape split or Portrait stack)
        val baseSp = if (ui.fullscreen) (LyricsPrefs.fontSizeSp + 6).toFloat()
        else if (compact) (LyricsPrefs.fontSizeSp - 3).coerceAtLeast(15).toFloat()
        else LyricsPrefs.fontSizeSp.toFloat()
        val fontSp = (baseSp * fontOpt.sizeScale).coerceIn(13f, 36f)
        val centered = LyricsPrefs.align == "center"

        if (ui.fullscreen && landscape) {
            Row(
                Modifier.fillMaxSize().padding(start = 36.dp, end = 24.dp, top = 20.dp, bottom = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (LyricsPrefs.showHeader) {
                    Column(Modifier.weight(0.36f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        AsyncImage(
                            model = id?.let { "https://i.ytimg.com/vi/$it/hqdefault.jpg" },
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            // hqdefault is 4:3 with black bars, a 16:9 crop lands exactly on the picture
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(22.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(22.dp)),
                        )
                        BasicText(
                            track?.title.orEmpty(),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            style = TextStyle(color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                        )
                        if (!track?.channel.isNullOrBlank()) {
                            BasicText(
                                track?.channel.orEmpty(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = Color.White.copy(alpha = 0.72f), fontSize = 13.sp),
                            )
                        }
                    }
                    Spacer(Modifier.width(32.dp))
                }
                LyricList(
                    l, active, pos, fontSp, 0.34f, animId, accent, fontOpt, centered, LyricsPrefs.showTimestamps, lite,
                    Modifier.weight(if (LyricsPrefs.showHeader) 0.64f else 1f).fillMaxHeight(),
                )
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                if (LyricsPrefs.showHeader && !compact) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AsyncImage(
                            model = id?.let { "https://i.ytimg.com/vi/$it/mqdefault.jpg" },
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(12.dp)),
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            BasicText(
                                track?.title.orEmpty(),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                            )
                            if (!track?.channel.isNullOrBlank()) {
                                BasicText(
                                    track?.channel.orEmpty(),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp),
                                )
                            }
                        }
                        Box(
                            Modifier.clip(RoundedCornerShape(50))
                                .background(Color.Black.copy(alpha = 0.35f))
                                .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(50))
                                .padding(horizontal = 9.dp, vertical = 3.dp),
                        ) {
                            BasicText(
                                if (l.synced) "Synced" else "Lyrics",
                                style = TextStyle(color = accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                            )
                        }
                    }
                }
                LyricList(
                    l = l,
                    active = active,
                    pos = pos,
                    fontSp = fontSp,
                    anchor = if (ui.fullscreen) 0.36f else 0.34f,
                    animId = animId,
                    accent = accent,
                    fontOpt = fontOpt,
                    centered = centered,
                    showTs = LyricsPrefs.showTimestamps,
                    lite = lite,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (compact) 16.dp else 22.dp),
                )
            }
        }

        if (!l.synced) {
            BasicText(
                "unsynced lyrics",
                Modifier.align(Alignment.BottomEnd).padding(10.dp),
                style = TextStyle(color = Color.White.copy(alpha = 0.42f), fontSize = 10.sp),
            )
        }
    }
}

@Composable
private fun LyricList(
    l: Lyrics,
    active: Int,
    pos: LongState,
    fontSp: Float,
    anchor: Float,
    animId: String,
    accent: Color,
    fontOpt: LyricsFontOption,
    centered: Boolean,
    showTs: Boolean,
    lite: Boolean,
    modifier: Modifier,
) {
    val state = rememberLazyListState()
    BoxWithConstraints(modifier) {
        val h = maxHeight
        LaunchedEffect(active, h) { state.animateScrollToItem(active.coerceAtLeast(0)) }
        LazyColumn(
            state = state,
            userScrollEnabled = false,
            contentPadding = PaddingValues(top = h * anchor, bottom = h * (1f - anchor)),
            modifier = Modifier.fillMaxSize().edgeFade(),
        ) {
            itemsIndexed(l.lines) { i, line ->
                LyricRow(
                    line = line,
                    dist = i - active,
                    pos = pos,
                    fontSp = fontSp,
                    synced = l.synced,
                    animId = animId,
                    accent = accent,
                    fontOpt = fontOpt,
                    centered = centered,
                    showTs = showTs,
                    lite = lite,
                )
            }
        }
    }
}

@Composable
private fun LyricRow(
    line: LyricLine,
    dist: Int,
    pos: LongState,
    fontSp: Float,
    synced: Boolean,
    animId: String,
    accent: Color,
    fontOpt: LyricsFontOption,
    centered: Boolean,
    showTs: Boolean,
    lite: Boolean,
) {
    val isActive = dist == 0
    val d = abs(dist)
    val targetAlpha = if (isActive) 1f else if (animId == "deck") (0.46f - 0.14f * d).coerceAtLeast(0.14f) else (0.56f - 0.14f * d).coerceAtLeast(0.16f)
    val targetScale = if (isActive) (if (animId == "deck") 1.05f else 1.02f) else if (animId == "deck") 0.89f else 0.92f
    val targetRotX = if (!isActive && animId == "deck") (if (dist < 0) 20f else -18f) else 0f
    val targetBlur = if (isActive || lite) 0f else if (animId == "cinema") minOf(d, 4) * 1.4f else minOf(d, 3) * 0.8f

    val shown by animateFloatAsState(targetAlpha, tween(420), label = "alpha")
    val scale by animateFloatAsState(targetScale, tween(440), label = "scale")
    val rotX by animateFloatAsState(targetRotX, tween(460), label = "rotX")
    val blurDp by animateDpAsState(targetBlur.dp, tween(420), label = "blur")

    val fx = if (blurDp > 0.15.dp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(blurDp, BlurredEdgeTreatment.Unbounded)
    } else {
        Modifier
    }

    val containerMod = if (isActive && animId == "pill") {
        Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0C0C14).copy(alpha = 0.50f))
            .border(1.dp, Color.White.copy(alpha = 0.24f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    } else {
        Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
    }

    val displayText = if (fontOpt.id == "pixel" || fontOpt.id == "poster") line.text.uppercase() else line.text
    val tsPrefix = if (showTs && synced) "${formatTs(line.timeMs)}  " else ""
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start
    val rowAlign = if (centered) Alignment.Center else Alignment.CenterStart

    Box(
        Modifier.fillMaxWidth()
            .padding(vertical = (fontSp * 0.34f).dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                rotationX = rotX
                cameraDistance = 12f * density
                transformOrigin = if (centered) TransformOrigin(0.5f, 0.5f) else TransformOrigin(0f, 0.5f)
                alpha = shown
            }
            .then(fx),
        contentAlignment = rowAlign,
    ) {
        Row(
            modifier = containerMod.then(if (centered && animId != "pill") Modifier.fillMaxWidth() else Modifier),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (centered) Arrangement.Center else Arrangement.Start,
        ) {
            if (isActive && animId == "pill") {
                Box(
                    Modifier.width(3.5.dp).height((fontSp * 1.4f).dp)
                        .clip(RoundedCornerShape(50))
                        .background(accent),
                )
                Spacer(Modifier.width(10.dp))
            }
            if (isActive && synced) {
                ActiveAnimatedText(
                    line = line,
                    displayText = displayText,
                    tsPrefix = tsPrefix,
                    pos = pos,
                    fontSp = fontSp,
                    animId = animId,
                    accent = accent,
                    fontOpt = fontOpt,
                    centered = centered,
                    lite = lite,
                )
            } else {
                BasicText(
                    tsPrefix + displayText,
                    modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                    style = TextStyle(
                        color = Color.White,
                        fontSize = fontSp.sp,
                        fontFamily = fontOpt.fontFamily,
                        fontStyle = fontOpt.fontStyle,
                        fontWeight = FontWeight.Bold,
                        lineHeight = (fontSp * 1.36f).sp,
                        textAlign = textAlign,
                        shadow = Shadow(Color.Black.copy(alpha = 0.65f), Offset(0f, 2f), 10f),
                    ),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActiveAnimatedText(
    line: LyricLine,
    displayText: String,
    tsPrefix: String,
    pos: LongState,
    fontSp: Float,
    animId: String,
    accent: Color,
    fontOpt: LyricsFontOption,
    centered: Boolean,
    lite: Boolean,
) {
    val span = (line.endMs - line.timeMs).coerceAtLeast(300L)
    val steps = if (lite) 24 else 72
    val step by remember(line, lite) {
        derivedStateOf { (((pos.longValue - line.timeMs).toFloat() / span).coerceIn(0f, 1f) * steps).toInt() }
    }
    val progress = step / steps.toFloat()
    val textAlign = if (centered) TextAlign.Center else TextAlign.Start
    val baseFamily: FontFamily = fontOpt.fontFamily

    when (animId) {
        "neon" -> {
            val lead = (progress * 1.06f).coerceIn(0.002f, 0.996f)
            val trail = (lead + 0.08f).coerceIn(lead + 0.002f, 1f)
            val brush = Brush.horizontalGradient(
                0f to Color.White,
                lead to accent,
                trail to Color.White.copy(alpha = 0.34f),
                1f to Color.White.copy(alpha = 0.34f),
            )
            BasicText(
                tsPrefix + displayText,
                modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                style = TextStyle(
                    brush = brush,
                    fontSize = fontSp.sp,
                    fontFamily = baseFamily,
                    fontStyle = fontOpt.fontStyle,
                    fontWeight = FontWeight.Bold,
                    lineHeight = (fontSp * 1.36f).sp,
                    textAlign = textAlign,
                    shadow = Shadow(accent.copy(alpha = 0.65f), Offset.Zero, 18f),
                ),
            )
        }
        "typewriter" -> {
            val shownCount = (progress * displayText.length).toInt().coerceIn(1, displayText.length.coerceAtLeast(1))
            val shown = displayText.take(shownCount)
            val rest = displayText.drop(shownCount)
            val caretOn = ((pos.longValue / 360L) % 2L) == 0L
            val annotated = buildAnnotatedString {
                if (tsPrefix.isNotEmpty()) {
                    withStyle(SpanStyle(color = Color.White.copy(alpha = 0.6f), fontSize = (fontSp * 0.56f).sp)) {
                        append(tsPrefix)
                    }
                }
                withStyle(
                    SpanStyle(
                        color = Color.White,
                        shadow = Shadow(accent.copy(alpha = 0.72f), Offset.Zero, 18f),
                    )
                ) { append(shown) }
                withStyle(
                    SpanStyle(
                        color = if (caretOn) accent else accent.copy(alpha = 0.15f),
                        shadow = Shadow(accent.copy(alpha = if (caretOn) 0.9f else 0f), Offset.Zero, 14f),
                    )
                ) { append("|") }
                withStyle(SpanStyle(color = Color.White.copy(alpha = 0.18f))) { append(rest) }
            }
            BasicText(
                annotated,
                modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                style = TextStyle(
                    fontSize = fontSp.sp,
                    fontFamily = baseFamily,
                    fontStyle = fontOpt.fontStyle,
                    fontWeight = FontWeight.Bold,
                    lineHeight = (fontSp * 1.36f).sp,
                    textAlign = textAlign,
                ),
            )
        }
        "wave", "cinema" -> {
            val words = remember(displayText) { displayText.split(' ').filter { it.isNotEmpty() } }
            val totalChars = remember(displayText) { displayText.length.coerceAtLeast(1) }
            val isWave = animId == "wave"
            FlowRow(
                modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                horizontalArrangement = if (centered) Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally) else Arrangement.spacedBy(6.dp, Alignment.Start),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (tsPrefix.isNotEmpty()) {
                    BasicText(
                        tsPrefix.trim(),
                        style = TextStyle(color = Color.White.copy(alpha = 0.6f), fontSize = (fontSp * 0.56f).sp, fontFamily = FontFamily.Monospace),
                    )
                }
                var cursor = 0
                words.forEachIndexed { wi, word ->
                    val wordTiming = line.words?.getOrNull(wi)
                    val t = if (wordTiming != null) {
                        val wd = (wordTiming.endMs - wordTiming.startMs).coerceAtLeast(120L)
                        ((pos.longValue - wordTiming.startMs).toFloat() / wd).coerceIn(0f, 1f)
                    } else {
                        val st = cursor.toFloat() / totalChars
                        val en = ((cursor + word.length + 1).toFloat() / totalChars).coerceAtLeast(st + 0.08f)
                        ((progress - st) / (en - st).coerceAtLeast(0.08f)).coerceIn(0f, 1f)
                    }
                    cursor += word.length + 1
                    val lift = if (isWave && t > 0.05f && !lite) -sin(t * PI).toFloat() * 10f else if (!isWave) (1f - t) * 14f else 0f
                    val popScale = if (isWave && t > 0.05f) 1f + 0.07f * sin(t * PI).toFloat() else 1f
                    val wordBlur = if (!isWave && !lite && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ((1f - t) * 5f).dp else 0.dp
                    val wordColor = if (isWave) {
                        if (t > 0.65f) Color.White else if (t > 0.06f) accent else Color.White.copy(alpha = 0.48f)
                    } else {
                        Color.White.copy(alpha = 0.28f + 0.72f * t)
                    }
                    val wordMod = Modifier
                        .graphicsLayer {
                            translationY = lift
                            scaleX = popScale
                            scaleY = popScale
                        }
                        .then(
                            if (wordBlur > 0.2.dp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                Modifier.blur(wordBlur, BlurredEdgeTreatment.Unbounded)
                            } else Modifier
                        )
                    BasicText(
                        word,
                        modifier = wordMod,
                        style = TextStyle(
                            color = wordColor,
                            fontSize = fontSp.sp,
                            fontFamily = baseFamily,
                            fontStyle = fontOpt.fontStyle,
                            fontWeight = FontWeight.Bold,
                            lineHeight = (fontSp * 1.32f).sp,
                            shadow = Shadow(
                                if (t > 0.08f) accent.copy(alpha = 0.65f * t) else Color.Black.copy(alpha = 0.55f),
                                Offset.Zero,
                                if (t > 0.08f) 20f else 8f,
                            ),
                        ),
                    )
                }
            }
        }
        else -> {
            // Default sweep for "pill" & "deck": crisp character-level glow sweep (supports word timing!)
            fun styleFor(t: Float) = SpanStyle(
                color = if (t > 0.15f) Color.White else Color.White.copy(alpha = 0.48f + 0.45f * t),
                shadow = Shadow(
                    if (t > 0.15f) accent.copy(alpha = 0.6f * t) else Color.Black.copy(alpha = 0.55f),
                    Offset.Zero,
                    if (t > 0.15f) 22f else 8f,
                ),
            )
            val words = line.words
            val text = if (words != null) {
                val tick by remember(line) { derivedStateOf { (pos.longValue / 50).toInt() } }
                val now = tick * 50L
                buildAnnotatedString {
                    if (tsPrefix.isNotEmpty()) {
                        withStyle(SpanStyle(color = Color.White.copy(alpha = 0.6f), fontSize = (fontSp * 0.56f).sp)) { append(tsPrefix) }
                    }
                    var last = 0f
                    words.forEachIndexed { wi, w ->
                        val wTxt = if (fontOpt.id == "pixel" || fontOpt.id == "poster") w.text.uppercase() else w.text
                        val len = wTxt.length.coerceAtLeast(1)
                        val dur = (w.endMs - w.startMs).coerceAtLeast(1)
                        wTxt.forEachIndexed { ci, ch ->
                            val cs = w.startMs + dur * ci / len
                            val cd = (dur / len).coerceAtLeast(90)
                            last = ((now - cs).toFloat() / cd).coerceIn(0f, 1f)
                            withStyle(styleFor(last)) { append(ch) }
                        }
                        if (wi < words.lastIndex) withStyle(styleFor(last)) { append(' ') }
                    }
                }
            } else {
                val n = displayText.length.coerceAtLeast(1)
                val soft = 3f
                buildAnnotatedString {
                    if (tsPrefix.isNotEmpty()) {
                        withStyle(SpanStyle(color = Color.White.copy(alpha = 0.6f), fontSize = (fontSp * 0.56f).sp)) { append(tsPrefix) }
                    }
                    displayText.forEachIndexed { i, ch ->
                        withStyle(styleFor(((progress * (n + soft) - i) / soft).coerceIn(0f, 1f))) { append(ch) }
                    }
                }
            }
            BasicText(
                text,
                modifier = if (centered) Modifier.fillMaxWidth() else Modifier,
                style = TextStyle(
                    fontSize = fontSp.sp,
                    fontFamily = baseFamily,
                    fontStyle = fontOpt.fontStyle,
                    fontWeight = FontWeight.Bold,
                    lineHeight = (fontSp * 1.36f).sp,
                    textAlign = textAlign,
                ),
            )
        }
    }
}

private fun formatTs(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val m = sec / 60L
    val s = sec % 60L
    return "$m:${s.toString().padStart(2, '0')}"
}

private fun Modifier.edgeFade(): Modifier = this
    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
    .drawWithContent {
        drawContent()
        drawRect(
            Brush.verticalGradient(0f to Color.Transparent, 0.14f to Color.Black, 0.8f to Color.Black, 1f to Color.Transparent),
            blendMode = BlendMode.DstIn,
        )
    }

internal suspend fun coverColor(ctx: Context, url: String): Color? = withContext(Dispatchers.Default) {
    try {
        val res = ctx.imageLoader.execute(ImageRequest.Builder(ctx).data(url).allowHardware(false).build())
        val d = (res as? SuccessResult)?.drawable ?: return@withContext null
        val bmp = d.toBitmap(24, 14)
        val hsv = FloatArray(3)
        var r = 0f; var g = 0f; var b = 0f; var w = 0f
        for (x in 0 until bmp.width) for (y in 0 until bmp.height) {
            val px = bmp.getPixel(x, y)
            android.graphics.Color.colorToHSV(px, hsv)
            // black bars and grey pixels shouldn't drag the color down
            val wt = hsv[1] * hsv[2] + 0.02f
            r += android.graphics.Color.red(px) * wt
            g += android.graphics.Color.green(px) * wt
            b += android.graphics.Color.blue(px) * wt
            w += wt
        }
        if (w == 0f) return@withContext null
        android.graphics.Color.colorToHSV(
            android.graphics.Color.rgb((r / w).toInt(), (g / w).toInt(), (b / w).toInt()), hsv
        )
        hsv[1] = hsv[1].coerceIn(0.25f, 0.85f)
        hsv[2] = hsv[2].coerceIn(0.45f, 0.85f)
        Color(android.graphics.Color.HSVToColor(hsv))
    } catch (e: Exception) {
        null
    }
}
