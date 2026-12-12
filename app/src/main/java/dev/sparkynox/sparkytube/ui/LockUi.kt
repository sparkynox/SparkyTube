package dev.sparkynox.sparkytube.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import dev.sparkynox.sparkytube.privacy.Privacy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------- entering a code: password, PIN or pattern

@Composable
fun PatternPad(onDone: (String) -> Unit, modifier: Modifier = Modifier.size(260.dp)) {
    val nodes = remember { mutableStateListOf<Int>() }
    var finger by remember { mutableStateOf<Offset?>(null) }
    val done = rememberUpdatedState(onDone)
    val on = MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(
        modifier.pointerInput(Unit) {
            val cell = size.width / 3f
            fun center(i: Int) = Offset((i % 3 + 0.5f) * cell, (i / 3 + 0.5f) * cell)
            fun hit(p: Offset): Int { for (i in 0..8) if ((center(i) - p).getDistance() < cell * 0.3f) return i; return -1 }
            detectDragGestures(
                onDragStart = { o -> nodes.clear(); finger = o; hit(o).let { if (it >= 0) nodes.add(it) } },
                onDrag = { change, _ ->
                    finger = change.position
                    val h = hit(change.position)
                    if (h >= 0 && h !in nodes) nodes.add(h)
                },
                onDragEnd = { val s = nodes.joinToString(""); nodes.clear(); finger = null; done.value(s) },
                onDragCancel = { nodes.clear(); finger = null },
            )
        }
    ) {
        val cell = size.width / 3f
        fun center(i: Int) = Offset((i % 3 + 0.5f) * cell, (i / 3 + 0.5f) * cell)
        for (k in 0 until nodes.size - 1) drawLine(on, center(nodes[k]), center(nodes[k + 1]), 6.dp.toPx(), StrokeCap.Round)
        if (nodes.isNotEmpty()) finger?.let { drawLine(on, center(nodes.last()), it, 6.dp.toPx(), StrokeCap.Round) }
        for (i in 0..8) {
            val sel = i in nodes
            drawCircle(if (sel) on else off, if (sel) 12.dp.toPx() else 8.dp.toPx(), center(i))
            if (sel) drawCircle(on, 26.dp.toPx(), center(i), style = Stroke(2.dp.toPx()))
        }
    }
}

@Composable
fun SecretEntry(mode: Privacy.Mode, label: String, enabled: Boolean = true, onSubmit: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var hint by remember { mutableStateOf<String?>(null) }
    fun submit() {
        val t = text
        if (t.length < 4) { hint = if (mode == Privacy.Mode.PIN) "At least 4 digits" else "At least 4 characters"; return }
        text = ""; hint = null
        onSubmit(t)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))
        if (mode == Privacy.Mode.PATTERN) {
            PatternPad(onDone = { s ->
                if (!enabled) return@PatternPad
                if (s.length < 4) hint = "Connect at least 4 dots" else { hint = null; onSubmit(s) }
            })
        } else {
            OutlinedTextField(
                value = text,
                onValueChange = { v -> text = if (mode == Privacy.Mode.PIN) v.filter { it.isDigit() }.take(16) else v.take(64) },
                enabled = enabled,
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (mode == Privacy.Mode.PIN) KeyboardType.NumberPassword else KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
            Button(onClick = { submit() }, enabled = enabled, modifier = Modifier.padding(top = 12.dp)) { Text("Continue") }
        }
        hint?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
    }
}

// ---------- the screen over the app

@Composable
fun LockHost(onUnlocked: () -> Unit, onPanic: () -> Unit) {
    var panic by remember { mutableStateOf(false) }
    if (panic) PanicProgress() else LockScreen(onUnlocked = onUnlocked, onPanic = { panic = true; onPanic() })
}

@Composable
private fun LockScreen(onUnlocked: () -> Unit, onPanic: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mode = remember { Privacy.mode(ctx) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var left by remember { mutableLongStateOf(Privacy.lockedForMs(ctx)) }
    LaunchedEffect(left > 0) {
        while (left > 0) { delay(1000); left = Privacy.lockedForMs(ctx) }
    }
    BackHandler { (ctx as? android.app.Activity)?.moveTaskToBack(true) }

    Surface(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.Lock, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Text("SparkyTube", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 12.dp))
            SecretEntry(mode, "Enter your code", enabled = !busy && left <= 0) { secret ->
                busy = true
                scope.launch {
                    val r = withContext(Dispatchers.Default) { Privacy.check(ctx, secret) }
                    busy = false
                    when (r) {
                        Privacy.Result.OK -> onUnlocked()
                        Privacy.Result.PANIC -> onPanic()
                        Privacy.Result.WRONG -> { msg = "Wrong code"; left = Privacy.lockedForMs(ctx) }
                        Privacy.Result.LOCKED -> left = Privacy.lockedForMs(ctx)
                    }
                }
            }
            if (left > 0) Text("Too many tries. Try again in ${(left + 999) / 1000}s", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp))
            else msg?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp)) }
        }
    }
}

