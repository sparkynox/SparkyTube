package dev.sparkynox.sparkytube.lunokit.glass

import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage

/** Same colour, but see-through while Luno Glass is on (and Lite Motion is off). */
@Composable
fun glassColor(base: Color, alpha: Float = 0.38f): Color =
    if (LunoGlass.active && !dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) base.copy(alpha = alpha) else base

/** The thin light edge glass panels get. Null when glass is off or Lite Motion is on. */
@Composable
fun glassBorder(): BorderStroke? =
    if (LunoGlass.active && !dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)) else null

/** Panels on the watch page turn see-through for Luno Glass and for the live ambient glow. */
@Composable
fun panelColor(base: Color, alpha: Float = 0.38f): Color =
    if ((LunoGlass.active || dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs.enabled) && !dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) {
        base.copy(alpha = alpha)
    } else base

@Composable
fun panelBorder(): BorderStroke? =
    if ((LunoGlass.active || dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs.enabled) && !dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) {
        BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    } else {
        dev.sparkynox.sparkytube.ui.sparkyCardBorder()
    }

/** The video's own thumbnail, blown up and blurred, sitting behind the whole watch page. */
@Composable
fun GlassBackdrop(videoId: String?) {
    if (!LunoGlass.active || dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion || videoId.isNullOrBlank() || dev.sparkynox.sparkytube.lunokit.ambient.AmbientPrefs.enabled) return
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        AsyncImage(
            model = "https://i.ytimg.com/vi/$videoId/mqdefault.jpg",
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().blur(56.dp, BlurredEdgeTreatment.Unbounded),
        )
        // keeps text readable on bright thumbnails
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background.copy(alpha = 0.5f)))
    }
}

/** Blurs everything behind the window this is called from (a sheet runs in its own window). */
@Composable
fun GlassWindowBlur(radiusDp: Int = 32) {
    if (!LunoGlass.active || dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion) return
    val view = LocalView.current
    LaunchedEffect(view) {
        val root = view.rootView
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return@LaunchedEffect
        val wm = view.context.getSystemService(WindowManager::class.java) ?: return@LaunchedEffect
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        lp.blurBehindRadius = (radiusDp * view.resources.displayMetrics.density).toInt()
        runCatching { wm.updateViewLayout(root, lp) }
    }
}

/** ModalBottomSheet styled with active UI Studio palette and frosted glass when Luno Glass is on. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LunoSheet(onDismissRequest: () -> Unit, skipPartial: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val lite = dev.sparkynox.sparkytube.settings.UiPrefs.liteMotion
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = skipPartial),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = glassColor(cs.surfaceContainerLow, 0.62f),
        tonalElevation = if (lite) 0.dp else 4.dp,
        scrimColor = if (LunoGlass.active && !lite) Color.Black.copy(alpha = 0.16f) else BottomSheetDefaults.ScrimColor,
        dragHandle = { BottomSheetDefaults.DragHandle(color = cs.primary.copy(alpha = 0.45f)) },
    ) {
        GlassWindowBlur()
        content()
    }
}
