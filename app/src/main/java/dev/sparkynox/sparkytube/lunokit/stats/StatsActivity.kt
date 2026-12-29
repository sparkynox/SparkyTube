package dev.sparkynox.sparkytube.lunokit.stats

import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import dev.sparkynox.sparkytube.ui.SparkyTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class StatsActivity : ComponentActivity() {
    private var isResumedState by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SparkyTheme {
                StatsScreen(isActive = isResumedState, onBack = { finish() })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isResumedState = true
    }

    override fun onPause() {
        isResumedState = false
        super.onPause()
    }
}

private data class RamCpuSample(
    val totalPssMb: Float,
    val javaPssMb: Float,
    val nativePssMb: Float,
    val otherPssMb: Float,
    val javaHeapUsedMb: Float,
    val javaHeapMaxMb: Float,
    val nativeHeapMb: Float,
    val deviceAvailMb: Float,
    val deviceTotalMb: Float,
    val lowMemory: Boolean,
    val cpuPct: Float,
    val cpuCores: Int,
)

private data class StorageSnapshot(
    val mediaCacheBytes: Long,
    val cronetCacheBytes: Long,
    val otherCacheBytes: Long,
    val appDataBytes: Long,
    val apkBytes: Long,
    val deviceFreeBytes: Long,
    val deviceTotalBytes: Long,
) {
    val totalAppBytes: Long
        get() = mediaCacheBytes + cronetCacheBytes + otherCacheBytes + appDataBytes + apkBytes
}

private fun readRamSample(ctx: Context, cpuPct: Float, cpuCores: Int): RamCpuSample {
    val mi = Debug.MemoryInfo()
    Debug.getMemoryInfo(mi)
    val rt = Runtime.getRuntime()
    val javaUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024f * 1024f)
    val javaMaxMb = rt.maxMemory().coerceAtLeast(1L) / (1024f * 1024f)
    val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    val ami = ActivityManager.MemoryInfo()
    am?.getMemoryInfo(ami)
    return RamCpuSample(
        totalPssMb = mi.totalPss / 1024f,
        javaPssMb = mi.dalvikPss / 1024f,
        nativePssMb = mi.nativePss / 1024f,
        otherPssMb = mi.otherPss / 1024f,
        javaHeapUsedMb = javaUsedMb,
        javaHeapMaxMb = javaMaxMb,
        nativeHeapMb = nativeHeapMb,
        deviceAvailMb = ami.availMem / (1024f * 1024f),
        deviceTotalMb = ami.totalMem.coerceAtLeast(1L) / (1024f * 1024f),
        lowMemory = ami.lowMemory,
        cpuPct = cpuPct,
        cpuCores = cpuCores,
    )
}

private fun dirSize(root: File?): Long {
    if (root == null || !root.exists()) return 0L
    var total = 0L
    val stack = ArrayDeque<Pair<File, Int>>()
    stack.add(root to 0)
    while (stack.isNotEmpty()) {
        val (f, depth) = stack.removeLast()
        if (f.isFile) {
            total += f.length()
        } else if (f.isDirectory && depth < 6) {
            f.listFiles()?.forEach { child -> stack.add(child to (depth + 1)) }
        }
    }
    return total
}

private fun readStorageSnapshot(ctx: Context): StorageSnapshot {
    val cacheDir = ctx.cacheDir
    val mediaCache = dirSize(File(cacheDir, "media_cache"))
    val cronetCache = dirSize(File(cacheDir, "cronet"))
    val fullCache = dirSize(cacheDir)
    val otherCache = (fullCache - mediaCache - cronetCache).coerceAtLeast(0L)

    val dataDir = File(ctx.applicationInfo.dataDir)
    val dataDirs = listOfNotNull(
        ctx.filesDir,
        ctx.getDatabasePath("sparky.db").parentFile,
        File(dataDir, "shared_prefs"),
        File(dataDir, "app_webview"),
    )
    val seen = HashSet<String>()
    var appData = 0L
    for (d in dataDirs) {
        val key = runCatching { d.canonicalPath }.getOrElse { d.absolutePath }
        if (seen.add(key)) appData += dirSize(d)
    }
    val apk = runCatching { File(ctx.applicationInfo.sourceDir).length() }.getOrDefault(0L)
    val stat = runCatching { StatFs(ctx.filesDir.absolutePath) }.getOrNull()
    return StorageSnapshot(
        mediaCacheBytes = mediaCache,
        cronetCacheBytes = cronetCache,
        otherCacheBytes = otherCache,
        appDataBytes = appData,
        apkBytes = apk,
        deviceFreeBytes = stat?.availableBytes ?: 0L,
        deviceTotalBytes = stat?.totalBytes ?: 0L,
    )
}