// looks like a normal check, nothing here says what is really going on
@Composable
private fun PanicProgress() {
    val ctx = LocalContext.current
    var pct by remember { mutableFloatStateOf(0f) }
    BackHandler { }
    LaunchedEffect(Unit) {
        val rnd = java.util.Random()
        while (pct < 100f) {
            delay(60L + rnd.nextInt(120))
            pct = minOf(100f, pct + 0.6f + rnd.nextFloat() * 2.2f)
        }
        delay(500)
        (ctx as? android.app.Activity)?.let { Privacy.finishPanic(it) }
    }
    val stage = when {
        pct >= 100f -> "Done"
        pct < 25f -> "Checking..."
        pct < 55f -> "Verifying..."
        pct < 85f -> "Finalizing..."
        else -> "Almost done..."
    }
    Surface(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Text(stage, style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(20.dp))
            LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
            Text("${pct.toInt()}%", Modifier.padding(top = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

// shown once, the first start after a panic
@Composable
fun PanicNotice(onDismiss: () -> Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFFB71C1C)) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.Warning, null, Modifier.size(56.dp), tint = Color.White)
                Text("Panic Mode Activated", Modifier.padding(top = 12.dp), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                Text(
                    "All data has been cleared.\nNobody should spy on someone without their permission. LOL",
                    Modifier.padding(vertical = 14.dp), color = Color.White, textAlign = TextAlign.Center,
                )
                Button(onClick = onDismiss, colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFFB71C1C))) { Text("OK") }
            }
        }
    }
}

// ---------- Settings: set, change or remove the codes

@Composable
fun LockSettingsDialog(panic: Boolean, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled = Privacy.lockEnabled(ctx)
    val existing = if (panic) Privacy.panicSet(ctx) else enabled
    // stages: VERIFY -> MENU -> MODE (lock only) -> NEW -> CONFIRM
    var stage by remember { mutableStateOf(if (panic && !enabled) "NEEDLOCK" else if (enabled) "VERIFY" else "MODE") }
    var mode by remember { mutableStateOf(if (enabled) Privacy.mode(ctx) else Privacy.Mode.PIN) }
    var first by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun toast(m: String) = android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_SHORT).show()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (panic) "Panic lock" else "App lock") },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                when (stage) {
                    "NEEDLOCK" -> Text("Turn on the App lock first. The panic code is typed on the same lock screen.")
                    "VERIFY" -> SecretEntry(mode, "Enter your current code", enabled = !busy) { s ->
                        busy = true
                        scope.launch {
                            val r = withContext(Dispatchers.Default) { Privacy.check(ctx, s) }
                            busy = false
                            if (r == Privacy.Result.OK) { err = null; stage = if (existing || !panic) "MENU" else "NEW" }
                            else if (r == Privacy.Result.LOCKED) err = "Too many tries, wait a bit"
                            else err = "Wrong code"
                        }
                    }
                    "MENU" -> Column(Modifier.fillMaxWidth()) {
                        TextButton(onClick = { stage = if (panic) "NEW" else "MODE" }) { Text(if (panic) "Change panic code" else "Change code") }
                        TextButton(onClick = {
                            if (panic) Privacy.clearPanic(ctx) else Privacy.disableLock(ctx)
                            toast(if (panic) "Panic lock removed" else "App lock off")
                            onDismiss()
                        }) { Text(if (panic) "Remove panic lock" else "Turn off app lock") }
                    }
                    "MODE" -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Type of code", Modifier.padding(bottom = 8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Privacy.Mode.values().forEach { m ->
                                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.name.lowercase().replaceFirstChar { it.uppercase() }) })
                            }
                        }
                        TextButton(onClick = { stage = "NEW" }, modifier = Modifier.padding(top = 8.dp)) { Text("Next") }
                    }
                    "NEW" -> SecretEntry(mode, if (panic) "New panic code" else "New code") { s -> first = s; err = null; stage = "CONFIRM" }
                    "CONFIRM" -> SecretEntry(mode, "Enter it again") { s ->
                        if (s != first) { err = "The two codes are different"; stage = "NEW" }
                        else if (panic) {
                            busy = true
                            scope.launch {
                                val ok = withContext(Dispatchers.Default) { Privacy.setPanic(ctx, s) }
                                busy = false
                                if (ok) { toast("Panic lock set"); onDismiss() }
                                else { err = "The panic code must be different from your app lock code"; stage = "NEW" }
                            }
                        } else {
                            busy = true
                            scope.launch {
                                withContext(Dispatchers.Default) { Privacy.setLock(ctx, mode, s) }
                                busy = false
                                toast("App lock on")
                                onDismiss()
                            }
                        }
                    }
                }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 10.dp)) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
