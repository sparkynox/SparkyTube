package dev.sparkynox.sparkytube.lunoserver

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.sparkynox.sparkytube.R
import dev.sparkynox.sparkytube.extractor.LazyLuno
import dev.sparkynox.sparkytube.ui.SparkyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// The "how should videos load" menu. A normal Compose view on top of the activity, not a WebView popup, so
// "Block all pop-ups" has no say in it.
object ExtractorChooser {

    private var shownThisLaunch = false
    private var open: android.view.View? = null

    fun maybeShow(a: ComponentActivity, force: Boolean = false) {
        LunoServer.load(a)
        if (open != null) return
        if (!force) {
            if (shownThisLaunch) return
            shownThisLaunch = true
            if (LunoServer.remembered(a)) return
        }
        val root = a.findViewById<ViewGroup>(android.R.id.content) ?: return
        lateinit var v: ComposeView
        v = ComposeView(a).apply {
            elevation = 400f
            isClickable = true
            setContent {
                SparkyTheme {
                    Chooser(startOnServer = LunoServer.choseServer(a)) { server, remember ->
                        LunoServer.save(a, server, remember)
                        (v.parent as? ViewGroup)?.removeView(v)
                        open = null
                    }
                }
            }
        }
        root.addView(v, FrameLayout.LayoutParams(-1, -1))
        open = v
    }
}

private val Green = Color(0xFF5ADC82)
private val Red = Color(0xFFFF6B6B)

private fun ownRamMb(c: Context): Int = try {
    val am = c.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    am.getProcessMemoryInfo(intArrayOf(Process.myPid()))[0].totalPss / 1024
} catch (e: Exception) { 0 }

@Composable
private fun Chooser(startOnServer: Boolean, onDone: (server: Boolean, remember: Boolean) -> Unit) {
    val ctx = LocalContext.current
    var status by remember { mutableStateOf<LunoServer.Status?>(null) }
    var checked by remember { mutableStateOf(false) }
    var server by remember { mutableStateOf(startOnServer) }
    var keep by remember { mutableStateOf(false) }
    var ram by remember { mutableStateOf(ownRamMb(ctx)) }

    LaunchedEffect(Unit) {
        while (true) {
            status = withContext(Dispatchers.IO) { LunoServer.status() }
            checked = true
            ram = ownRamMb(ctx)
            delay(5000)
        }
    }
    val serverUsable = status != null && !(status!!.full)
    // a server that is gone can't stay selected
    val serverPicked = server && serverUsable

    BackHandler { onDone(serverPicked, false) }

    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Surface(
            Modifier.padding(14.dp).fillMaxWidth(),
            shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                Text("How should videos load?", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Pick one. You can change it later in Settings.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp, bottom = 12.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    // Luno Server
                    OptionCard(
                        Modifier.weight(1f), selected = serverPicked, enabled = serverUsable, icon = R.drawable.luno_server_icon,
                        title = "Luno Server", tag = "Runs on Sparky's phone",
                        rows = listOf(
                            Triple("Status", when { !checked -> "Checking" ; status == null -> "\u25CF Offline"; status!!.full -> "\u25CF Full"; else -> "\u25CF Online" },
                                if (status != null && !status!!.full) Green else if (checked) Red else MaterialTheme.colorScheme.onSurfaceVariant),
                            Triple("RAM", status?.let { "${gb(it.ramUsedMb)}/${gb(it.ramTotalMb)}" } ?: "-", MaterialTheme.colorScheme.onSurface),
                            Triple("Connected", status?.let { "${it.connected}/${it.max}" } ?: "-", MaterialTheme.colorScheme.onSurface),
                            Triple("Speed", status?.speed ?: "-", if (status != null) Green else MaterialTheme.colorScheme.onSurface),
                        ),
                        notes = listOf("Finds the stream on the server and sends it to you. Works for videos LazyLuno can't open.", "Runs: remote, your phone stays light."),
                        noteColor = null,
                    ) { server = true }

                    // LazyLuno
                    OptionCard(
                        Modifier.weight(1f), selected = !serverPicked, enabled = true, icon = R.drawable.lazyluno_icon,
                        title = "LazyLuno Extractor", tag = "Runs inside your phone",
                        rows = listOf(
                            Triple("Status", if (LazyLuno.available()) "\u25CF Working" else "\u25CF Not loaded", if (LazyLuno.available()) Green else Red),
                            Triple("RAM", "~$ram MB", MaterialTheme.colorScheme.onSurface),
                            Triple("Speed", "FAST", Green),
                        ),
                        notes = listOf("Normal videos only.", "Disadvantage: 18+ videos DON'T work.", "Runs: on-device, nothing leaves your phone."),
                        noteColor = null, redLine = 1,
                    ) { server = false }
                }

                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable { keep = !keep }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keep, onCheckedChange = { keep = it })
                        Text("Remember my choice", style = MaterialTheme.typography.bodyMedium)
                    }
                    Button(onClick = { onDone(serverPicked, keep) }) { Text("OK") }
                }
            }
        }
    }
}

private fun gb(mb: Int): String = if (mb >= 1024) String.format("%.1fG", mb / 1024f) else "${mb}M"

@Composable
private fun OptionCard(
    modifier: Modifier, selected: Boolean, enabled: Boolean, icon: Int, title: String, tag: String,
    rows: List<Triple<String, String, Color>>, notes: List<String>, noteColor: Color?, redLine: Int = -1, onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier.clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .border(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)
            .alpha(if (enabled) 1f else 0.6f)
            .clickable(enabled = enabled) { onClick() }
            .padding(12.dp),
    ) {
        Image(painterResource(icon), null, Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Crop)
        Text(title, Modifier.padding(top = 8.dp), fontSize = 15.sp, fontWeight = FontWeight.Bold, lineHeight = 18.sp)
        Text(tag, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 14.sp)
        Spacer(Modifier.height(8.dp))
        rows.forEach { (k, v, c) ->
            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(k, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(v, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = c)
            }
        }
        Spacer(Modifier.height(8.dp))
        notes.forEachIndexed { i, n ->
            Text(
                n, Modifier.padding(top = 3.dp), fontSize = 11.sp, lineHeight = 14.sp,
                color = if (i == redLine) Red else MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = if (i == redLine) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}