private fun fmtBytes(bytes: Long): String {
    val b = bytes.coerceAtLeast(0L).toDouble()
    return when {
        b >= 1024.0 * 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
        b >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
        b >= 1024.0 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
        else -> "${bytes.coerceAtLeast(0L)} B"
    }
}

private fun fmtMb(mb: Float): String =
    if (mb >= 1024f) String.format(Locale.US, "%.2f GB", mb / 1024f)
    else String.format(Locale.US, "%.0f MB", mb)

private fun fmt(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

private fun fmtExact(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${s}s"
        else -> "${s}s"
    }
}

@Composable
private fun StatsScreen(isActive: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val s = remember(tick) {
        val liveAds = dev.sparkynox.sparkytube.adblock.AdBlockEngine.getInstance(ctx).blockedSoFar()
        StatsStore.syncAdsBlocked(ctx, liveAds)
        StatsStore.snapshot(ctx)
    }

    val cores = remember { Runtime.getRuntime().availableProcessors().coerceAtLeast(1) }
    val pollIntervalMs = remember {
        if (SettingsPrefs.isLowRamHardware(ctx) || SettingsPrefs.isLiteMotionEnabled(ctx)) 2_000L else 1_000L
    }
    var sample by remember {
        mutableStateOf(
            RamCpuSample(
                totalPssMb = 0f,
                javaPssMb = 0f,
                nativePssMb = 0f,
                otherPssMb = 0f,
                javaHeapUsedMb = 0f,
                javaHeapMaxMb = 1f,
                nativeHeapMb = 0f,
                deviceAvailMb = 0f,
                deviceTotalMb = 1f,
                lowMemory = false,
                cpuPct = 0f,
                cpuCores = cores,
            )
        )
    }
    var ramHistory by remember { mutableStateOf(emptyList<Float>()) }
    var cpuHistory by remember { mutableStateOf(emptyList<Float>()) }
    var storage by remember { mutableStateOf<StorageSnapshot?>(null) }
    var storageRefreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(isActive, pollIntervalMs) {
        if (!isActive) return@LaunchedEffect
        var prevCpu = Process.getElapsedCpuTime()
        var prevWall = SystemClock.elapsedRealtime()
        if (ramHistory.isEmpty()) {
            val first = withContext(Dispatchers.IO) { readRamSample(ctx, 0f, cores) }
            sample = first
            ramHistory = listOf(first.totalPssMb)
            cpuHistory = listOf(0f)
            prevCpu = Process.getElapsedCpuTime()
            prevWall = SystemClock.elapsedRealtime()
        }
        while (true) {
            delay(pollIntervalMs)
            val nowCpu = Process.getElapsedCpuTime()
            val nowWall = SystemClock.elapsedRealtime()
            val wallDelta = (nowWall - prevWall).coerceAtLeast(1L)
            val cpuDelta = (nowCpu - prevCpu).coerceAtLeast(0L)
            prevCpu = nowCpu
            prevWall = nowWall
            val cpuPct = ((cpuDelta.toFloat() / wallDelta.toFloat()) / cores.toFloat() * 100f).coerceIn(0f, 100f)
            val next = withContext(Dispatchers.IO) { readRamSample(ctx, cpuPct, cores) }
            sample = next
            ramHistory = (ramHistory + next.totalPssMb).takeLast(24)
            cpuHistory = (cpuHistory + cpuPct).takeLast(24)
        }
    }

    LaunchedEffect(isActive, storageRefreshTick) {
        if (!isActive) return@LaunchedEffect
        while (true) {
            storage = withContext(Dispatchers.IO) { readStorageSnapshot(ctx) }
            delay(8_000L)
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.IconButton(onClick = onBack) {
                    androidx.compose.material3.Icon(
                        androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                    )
                }
                Text("Stats & Monitor", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }

            // Shareable Time Saved / Impact card
            val totalAds = s.adsBlockedCount
            val skippedLabel = fmtExact(s.sponsorSkippedMs)
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        androidx.compose.ui.graphics.Brush.linearGradient(
                            listOf(
                                MaterialTheme.colorScheme.primaryContainer,
                                MaterialTheme.colorScheme.secondaryContainer,
                            )
                        )
                    )
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "SparkyTube Impact",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    TextButton(onClick = {
                        val text = "SparkyTube saved me $skippedLabel (${s.sponsorSkippedCount} sponsor segments skipped) and blocked $totalAds ad/tracker requests!"
                        val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_TEXT, text)
                        ctx.startActivity(android.content.Intent.createChooser(send, "Share stats"))
                    }) {
                        Text("Share", color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
                    }
                }
                Text(
                    "$skippedLabel skipped",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
                Text(
                    "${s.sponsorSkippedCount} sponsor segments skipped · $totalAds ad & tracker requests blocked",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f),
                )
            }

            // Real-time RAM, CPU & Storage monitor for SparkyTube
            LiveResourceMonitorCard(
                sample = sample,
                ramHistory = ramHistory,
                cpuHistory = cpuHistory,
                storage = storage,
                pollIntervalMs = pollIntervalMs,
                onRefreshStorage = { storageRefreshTick++ },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Tile("Watched", fmt(s.totalMs), Modifier.weight(1f))
                Tile("Music mode", fmt(s.musicMs), Modifier.weight(1f))
                Tile("Videos", s.videos.toString(), Modifier.weight(1f))
            }

            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = dev.sparkynox.sparkytube.ui.sparkyCardBorder(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Last 7 days", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    WeekChart(s.week)
                }
            }

            if (s.topChannels.isNotEmpty()) {
                Text("Top channels", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                s.topChannels.forEachIndexed { i, (name, ms) -> Line("${i + 1}", name, fmt(ms)) }
            }
            if (s.topVideos.isNotEmpty()) {
                Text("Most watched", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                s.topVideos.forEachIndexed { i, v -> Line("${i + 1}", v.title, fmt(v.ms)) }
            }
            if (s.totalMs == 0L) {
                Text(
                    "Nothing yet, watch something and come back.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(4.dp))
            TextButton(onClick = {
                val cur = dev.sparkynox.sparkytube.adblock.AdBlockEngine.getInstance(ctx).blockedSoFar()
                StatsStore.reset(ctx, cur)
                tick++
            }) { Text("Reset stats") }
        }
    }
}

@Composable
private fun LiveResourceMonitorCard(
    sample: RamCpuSample,
    ramHistory: List<Float>,
    cpuHistory: List<Float>,
    storage: StorageSnapshot?,
    pollIntervalMs: Long,
    onRefreshStorage: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val ramRatio = (sample.totalPssMb / sample.deviceTotalMb.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val cpuRatio = (sample.cpuPct / 100f).coerceIn(0f, 1f)
    val ramPeak = (ramHistory.maxOrNull() ?: sample.totalPssMb).coerceAtLeast(128f) * 1.2f
    val cpuPeak = (cpuHistory.maxOrNull() ?: sample.cpuPct).coerceAtLeast(15f) * 1.2f

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        color = cs.surfaceContainer,
        border = dev.sparkynox.sparkytube.ui.sparkyCardBorder(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Live Resource Monitor", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Updates every ${pollIntervalMs / 1000L}s while open",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                }
                Row(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(if (sample.lowMemory) cs.errorContainer else cs.primaryContainer)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape)
                            .background(if (sample.lowMemory) cs.error else cs.primary)
                    )
                    Text(
                        if (sample.lowMemory) "LOW RAM" else "LIVE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (sample.lowMemory) cs.onErrorContainer else cs.onPrimaryContainer,
                    )
                }
            }

            HorizontalDivider(thickness = 0.8.dp, color = cs.outlineVariant.copy(alpha = 0.5f))

            // RAM section
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("RAM (SparkyTube PSS)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(fmtMb(sample.totalPssMb), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = cs.primary)
                }
                LinearProgressIndicator(
                    progress = { ramRatio },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                    color = cs.primary,
                    trackColor = cs.surfaceContainerHigh,
                )
                Sparkline(ramHistory, ramPeak, cs.primary, Modifier.fillMaxWidth().height(26.dp))
                Text(
                    "Java ${fmtMb(sample.javaPssMb)} · Native ${fmtMb(sample.nativePssMb)} · Other/WebView ${fmtMb(sample.otherPssMb)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
                Text(
                    "Heap ${fmtMb(sample.javaHeapUsedMb)}/${fmtMb(sample.javaHeapMaxMb)} · Native heap ${fmtMb(sample.nativeHeapMb)} · Device free ${fmtMb(sample.deviceAvailMb)}/${fmtMb(sample.deviceTotalMb)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }

            HorizontalDivider(thickness = 0.8.dp, color = cs.outlineVariant.copy(alpha = 0.5f))

            // CPU section
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("CPU (SparkyTube)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        String.format(Locale.US, "%.1f%%", sample.cpuPct),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = cs.tertiary,
                    )
                }
                LinearProgressIndicator(
                    progress = { cpuRatio },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                    color = cs.tertiary,
                    trackColor = cs.surfaceContainerHigh,
                )
                Sparkline(cpuHistory, cpuPeak, cs.tertiary, Modifier.fillMaxWidth().height(26.dp))
                val oneCorePct = (sample.cpuPct * sample.cpuCores).coerceAtMost(sample.cpuCores * 100f)
                Text(
                    "${sample.cpuCores} cores · ${String.format(Locale.US, "%.0f%%", oneCorePct)} of 1 core",
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant,
                )
            }

            HorizontalDivider(thickness = 0.8.dp, color = cs.outlineVariant.copy(alpha = 0.5f))

            // Storage section
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Storage (SparkyTube)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (storage != null) fmtBytes(storage.totalAppBytes) else "Calculating…",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = cs.secondary,
                    )
                    Text(
                        "Refresh",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.primary,
                        modifier = Modifier.padding(start = 10.dp).clickable(onClick = onRefreshStorage),
                    )
                }
                if (storage != null) {
                    val devRatio = if (storage.deviceTotalBytes > 0L) {
                        ((storage.deviceTotalBytes - storage.deviceFreeBytes).toFloat() / storage.deviceTotalBytes.toFloat()).coerceIn(0f, 1f)
                    } else 0f
                    LinearProgressIndicator(
                        progress = { devRatio },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)),
                        color = cs.secondary,
                        trackColor = cs.surfaceContainerHigh,
                    )
                    Text(
                        "Media cache ${fmtBytes(storage.mediaCacheBytes)} · Cronet ${fmtBytes(storage.cronetCacheBytes)} · Other cache ${fmtBytes(storage.otherCacheBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    Text(
                        "App data & WebView ${fmtBytes(storage.appDataBytes)} · APK ${fmtBytes(storage.apkBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                    )
                    if (storage.deviceTotalBytes > 0L) {
                        Text(
                            "Device free ${fmtBytes(storage.deviceFreeBytes)} / ${fmtBytes(storage.deviceTotalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Sparkline(values: List<Float>, maxVal: Float, color: Color, modifier: Modifier = Modifier) {
    val bg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f)
    Canvas(modifier.clip(RoundedCornerShape(8.dp)).background(bg)) {
        if (values.size < 2) return@Canvas
        val denom = maxVal.coerceAtLeast(1f)
        val stepX = size.width / (values.size - 1).coerceAtLeast(1)
        val path = Path()
        values.forEachIndexed { idx, v ->
            val x = idx * stepX
            val y = size.height - (v / denom).coerceIn(0f, 1f) * (size.height - 4f) - 2f
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = color, style = Stroke(width = 3f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun Tile(label: String, value: String, modifier: Modifier) {
    androidx.compose.material3.Surface(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = dev.sparkynox.sparkytube.ui.sparkyCardBorder(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Line(rank: String, title: String, value: String) {
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.size(26.dp).clip(androidx.compose.foundation.shape.CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(rank, color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
        Text(title, Modifier.weight(1f).padding(horizontal = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun WeekChart(week: List<StatsStore.Day>) {
    val max = (week.maxOfOrNull { it.ms } ?: 0L).coerceAtLeast(1L)
    val bar = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.surfaceContainerHigh
    Column(Modifier.fillMaxWidth()) {
        Canvas(Modifier.fillMaxWidth().height(120.dp)) {
            val slot = size.width / week.size
            val w = slot * 0.55f
            week.forEachIndexed { i, d ->
                val x = i * slot + (slot - w) / 2
                drawRoundRect(track, Offset(x, 0f), Size(w, size.height), CornerRadius(8f, 8f))
                val h = size.height * (d.ms.toFloat() / max)
                if (h > 0f) drawRoundRect(bar, Offset(x, size.height - h), Size(w, h), CornerRadius(8f, 8f))
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            week.forEach {
                Text(
                    it.label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}
