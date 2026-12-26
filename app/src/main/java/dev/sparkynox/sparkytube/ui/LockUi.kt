package dev.sparkynox.sparkytube.ui

import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.ui.graphics.asImageBitmap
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

    val look = remember { Privacy.look(ctx) }
    Surface(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, color = MaterialTheme.colorScheme.background) {
        if (look.path != null) {
            LockBackground(look, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
        }
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Filled.Lock, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
            Text("SparkyTube", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = if (look.path != null) Color.White else MaterialTheme.colorScheme.onBackground, modifier = Modifier.padding(vertical = 12.dp))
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
                    "DONE" -> {
                        Text(if (panic) "\u2713 Panic lock is set" else "\u2713 App lock is on", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                        LaunchedEffect(Unit) { delay(1300); onDismiss() }
                    }
                    "NEW" -> SecretEntry(mode, if (panic) "New panic code" else "New code") { s -> first = s; err = null; stage = "CONFIRM" }
                    "CONFIRM" -> SecretEntry(mode, "Enter it again") { s ->
                        if (s != first) { err = "The two codes are different"; stage = "NEW" }
                        else if (panic) {
                            busy = true
                            scope.launch {
                                val ok = withContext(Dispatchers.Default) { Privacy.setPanic(ctx, s) }
                                busy = false
                                if (ok) stage = "DONE"
                                else { err = "The panic code must be different from your app lock code"; stage = "NEW" }
                            }
                        } else {
                            busy = true
                            scope.launch {
                                withContext(Dispatchers.Default) { Privacy.setLock(ctx, mode, s) }
                                busy = false
                                stage = "DONE"
                            }
                        }
                    }
                }
                if (busy && stage != "VERIFY") Text("Saving...", Modifier.padding(top = 10.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 10.dp)) }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}


// ---------- lock screen background: image, or a video that loops

@Composable
fun LockBackground(
    look: Privacy.Look,
    modifier: Modifier = Modifier,
    isPreview: Boolean = false,
    scrimBaseColor: Color = MaterialTheme.colorScheme.background,
) {
    val path = look.path ?: return
    // Blur needs Android 12+; below that the background stays sharp.
    val useBlur = look.blur > 0.5f && android.os.Build.VERSION.SDK_INT >= 31
    val blurRadius = if (isPreview) minOf(look.blur, 12f) else look.blur
    val blurMod = if (useBlur) Modifier.blur(blurRadius.dp) else Modifier
    // Use hardware SurfaceView on the real lock screen whenever blur is off for smooth low-end playback.
    // Previews stay on TextureView so AlertDialog rounded clipping works cleanly without hole-punching.
    val useSurfaceView = !isPreview && !useBlur
    val maxEdge = if (isPreview) 360 else 720
    var firstFrame by remember(path, look.videoOn, useSurfaceView) { mutableStateOf(false) }

    Box(modifier.clip(androidx.compose.ui.graphics.RectangleShape)) {
        if (look.video) {
            if (look.videoOn) {
                LoopingVideo(
                    path = path,
                    useSurfaceView = useSurfaceView,
                    isPreview = isPreview,
                    onFirstFrame = { firstFrame = true },
                    modifier = if (useSurfaceView) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier.fillMaxSize().then(blurMod).alpha(look.opacity)
                    },
                )
                // Show lightweight poster frame until ExoPlayer draws the first video frame.
                if (!firstFrame) {
                    VideoPoster(
                        path = path,
                        maxEdge = maxEdge,
                        modifier = Modifier.fillMaxSize().then(blurMod).alpha(look.opacity),
                    )
                }
                // Match opacity via a Compose scrim over SurfaceView (SurfaceView ignores Compose alpha).
                if (useSurfaceView && look.opacity < 0.99f) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(scrimBaseColor.copy(alpha = (1f - look.opacity).coerceIn(0f, 1f))),
                    )
                }
            } else {
                // Static poster only when loop playback is off — zero ExoPlayer overhead.
                VideoPoster(
                    path = path,
                    maxEdge = maxEdge,
                    modifier = Modifier.fillMaxSize().then(blurMod).alpha(look.opacity),
                )
            }
        } else {
            coil.compose.AsyncImage(
                model = java.io.File(path),
                contentDescription = null,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                modifier = Modifier.fillMaxSize().then(blurMod).alpha(look.opacity),
            )
        }
    }
}

