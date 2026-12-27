package dev.sparkynox.sparkytube.lunokit.lyrics

import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import dev.sparkynox.sparkytube.R
import dev.sparkynox.sparkytube.settings.UiPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Interactive V3.0 Lyrics Mode Studio dialog: live preview, Quick Vibes presets,
 * all 8 Anime/Voxel backgrounds (+ Cover Aura, AMOLED Pure, Custom Gallery Photo),
 * 6 lyric animations, 7 canvas particle effects, 6 bundled fonts, and readability sliders.
 */
@Composable
fun LyricsStudioDialog(onDismiss: () -> Unit, onChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    remember(ctx) { LyricsPrefs.ensureLoaded(ctx); true }
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var bgPack by remember { mutableStateOf("all") }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val ok = withContext(Dispatchers.IO) { LyricsPrefs.saveCustomBackground(ctx, uri) }
            if (ok) {
                onChanged()
                Toast.makeText(ctx, "Custom lyrics background applied", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(ctx, "Couldn't load image", Toast.LENGTH_SHORT).show()
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Lyrics Studio (V3.0)", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Live mini preview card
                LyricsStudioPreviewCard()

                if (UiPrefs.liteMotion) {
                    Text(
                        "Lite motion is ON — particle count and background blur are automatically lightened for smooth playback.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.primary,
                    )
                }

                // Quick Vibes Presets
                Text("Quick Vibes", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    LyricsPrefs.presets.forEach { preset ->
                        val active = LyricsPrefs.bgId == preset.bgId &&
                            LyricsPrefs.animId == preset.animId &&
                            LyricsPrefs.effectId == preset.effectId &&
                            LyricsPrefs.fontId == preset.fontId
                        FilterChip(
                            selected = active,
                            onClick = { LyricsPrefs.applyPreset(ctx, preset); onChanged() },
                            label = { Text(preset.label, maxLines = 1) },
                        )
                    }
                }

                // 1. Scenic Backgrounds
                Text("1. Background", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("all" to "All", "anime" to "Anime", "voxel" to "Voxel", "special" to "Special").forEach { (id, lbl) ->
                        FilterChip(
                            selected = bgPack == id,
                            onClick = { bgPack = id },
                            label = { Text(lbl) },
                        )
                    }
                }
                val filteredBgs = LyricsPrefs.bgOptions.filter { bgPack == "all" || it.pack == bgPack }
                filteredBgs.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { opt ->
                            val selected = LyricsPrefs.bgId == opt.id
                            BgThumbCard(
                                opt = opt,
                                selected = selected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (opt.id == "custom" && !LyricsPrefs.hasCustomBg(ctx)) {
                                        galleryPicker.launch("image/*")
                                    } else {
                                        LyricsPrefs.setBg(ctx, opt.id, applyDefaults = opt.pack != "special")
                                        onChanged()
                                    }
                                },
                            )
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                OutlinedButton(
                    onClick = { galleryPicker.launch("image/*") },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.Add, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Pick Custom Photo from Gallery")
                }

                // 2. Lyric Animations
                Text("2. Animation", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                LyricsPrefs.animOptions.forEach { opt ->
                    val selected = LyricsPrefs.animId == opt.id
                    Surface(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable {
                            LyricsPrefs.setAnim(ctx, opt.id); onChanged()
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) cs.primaryContainer.copy(alpha = 0.55f) else cs.surfaceVariant.copy(alpha = 0.4f),
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.6f),
                        ),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(opt.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(opt.desc, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                            if (selected) Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = cs.primary)
                        }
                    }
                }

                // 3. Canvas Effects
                Text("3. Live Effects", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                LyricsPrefs.effectOptions.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { opt ->
                            val selected = LyricsPrefs.effectId == opt.id
                            Surface(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable {
                                    LyricsPrefs.setEffect(ctx, opt.id); onChanged()
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) cs.primaryContainer.copy(alpha = 0.55f) else cs.surfaceVariant.copy(alpha = 0.4f),
                                border = BorderStroke(
                                    if (selected) 1.5.dp else 1.dp,
                                    if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.6f),
                                ),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(opt.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(opt.desc, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    if (selected) Icon(Icons.Filled.Check, null, Modifier.size(15.dp), tint = cs.primary)
                                }
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }

                // 4. Typography & Bundled Fonts
                Text("4. Font", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                LyricsPrefs.fontOptions.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { opt ->
                            val selected = LyricsPrefs.fontId == opt.id
                            Surface(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable {
                                    LyricsPrefs.setFont(ctx, opt.id); onChanged()
                                },
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) cs.primaryContainer.copy(alpha = 0.55f) else cs.surfaceVariant.copy(alpha = 0.4f),
                                border = BorderStroke(
                                    if (selected) 1.5.dp else 1.dp,
                                    if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.6f),
                                ),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = if (opt.id == "pixel" || opt.id == "poster") "AA LYRICS" else "Aa Lyrics",
                                            fontFamily = opt.fontFamily,
                                            fontStyle = opt.fontStyle,
                                            fontSize = (16f * opt.sizeScale).sp,
                                            maxLines = 1,
                                        )
                                        Text(opt.label, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant, maxLines = 1)
                                    }
                                    if (selected) Icon(Icons.Filled.Check, null, Modifier.size(15.dp), tint = cs.primary)
                                }
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }

                // 5. Atmosphere & Layout Tuning
                Text("5. Tuning", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                StudioSlider("BG Blur", LyricsPrefs.blurDp, 0..16, " dp") { LyricsPrefs.setBlur(ctx, it); onChanged() }
                StudioSlider("BG Dim / Scrim", LyricsPrefs.dimPercent, 0..80, "%") { LyricsPrefs.setDim(ctx, it); onChanged() }
                StudioSlider("Text Size", LyricsPrefs.fontSizeSp, 16..30, " sp") { LyricsPrefs.setFontSize(ctx, it); onChanged() }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Align", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    FilterChip(
                        selected = LyricsPrefs.align == "left",
                        onClick = { LyricsPrefs.setAlignMode(ctx, "left"); onChanged() },
                        label = { Text("Left") },
                    )
                    FilterChip(
                        selected = LyricsPrefs.align == "center",
                        onClick = { LyricsPrefs.setAlignMode(ctx, "center"); onChanged() },
                        label = { Text("Center") },
                    )
                }

                StudioToggle("Slow Ken Burns zoom", LyricsPrefs.kenBurns) { LyricsPrefs.setKenBurnsEnabled(ctx, it); onChanged() }
                StudioToggle("Beat glow pulse", LyricsPrefs.beatPulse) { LyricsPrefs.setBeatPulseEnabled(ctx, it); onChanged() }
                StudioToggle("Cover header", LyricsPrefs.showHeader) { LyricsPrefs.setShowHeaderEnabled(ctx, it); onChanged() }
                StudioToggle("Line timestamps", LyricsPrefs.showTimestamps) { LyricsPrefs.setShowTimestampsEnabled(ctx, it); onChanged() }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun LyricsStudioPreviewCard() {
    val ctx = LocalContext.current
    val bgOpt = LyricsPrefs.bgOption()
    val fontOpt = LyricsPrefs.fontOption()
    val accent = bgOpt.accent
    val dim = (LyricsPrefs.dimPercent / 100f).coerceIn(0f, 0.85f)
    val lite = UiPrefs.liteMotion
    val blurMod = if (LyricsPrefs.blurDp > 0 && !lite && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && bgOpt.id != "amoled" && bgOpt.id != "cover") {
        Modifier.blur((LyricsPrefs.blurDp * 0.6f).dp, BlurredEdgeTreatment.Rectangle)
    } else Modifier

    Box(
        Modifier.fillMaxWidth().height(138.dp).clip(RoundedCornerShape(18.dp))
            .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .background(Color(0xFF0A0A10)),
    ) {
        when (bgOpt.id) {
            "amoled" -> Box(Modifier.fillMaxSize().background(Color.Black))
            "cover" -> Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(listOf(Color(0xFF281A45), Color(0xFF5D3BA8), Color(0xFF150E24)))
                )
            )
            "custom" -> {
                val f = remember(LyricsPrefs.customBgVersion) { LyricsPrefs.customBgFile(ctx) }
                if (f.exists() && f.length() > 100L) {
                    AsyncImage(
                        model = ImageRequest.Builder(ctx).data(f)
                            .memoryCacheKey("lyrics_custom_prev_${LyricsPrefs.customBgVersion}").build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().then(blurMod),
                    )
                } else {
                    Image(painterResource(R.drawable.lyrics_bg_torii), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().then(blurMod))
                }
            }
            else -> Image(
                painterResource(bgOpt.drawableRes ?: R.drawable.lyrics_bg_torii),
                null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().then(blurMod),
            )
        }
        if (bgOpt.id != "amoled") {
            Box(Modifier.fillMaxSize().background(Color(0xFF06060C).copy(alpha = dim)))
        }
        LyricsEffectsCanvas(LyricsPrefs.effectId, accent, playing = true, modifier = Modifier.fillMaxSize())

        val centered = LyricsPrefs.align == "center"
        val sample = if (fontOpt.id == "pixel" || fontOpt.id == "poster") "PETALS DRIFTING PAST THE GATE" else "Petals drifting past the gate"
        Column(
            Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.Start,
        ) {
            Text(
                text = if (fontOpt.id == "pixel" || fontOpt.id == "poster") "SOFT BREEZE TONIGHT" else "Soft breeze tonight",
                fontFamily = fontOpt.fontFamily,
                fontStyle = fontOpt.fontStyle,
                fontSize = (12f * fontOpt.sizeScale).sp,
                color = Color.White.copy(alpha = 0.55f),
                textAlign = if (centered) TextAlign.Center else TextAlign.Start,
                maxLines = 1,
            )
            Spacer(Modifier.height(4.dp))
            Box(
                if (LyricsPrefs.animId == "pill") {
                    Modifier.clip(RoundedCornerShape(10.dp))
                        .background(Color.Black.copy(alpha = 0.45f))
                        .border(1.dp, accent.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                } else Modifier,
            ) {
                Text(
                    text = if (LyricsPrefs.animId == "typewriter") "$sample|" else sample,
                    style = TextStyle(
                        color = Color.White,
                        fontFamily = fontOpt.fontFamily,
                        fontStyle = fontOpt.fontStyle,
                        fontWeight = FontWeight.Bold,
                        fontSize = (16f * fontOpt.sizeScale).sp,
                        textAlign = if (centered) TextAlign.Center else TextAlign.Start,
                        shadow = Shadow(accent.copy(alpha = 0.72f), Offset.Zero, 14f),
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "${bgOpt.label} · ${LyricsPrefs.animOption().label} · ${LyricsPrefs.effectOption().label}",
                fontSize = 11.sp,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun BgThumbCard(
    opt: LyricsBgOption,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    Box(
        modifier
            .aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(12.dp))
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick),
    ) {
        when (opt.id) {
            "amoled" -> Box(Modifier.fillMaxSize().background(Color.Black))
            "cover" -> Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(listOf(Color(0xFF4F46E5), Color(0xFF9333EA), Color(0xFFEC4899)))
                )
            )
            "custom" -> {
                val f = remember(LyricsPrefs.customBgVersion) { LyricsPrefs.customBgFile(ctx) }
                if (f.exists() && f.length() > 100L) {
                    AsyncImage(
                        model = ImageRequest.Builder(ctx).data(f).memoryCacheKey("lyrics_custom_tile_${LyricsPrefs.customBgVersion}").build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(cs.surfaceVariant), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Add, null, tint = cs.onSurfaceVariant)
                    }
                }
            }
            else -> Image(
                painterResource(opt.drawableRes ?: R.drawable.lyrics_bg_torii),
                contentDescription = opt.label,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(0f to Color.Transparent, 0.55f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.78f))
            )
        )
        Text(
            opt.label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart).padding(horizontal = 7.dp, vertical = 5.dp),
        )
        if (selected) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(5.dp).size(18.dp)
                    .clip(RoundedCornerShape(50)).background(cs.primary),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Check, null, Modifier.size(12.dp), tint = cs.onPrimary)
            }
        }
    }
}

@Composable
private fun StudioSlider(label: String, value: Int, range: IntRange, unit: String, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("$value$unit", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onChange(it.toInt()) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}

@Composable
private fun StudioToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
