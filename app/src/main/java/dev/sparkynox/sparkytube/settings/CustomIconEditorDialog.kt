package dev.sparkynox.sparkytube.settings

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.media.ExifInterface
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.sparkynox.sparkytube.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

private enum class IconMaskShape(val label: String, val radiusFrac: Float) {
    ROUNDED("Rounded", 0.22f),
    SQUIRCLE("Squircle", 0.34f),
    CIRCLE("Circle", 0.50f),
}

private enum class BadgeStyle(
    val label: String,
    val bgColor: Int,
    val fgColor: Int,
) {
    NONE("None", 0, 0),
    RED("Red", AndroidColor.parseColor("#FFFF0033"), AndroidColor.WHITE),
    PINK("Pink", AndroidColor.parseColor("#FFFF5C93"), AndroidColor.WHITE),
    WHITE("White", AndroidColor.WHITE, AndroidColor.parseColor("#FF140F18")),
    BLACK("Black", AndroidColor.parseColor("#FF140F18"), AndroidColor.WHITE),
}

@Composable
fun CustomIconEditorDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    var sourceBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var loading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var rotation by remember { mutableIntStateOf(0) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var shape by remember { mutableStateOf(IconMaskShape.ROUNDED) }
    var badge by remember { mutableStateOf(BadgeStyle.RED) }
    var label by remember { mutableStateOf("SparkyTube") }
    var boxPx by remember { mutableFloatStateOf(400f) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        loading = true
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeSampledBitmap(ctx, uri, maxEdge = 1024) }
            loading = false
            if (bmp == null) {
                Toast.makeText(ctx, "Couldn't load that image", Toast.LENGTH_SHORT).show()
            } else {
                sourceBitmap = bmp
                zoom = 1f
                rotation = 0
                offsetX = 0f
                offsetY = 0f
            }
        }
    }

    val previewBitmap = remember(sourceBitmap, zoom, rotation, offsetX, offsetY, shape, badge) {
        sourceBitmap?.let { src ->
            renderCustomIcon(src, zoom, rotation, offsetX, offsetY, shape, badge, size = 256)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Custom App Icon Importer") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "Note: Android doesn't let apps replace the app drawer icon with a custom image at runtime without rebuilding the APK. \"Pin to Home\" creates a launchable Home Screen shortcut with your edited icon.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                )

                // Interactive square preview (drag to pan)
                Box(
                    modifier = Modifier
                        .size(196.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(cs.surfaceContainerHighest)
                        .border(1.dp, cs.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                        .onSizeChanged { if (it.width > 0) boxPx = it.width.toFloat() }
                        .pointerInput(sourceBitmap != null) {
                            if (sourceBitmap == null) return@pointerInput
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                val denom = boxPx.coerceAtLeast(1f)
                                offsetX = (offsetX + dragAmount.x / denom).coerceIn(-0.9f, 0.9f)
                                offsetY = (offsetY + dragAmount.y / denom).coerceIn(-0.9f, 0.9f)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val pv = previewBitmap
                    if (pv != null) {
                        Image(
                            bitmap = pv.asImageBitmap(),
                            contentDescription = "Custom icon preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(12.dp),
                        )
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Filled.Add, null, Modifier.size(36.dp), tint = cs.primary)
                            Text(
                                if (loading) "Loading image…" else "Tap Pick Image below",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                    }
                }

                Row(
                    Modifier.padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        enabled = !loading && !busy,
                        onClick = { picker.launch(arrayOf("image/*")) },
                    ) {
                        Text(if (sourceBitmap == null) "Pick Image" else "Change")
                    }
                    if (sourceBitmap != null) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = { rotation = (rotation + 90) % 360 },
                        ) {
                            Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                            Spacer(Modifier.size(4.dp))
                            Text("90°")
                        }
                        TextButton(
                            enabled = !busy,
                            onClick = {
                                zoom = 1f
                                rotation = 0
                                offsetX = 0f
                                offsetY = 0f
                            },
                        ) {
                            Text("Reset")
                        }
                    }
                }

                if (sourceBitmap != null) {
                    Text(
                        "Drag preview to crop · Zoom ${(zoom * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp),
                    )
                    Slider(
                        value = zoom,
                        onValueChange = { zoom = it },
                        valueRange = 1f..3f,
                    )

                    Text(
                        "Shape",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconMaskShape.values().forEach { s ->
                            FilterChip(
                                selected = shape == s,
                                onClick = { shape = s },
                                label = { Text(s.label) },
                            )
                        }
                    }

                    Text(
                        "YT Badge overlay",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BadgeStyle.values().forEach { b ->
                            FilterChip(
                                selected = badge == b,
                                onClick = { badge = b },
                                label = { Text(b.label) },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = label,
                        onValueChange = { label = it.take(24) },
                        label = { Text("Shortcut label") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                    )

                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val src = sourceBitmap ?: return@Button
                                busy = true
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        val finalBmp = renderCustomIcon(src, zoom, rotation, offsetX, offsetY, shape, badge, size = 512)
                                        saveInternalCopy(ctx, finalBmp)
                                        finalBmp
                                    }
                                    busy = false
                                    pinShortcutToHome(ctx, result, label.trim().ifEmpty { "SparkyTube" })
                                }
                            },
                        ) {
                            Text("Pin to Home")
                        }
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val src = sourceBitmap ?: return@OutlinedButton
                                busy = true
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        val finalBmp = renderCustomIcon(src, zoom, rotation, offsetX, offsetY, shape, badge, size = 512)
                                        saveInternalCopy(ctx, finalBmp)
                                        savePngToPictures(ctx, finalBmp)
                                    }
                                    busy = false
                                    Toast.makeText(
                                        ctx,
                                        if (ok) "Saved to Pictures/SparkyTube" else "Couldn't save PNG",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                        ) {
                            Text("Save PNG")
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

private fun decodeSampledBitmap(ctx: Context, uri: Uri, maxEdge: Int): Bitmap? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sample = 1
    while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > maxEdge * 2) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = ctx.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, opts)
    } ?: return null

    val exifDegrees = try {
        ctx.contentResolver.openInputStream(uri)?.use { stream ->
            when (ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
    } catch (_: Exception) {
        0f
    }

    if (exifDegrees == 0f) {
        decoded
    } else {
        val matrix = Matrix().apply { postRotate(exifDegrees) }
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
            if (it !== decoded) decoded.recycle()
        }
    }
} catch (_: Exception) {
    null
}

