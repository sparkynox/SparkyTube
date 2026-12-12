package dev.sparkynox.sparkytube.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.auth.AccountStore
import dev.sparkynox.sparkytube.lunokit.glass.LunoSheet
import dev.sparkynox.sparkytube.lunokit.stats.StatsStore

private fun bioPrefs(c: Context) = c.getSharedPreferences("sparkytube_profile", Context.MODE_PRIVATE)

private fun hm(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

// profile of the active account: real YouTube photo and name, a bio that only lives on this phone, watch stats
@Composable
fun ProfileSheet(a: AccountStore.Account, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var bio by remember(a.id) { mutableStateOf(bioPrefs(ctx).getString("bio_${a.id}", "") ?: "") }
    var editing by remember { mutableStateOf(false) }
    val stats = remember { StatsStore.snapshot(ctx) }

    LunoSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 20.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Avatar(a.photo, a.name.ifBlank { "?" }, 88)
            Text(
                a.name.ifBlank { "YouTube account" }, Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
            )
            if (a.handle.isNotBlank()) Text(a.handle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Text(
                bio.ifBlank { "No bio yet" }, Modifier.padding(top = 12.dp), textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium,
                color = if (bio.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            TextButton(onClick = { editing = true }) { Text(if (bio.isBlank()) "Add bio" else "Edit bio") }

            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                Stat(hm(stats.totalMs), "Watched")
                Stat(hm(stats.musicMs), "Music")
                Stat(stats.videos.toString(), "Videos")
            }
        }
    }

    if (editing) {
        var text by remember { mutableStateOf(bio) }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("Your bio") },
            text = {
                OutlinedTextField(
                    value = text, onValueChange = { if (it.length <= 160) text = it },
                    modifier = Modifier.fillMaxWidth(), minLines = 2,
                    supportingText = { Text("Saved on this phone only") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    bio = text.trim()
                    bioPrefs(ctx).edit().putString("bio_${a.id}", bio).apply()
                    editing = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Stat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
