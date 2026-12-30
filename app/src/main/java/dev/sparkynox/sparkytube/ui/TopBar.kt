package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import dev.sparkynox.sparkytube.R

class OverflowItem(val label: String, val icon: Int, val run: () -> Unit, val active: Boolean = false)

// painterResource only takes vectors and bitmaps; some of the menu icons are framework selectors and crashed it.
// an ImageView takes whatever drawable it is
@Composable
internal fun ResIcon(res: Int, tint: androidx.compose.ui.graphics.Color, size: androidx.compose.ui.unit.Dp = 24.dp) {
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { c -> android.widget.ImageView(c).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER } },
        update = { v ->
            v.setImageResource(res)
            v.imageTintList = android.content.res.ColorStateList.valueOf(tint.toArgb())
        },
        modifier = Modifier.size(size),
    )
}

@Composable
fun TopBar(
    showAudio: Boolean,
    showQuality: Boolean,
    onAudio: () -> Unit,
    onQuality: () -> Unit,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
    onOverflow: () -> Unit,
    showAvatar: Boolean = false,
    avatarUrl: String? = null,
    avatarName: String = "",
    onAvatar: () -> Unit = {},
) {
    val cs = MaterialTheme.colorScheme
    val border = sparkyCardBorder()
    val tint = cs.onSurface
    Row(
        Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.foundation.layout.Box(
                Modifier.size(9.dp).clip(androidx.compose.foundation.shape.CircleShape)
                    .border(2.dp, cs.primary, androidx.compose.foundation.shape.CircleShape),
            )
            Text(
                text = androidx.compose.ui.text.buildAnnotatedString {
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = cs.primary, fontWeight = FontWeight.ExtraBold))
                    append("Sparky")
                    pop()
                    pushStyle(androidx.compose.ui.text.SpanStyle(color = cs.onSurface, fontWeight = FontWeight.SemiBold))
                    append("Tube")
                    pop()
                },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (showAudio) IconButton(onClick = onAudio, modifier = Modifier.size(40.dp)) { ResIcon(R.drawable.ic_audio_track, tint) }
        if (showQuality) IconButton(onClick = onQuality, modifier = Modifier.size(40.dp)) {
            androidx.compose.foundation.layout.Box(
                Modifier.size(26.dp).border(1.5.dp, cs.primary, RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center,
            ) { Text("HD", fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = cs.primary) }
        }
        val tile = cs.surfaceContainerHigh
        val btn = Modifier.size(40.dp)
        val iconRing = if (border != null) Modifier.border(border, RoundedCornerShape(11.dp)) else Modifier
        IconButton(onClick = onSearch, modifier = btn) {
            androidx.compose.foundation.layout.Box(iconRing) {
                ShapedIconBox(34.dp, tile) { Icon(Icons.Filled.Search, "Search", Modifier.size(18.dp)) }
            }
        }
        IconButton(onClick = onSettings, modifier = btn) {
            androidx.compose.foundation.layout.Box(iconRing) {
                ShapedIconBox(34.dp, tile) { Icon(Icons.Filled.Settings, "Settings", Modifier.size(18.dp)) }
            }
        }
        IconButton(onClick = onOverflow, modifier = btn) {
            androidx.compose.foundation.layout.Box(iconRing) {
                ShapedIconBox(34.dp, tile) { Icon(Icons.Filled.MoreVert, "More options", Modifier.size(18.dp)) }
            }
        }
        // signed in: the account avatar sits here with a crisp accent ring, tap = accounts sheet
        if (showAvatar) Avatar(
            avatarUrl, avatarName.ifBlank { "?" }, 32,
            Modifier.padding(start = 4.dp, end = 2.dp)
                .border(1.5.dp, cs.primary.copy(alpha = 0.7f), androidx.compose.foundation.shape.CircleShape)
                .padding(1.5.dp)
                .clickable(onClick = onAvatar),
        )
    }
}

// the quick-access grid that opens from the top bar's ⋮
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverflowSheet(items: List<OverflowItem>, onDismiss: () -> Unit) {
    LunoSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                "Quick actions",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
            )
            LazyVerticalGrid(
                columns = GridCells.Fixed(4),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(items) { sc ->
                    Column(
                        Modifier.clip(RoundedCornerShape(16.dp)).clickable { onDismiss(); sc.run() }.padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val boxColor = if (sc.active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer
                        val iconColor = if (sc.active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer
                        ShapedIconBox(52.dp, boxColor) {
                            ResIcon(sc.icon, iconColor, 26.dp)
                        }
                        Text(
                            sc.label, Modifier.padding(top = 8.dp, start = 2.dp, end = 2.dp),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (sc.active) FontWeight.Bold else FontWeight.Normal,
                            color = if (sc.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