private fun renderCustomIcon(
    src: Bitmap,
    zoom: Float,
    rotationDeg: Int,
    offsetXFrac: Float,
    offsetYFrac: Float,
    shape: IconMaskShape,
    badge: BadgeStyle,
    size: Int,
): Bitmap {
    val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val s = size.toFloat()

    val clipPath = Path().apply {
        val r = s * shape.radiusFrac
        addRoundRect(RectF(0f, 0f, s, s), r, r, Path.Direction.CW)
    }
    canvas.save()
    canvas.clipPath(clipPath)
    canvas.drawColor(AndroidColor.parseColor("#FF140F18"))

    val rot = ((rotationDeg % 360) + 360) % 360
    val effW = if (rot == 90 || rot == 270) src.height.toFloat() else src.width.toFloat()
    val effH = if (rot == 90 || rot == 270) src.width.toFloat() else src.height.toFloat()
    val baseScale = maxOf(s / effW.coerceAtLeast(1f), s / effH.coerceAtLeast(1f))

    val matrix = Matrix().apply {
        postTranslate(-src.width / 2f, -src.height / 2f)
        postRotate(rot.toFloat())
        postScale(baseScale * zoom, baseScale * zoom)
        postTranslate(s / 2f + offsetXFrac * s, s / 2f + offsetYFrac * s)
    }
    val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawBitmap(src, matrix, imgPaint)
    canvas.restore()

    if (badge != BadgeStyle.NONE) {
        val bw = s * 0.30f
        val bh = s * 0.21f
        val margin = s * 0.06f
        val left = s - bw - margin
        val top = s - bh - margin
        val rect = RectF(left, top, left + bw, top + bh)
        val rx = bh * 0.28f

        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AndroidColor.argb(115, 0, 0, 0)
        }
        canvas.drawRoundRect(
            RectF(left, top + s * 0.012f, left + bw, top + bh + s * 0.012f),
            rx,
            rx,
            shadowPaint,
        )

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = badge.bgColor
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(rect, rx, rx, bgPaint)

        val cx = rect.centerX()
        val cy = rect.centerY()
        val triH = bh * 0.44f
        val triW = triH * 0.88f
        val tri = Path().apply {
            moveTo(cx - triW * 0.42f, cy - triH / 2f)
            lineTo(cx + triW * 0.62f, cy)
            lineTo(cx - triW * 0.42f, cy + triH / 2f)
            close()
        }
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = badge.fgColor
            style = Paint.Style.FILL
        }
        canvas.drawPath(tri, fgPaint)
    }

    return out
}

private fun saveInternalCopy(ctx: Context, bmp: Bitmap) {
    try {
        FileOutputStream(File(ctx.filesDir, "custom_app_icon.png")).use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    } catch (_: Exception) {
    }
}

private fun savePngToPictures(ctx: Context, bmp: Bitmap): Boolean {
    val fileName = "SparkyTube_Icon_${System.currentTimeMillis()}.png"
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/SparkyTube")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return false
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            true
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "SparkyTube",
            ).apply { mkdirs() }
            val outFile = File(dir, fileName)
            FileOutputStream(outFile).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            MediaScannerConnection.scanFile(ctx, arrayOf(outFile.absolutePath), arrayOf("image/png"), null)
            true
        }
    } catch (_: Exception) {
        false
    }
}

private fun pinShortcutToHome(ctx: Context, bmp: Bitmap, label: String) {
    if (!ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)) {
        Toast.makeText(
            ctx,
            "Your launcher doesn't support pinned shortcuts. Use Save PNG instead.",
            Toast.LENGTH_LONG,
        ).show()
        return
    }
    val launchIntent = Intent(ctx, MainActivity::class.java).apply {
        action = Intent.ACTION_MAIN
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
    }
    val shortcut = ShortcutInfoCompat.Builder(ctx, "sparky_custom_icon_${System.currentTimeMillis()}")
        .setShortLabel(label)
        .setLongLabel(label)
        .setIcon(IconCompat.createWithBitmap(bmp))
        .setIntent(launchIntent)
        .build()
    val requested = ShortcutManagerCompat.requestPinShortcut(ctx, shortcut, null)
    Toast.makeText(
        ctx,
        if (requested) "Shortcut requested — check your Home screen" else "Launcher declined shortcut request",
        Toast.LENGTH_SHORT,
    ).show()
}