@Composable
private fun VideoPoster(path: String, maxEdge: Int, modifier: Modifier) {
    val ctx = LocalContext.current
    var bitmap by remember(path, maxEdge) { mutableStateOf<android.graphics.Bitmap?>(null) }

    LaunchedEffect(path, maxEdge) {
        bitmap = withContext(Dispatchers.IO) { loadOrCreateVideoPoster(ctx, path, maxEdge) }
    }

    val bmp = bitmap
    if (bmp != null) {
        androidx.compose.foundation.Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(modifier.background(Color.Black))
    }
}

private fun loadOrCreateVideoPoster(
    ctx: android.content.Context,
    path: String,
    maxEdge: Int,
): android.graphics.Bitmap? = try {
    val file = java.io.File(path)
    if (!file.exists()) return null
    val cacheFile = java.io.File(
        ctx.cacheDir,
        "lock_poster_${file.name}_${file.length()}_${file.lastModified()}_${maxEdge}.jpg",
    )
    if (cacheFile.exists() && cacheFile.length() > 0L) {
        android.graphics.BitmapFactory.decodeFile(cacheFile.absolutePath)?.let { return it }
    }

    val retriever = android.media.MediaMetadataRetriever()
    val raw = try {
        retriever.setDataSource(path)
        retriever.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.frameAtTime
    } finally {
        try { retriever.release() } catch (_: Exception) {}
    } ?: return null

    val scaled = if (maxOf(raw.width, raw.height) > maxEdge) {
        val ratio = maxEdge.toFloat() / maxOf(raw.width, raw.height).toFloat()
        val w = (raw.width * ratio).toInt().coerceAtLeast(1)
        val h = (raw.height * ratio).toInt().coerceAtLeast(1)
        android.graphics.Bitmap.createScaledBitmap(raw, w, h, true).also {
            if (it !== raw) raw.recycle()
        }
    } else {
        raw
    }

    try {
        ctx.cacheDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("lock_poster_") && f != cacheFile) f.delete()
        }
        java.io.FileOutputStream(cacheFile).use { out ->
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 82, out)
        }
    } catch (_: Exception) {}
    scaled
} catch (_: Exception) {
    null
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun LoopingVideo(
    path: String,
    useSurfaceView: Boolean,
    isPreview: Boolean,
    onFirstFrame: () -> Unit,
    modifier: Modifier,
) {
    val ctx = LocalContext.current
    val firstFrameCb = rememberUpdatedState(onFirstFrame)
    val player = remember(path, isPreview) {
        // Local file: tiny buffers keep RAM low and start quickly on low-end devices.
        val quickStart = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(500, 2_000, 100, 150)
            .build()
        val busy = (ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager).isMusicActive
        val maxDim = if (isPreview) 640 else 1280
        val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(ctx).apply {
            parameters = buildUponParameters()
                .setMaxVideoSize(maxDim, maxDim)
                .setMaxVideoFrameRate(30)
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_METADATA, true)
                .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, busy || isPreview)
                .build()
        }
        val renderers = androidx.media3.exoplayer.DefaultRenderersFactory(ctx)
            .setEnableDecoderFallback(true)
        androidx.media3.exoplayer.ExoPlayer.Builder(ctx, renderers)
            .setTrackSelector(selector)
            .setLoadControl(quickStart)
            .build()
            .apply {
                videoScalingMode = androidx.media3.common.C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
                setMediaItem(androidx.media3.common.MediaItem.fromUri(android.net.Uri.fromFile(java.io.File(path))))
                repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
                volume = if (busy || isPreview) 0f else 1f
                playWhenReady = true
                prepare()
            }
    }

    // Release decoder and clear surface promptly when leaving the screen.
    DisposableEffect(player) {
        val frameListener = object : androidx.media3.common.Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameCb.value()
            }
        }
        player.addListener(frameListener)
        val life = (ctx as? androidx.activity.ComponentActivity)?.lifecycle
        val watcher = androidx.lifecycle.LifecycleEventObserver { _, e ->
            when (e) {
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE,
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> player.pause()
                androidx.lifecycle.Lifecycle.Event.ON_START,
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> player.playWhenReady = true
                else -> Unit
            }
        }
        life?.addObserver(watcher)
        onDispose {
            life?.removeObserver(watcher)
            player.removeListener(frameListener)
            player.clearVideoSurface()
            player.stop()
            player.release()
        }
    }

    if (useSurfaceView) {
        AndroidView(
            modifier = modifier,
            factory = { c ->
                android.view.SurfaceView(c).also { sv ->
                    player.setVideoSurfaceView(sv)
                }
            },
            onRelease = { sv ->
                player.clearVideoSurfaceView(sv)
            },
        )
    } else {
        AndroidView(
            modifier = modifier,
            factory = { c ->
                android.view.TextureView(c).also { tv ->
                    player.setVideoTextureView(tv)
                    // TextureView stretches the frame to the view; center-crop it cleanly.
                    fun fit(vw: Int, vh: Int) {
                        if (vw <= 0 || vh <= 0 || tv.width == 0 || tv.height == 0) return
                        val w = tv.width.toFloat()
                        val h = tv.height.toFloat()
                        val scale = maxOf(w / vw, h / vh)
                        tv.setTransform(android.graphics.Matrix().apply { setScale(scale * vw / w, scale * vh / h, w / 2f, h / 2f) })
                    }
                    player.addListener(object : androidx.media3.common.Player.Listener {
                        override fun onVideoSizeChanged(v: androidx.media3.common.VideoSize) { fit(v.width, v.height) }
                    })
                    tv.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit(player.videoSize.width, player.videoSize.height) }
                }
            },
            onRelease = { tv ->
                player.clearVideoTextureView(tv)
            },
        )
    }
}

