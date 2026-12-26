package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import dev.sparkynox.sparkytube.settings.UiPrefs

/** Live visual customizer for SparkyTube's theme preset, Home card layout, and bottom navigation style. */
@Composable
fun UiStudioDialog(onDismiss: () -> Unit, onChanged: () -> Unit = {}) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val curTheme = UiPrefs.uiThemeStyle
    val curCard = UiPrefs.homeCardStyle
    val curNav = UiPrefs.navBarStyle

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("UI Studio", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "Mix and match themes, feed card layouts, and navigation style live — no restart needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                )

                // Mini live preview matching current selections
                StudioPreviewCard(curCard, curNav)

                Text("Theme style", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                UiStyleIds.themeOptions.chunked(2).forEach { pair ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        pair.forEach { (id, label) ->
                            val selected = curTheme == id
                            val swatch = sparkySwatchFor(id)
                            Surface(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable {
                                        SettingsPrefs.setUiThemeStyle(ctx, id)
                                        onChanged()
                                    },
                                shape = RoundedCornerShape(16.dp),
                                color = if (selected) cs.primaryContainer.copy(alpha = 0.5f) else cs.surfaceContainerHigh,
                                border = BorderStroke(
                                    if (selected) 2.dp else 1.dp,
                                    if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.4f),
                                ),
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy((-4).dp)) {
                                        swatch.forEach { c ->
                                            Box(
                                                Modifier
                                                    .size(16.dp)
                                                    .clip(CircleShape)
                                                    .background(c)
                                                    .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                                            )
                                        }
                                    }
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (selected) {
                                        Icon(Icons.Filled.Check, null, Modifier.size(15.dp), tint = cs.primary)
                                    }
                                }
                            }
                        }
                    }
                }

                Text("Home card layout", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    UiStyleIds.cardOptions.forEach { (id, label) ->
                        FilterChip(
                            selected = curCard == id,
                            onClick = {
                                SettingsPrefs.setHomeCardStyle(ctx, id)
                                onChanged()
                            },
                            label = { Text(label) },
                        )
                    }
                }

                Text("Navigation bar", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    UiStyleIds.navOptions.forEach { (id, label) ->
                        FilterChip(
                            selected = curNav == id,
                            onClick = {
                                SettingsPrefs.setNavBarStyle(ctx, id)
                                onChanged()
                            },
                            label = { Text(label) },
                        )
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Lite motion (low-end)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Turns off extra blur, shadows & springs for smoother scrolling on 2–3 GB RAM phones",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                    androidx.compose.material3.Switch(
                        checked = UiPrefs.liteMotion,
                        onCheckedChange = {
                            SettingsPrefs.setLiteMotionEnabled(ctx, it)
                            onChanged()
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

@Composable
private fun StudioPreviewCard(cardStyle: String, navStyle: String) {
    val cs = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = cs.background,
        border = sparkyCardBorder() ?: BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.4f)),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (cardStyle) {
                UiStyleIds.CARD_COMPACT -> Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(cs.surfaceContainer)
                        .padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(74.dp).height(42.dp).clip(RoundedCornerShape(8.dp)).background(cs.primaryContainer))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.fillMaxWidth(0.9f).height(8.dp).clip(CircleShape).background(cs.onSurface.copy(alpha = 0.7f)))
                        Box(Modifier.fillMaxWidth(0.55f).height(6.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.5f)))
                    }
                }
                UiStyleIds.CARD_EDGE -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth().height(54.dp).background(cs.primaryContainer))
                    Box(Modifier.fillMaxWidth(0.75f).height(8.dp).clip(CircleShape).background(cs.onSurface.copy(alpha = 0.7f)))
                    Box(Modifier.fillMaxWidth(0.45f).height(6.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.5f)))
                }
                else -> Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(cs.surfaceContainer)
                        .padding(7.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(10.dp)).background(cs.primaryContainer))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.size(16.dp).clip(CircleShape).background(cs.secondaryContainer))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Box(Modifier.fillMaxWidth(0.8f).height(7.dp).clip(CircleShape).background(cs.onSurface.copy(alpha = 0.7f)))
                            Box(Modifier.fillMaxWidth(0.45f).height(5.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.5f)))
                        }
                    }
                }
            }
            // Mini nav bar preview
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (navStyle == UiStyleIds.NAV_FLOATING) 16.dp else 0.dp)
                    .height(22.dp)
                    .clip(RoundedCornerShape(if (navStyle == UiStyleIds.NAV_FLOATING) 50 else 6))
                    .background(cs.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.width(28.dp).height(12.dp).clip(CircleShape).background(cs.primaryContainer))
                    Spacer(Modifier.size(8.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.45f)))
                    Spacer(Modifier.size(8.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.45f)))
                    Spacer(Modifier.size(8.dp).clip(CircleShape).background(cs.onSurfaceVariant.copy(alpha = 0.45f)))
                }
            }
        }
    }
}
