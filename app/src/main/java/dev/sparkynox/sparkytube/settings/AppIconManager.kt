package dev.sparkynox.sparkytube.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import dev.sparkynox.sparkytube.R

object AppIconManager {

    private const val PREF_NAME = "sparkytube_settings"
    private const val KEY_ACTIVE_ICON = "app_icon_id"
    private const val MANIFEST_PKG = "dev.sparkynox.sparkytube"

    data class AppIconOption(
        val id: String,
        val aliasName: String,
        val label: String,
        val previewRes: Int,
    )

    val options: List<AppIconOption> = listOf(
        AppIconOption("default", "IconDefault", "Default", R.mipmap.ic_launcher),
        AppIconOption("pink_peace", "IconPinkPeace", "Pink Peace", R.drawable.icon_preview_pink_peace),
        AppIconOption("cherry_blossom", "IconCherryBlossom", "Cherry Blossom", R.drawable.icon_preview_cherry_blossom),
        AppIconOption("purple_pout", "IconPurplePout", "Purple Pout", R.drawable.icon_preview_purple_pout),
        AppIconOption("red_girl", "IconRedGirl", "Red Girl", R.drawable.icon_preview_red_girl),
        AppIconOption("sleepy_pink", "IconSleepyPink", "Sleepy Pink", R.drawable.icon_preview_sleepy_pink),
        AppIconOption("shy_purple", "IconShyPurple", "Shy Purple", R.drawable.icon_preview_shy_purple),
        AppIconOption("lavender_violet", "IconLavenderViolet", "Lavender Violet", R.drawable.icon_preview_lavender_violet),
    )

    private fun component(ctx: Context, opt: AppIconOption): ComponentName =
        ComponentName(ctx.packageName, "$MANIFEST_PKG.${opt.aliasName}")

    fun currentIconId(ctx: Context): String {
        val pm = ctx.packageManager
        for (opt in options) {
            val state = try {
                pm.getComponentEnabledSetting(component(ctx, opt))
            } catch (_: Exception) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                return opt.id
            }
        }
        val saved = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_ICON, "default")
        return if (options.any { it.id == saved }) saved ?: "default" else "default"
    }

    fun currentIconLabel(ctx: Context): String {
        val id = currentIconId(ctx)
        return options.firstOrNull { it.id == id }?.label ?: "Default"
    }

    fun applyIcon(ctx: Context, target: AppIconOption) {
        val pm = ctx.packageManager
        // Enable the new alias first so the launcher never sees zero active launcher icons.
        pm.setComponentEnabledSetting(
            component(ctx, target),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        for (opt in options) {
            if (opt.id == target.id) continue
            pm.setComponentEnabledSetting(
                component(ctx, opt),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ACTIVE_ICON, target.id)
            .apply()
    }
}

@Composable
fun AppIconPickerDialog(
    onDismiss: () -> Unit,
    onApplied: (AppIconManager.AppIconOption) -> Unit,
) {
    val ctx = LocalContext.current
    val activeId = remember { AppIconManager.currentIconId(ctx) }
    val cs = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("App icon") },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    "Pick a launcher icon. Some launchers take a couple seconds to refresh.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                AppIconManager.options.chunked(4).forEachIndexed { rowIdx, rowItems ->
                    if (rowIdx > 0) Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEach { opt ->
                            val selected = opt.id == activeId
                            IconGridCell(
                                option = opt,
                                selected = selected,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    if (!selected) {
                                        AppIconManager.applyIcon(ctx, opt)
                                        onApplied(opt)
                                    } else {
                                        onDismiss()
                                    }
                                },
                            )
                        }
                        repeat(4 - rowItems.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun IconGridCell(
    option: AppIconManager.AppIconOption,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    // Render via ContextCompat + toBitmap so adaptive-icon XML (Default) works safely on API 26+.
    val preview = remember(option.previewRes) {
        try {
            ContextCompat.getDrawable(ctx, option.previewRes)?.toBitmap(160, 160)?.asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainerHigh)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.35f),
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(11.dp)),
        ) {
            if (preview != null) {
                Image(
                    bitmap = preview,
                    contentDescription = option.label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(Modifier.fillMaxSize().background(cs.surfaceVariant))
            }
            if (selected) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(cs.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = null,
                        tint = cs.onPrimary,
                        modifier = Modifier.size(12.dp),
                    )
                }
            }
        }
        Text(
            text = option.label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            lineHeight = MaterialTheme.typography.labelSmall.fontSize * 1.15f,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}