// a small phone-shaped copy of the lock screen, used in Settings
@Composable
fun LockPreview(look: Privacy.Look, modifier: Modifier = Modifier) {
    val bg = MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier.height(200.dp).aspectRatio(9f / 16f, matchHeightConstraintsFirst = true).clip(RoundedCornerShape(20.dp))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        if (look.path != null) {
            LockBackground(look, Modifier.fillMaxSize(), isPreview = true, scrimBaseColor = bg)
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.25f)))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Filled.Lock, null, Modifier.size(26.dp), tint = MaterialTheme.colorScheme.primary)
            Text("SparkyTube", Modifier.padding(top = 6.dp), color = if (look.path != null) Color.White else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleSmall)
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                repeat(4) { Box(Modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.White.copy(alpha = 0.7f))) }
            }
        }
    }
}

@Composable
fun LockLookDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var rev by remember { mutableStateOf(0) }
    var opacity by remember { mutableStateOf(Privacy.look(ctx).opacity) }
    var blur by remember { mutableStateOf(Privacy.look(ctx).blur) }
    var videoOn by remember { mutableStateOf(Privacy.look(ctx).videoOn) }
    val base = remember(rev) { Privacy.look(ctx) }
    val look = Privacy.Look(base.path, base.video, opacity, blur, videoOn)

    val pick = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { Privacy.setBackground(ctx, uri) }
            android.widget.Toast.makeText(ctx, if (ok) "Background set" else "Couldn't use that file", android.widget.Toast.LENGTH_SHORT).show()
            rev++
        }
    }

    AlertDialog(
        onDismissRequest = { Privacy.saveLook(ctx, opacity, blur, videoOn); onDismiss() },
        title = { Text("Lock screen look") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                // key: a new file means a new player
                androidx.compose.runtime.key(base.path) { LockPreview(look) }
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { pick.launch(arrayOf("image/*", "video/*")) }) { Text(if (base.path == null) "Choose" else "Change") }
                    if (base.path != null) TextButton(onClick = { Privacy.clearBackground(ctx); rev++ }) { Text("Remove") }
                }
                if (base.path != null) {
                    if (base.video) Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Play video (loops)", Modifier.weight(1f))
                        Switch(checked = videoOn, onCheckedChange = { videoOn = it })
                    }
                    Text("Opacity ${(opacity * 100).toInt()}%", Modifier.fillMaxWidth().padding(top = 8.dp), style = MaterialTheme.typography.labelMedium)
                    Slider(value = opacity, onValueChange = { opacity = it }, valueRange = 0.1f..1f)
                    Text(
                        if (android.os.Build.VERSION.SDK_INT >= 31) "Blur ${blur.toInt()}" else "Blur (needs Android 12+)",
                        Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(value = blur, onValueChange = { blur = it }, valueRange = 0f..25f, enabled = android.os.Build.VERSION.SDK_INT >= 31)
                    if (base.video && android.os.Build.VERSION.SDK_INT >= 31) {
                        Text(
                            "Tip: Blur 0 uses hardware SurfaceView (smoothest on low-end phones).",
                            Modifier.fillMaxWidth().padding(top = 2.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { Privacy.saveLook(ctx, opacity, blur, videoOn); onDismiss() }) { Text("Done") } },
    )
}
