package dev.sparkynox.sparkytube.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import dev.sparkynox.sparkytube.logs.LogRecorder
import java.io.File
import java.io.FileOutputStream
import java.net.URL

/**
 * Video screenshot capture (TextureView / PixelCopy -> Pictures/SparkyTube) and
 * thumbnail dominant-color sampling for ambient fullscreen letterbox & mini-player tint.
 */
object FrameCapture {

    fun captureVideoFrame(
        context: Context,
        surface: View?,
        videoId: String?,
        handler: Handler,
        runIo: (block: suspend () -> Boolean, onDone: (Boolean) -> Unit) -> Unit,
        onToast: (String) -> Unit,
    ) {
        if (surface == null || surface.width <= 0 || surface.height <= 0) {
            onToast("Video frame not ready yet")
            return
        }
        fun saveBitmap(bmp: Bitmap) {
            runIo(
                { saveToGallery(context, bmp, videoId) },
                { ok -> onToast(if (ok) "Frame saved to Pictures/SparkyTube" else "Couldn't save frame") },
            )
        }
        val tv = surface as? TextureView
        if (tv != null && tv.isAvailable) {
            val bmp = runCatching { tv.bitmap }.getOrNull()
            if (bmp != null) {
                saveBitmap(bmp)
                return
            }
        }
        if (surface is SurfaceView && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val bmp = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(
                surface,
                bmp,
                { result ->
                    if (result == PixelCopy.SUCCESS) saveBitmap(bmp)
                    else {
                        bmp.recycle()
                        onToast("Couldn't capture frame")
                    }
                },
                handler,
            )
        } else {
            onToast("Frame capture unavailable on this surface")
        }
    }

    private fun saveToGallery(context: Context, bmp: Bitmap, videoId: String?): Boolean {
        return try {
            val name = "SparkyTube_${videoId ?: "frame"}_${System.currentTimeMillis()}.png"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/SparkyTube")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore returned null")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                } ?: error("Couldn't open output stream")
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                true
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                    "SparkyTube",
                ).apply { mkdirs() }
                val outFile = File(dir, name)
                FileOutputStream(outFile).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                MediaScannerConnection.scanFile(context, arrayOf(outFile.absolutePath), arrayOf("image/png"), null)
                true
            }
        } catch (e: Exception) {
            LogRecorder.w("Screenshot", "save failed: ${e.message}")
            false
        } finally {
            bmp.recycle()
        }
    }

    fun buildAmbientLetterbox(tintColor: Int): GradientDrawable {
        val r = (Color.red(tintColor) * 0.28f).toInt().coerceIn(0, 80)
        val g = (Color.green(tintColor) * 0.28f).toInt().coerceIn(0, 80)
        val b = (Color.blue(tintColor) * 0.28f).toInt().coerceIn(0, 80)
        val dark = Color.rgb(r, g, b)
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(dark, Color.BLACK, dark),
        )
    }

    fun sampleThumbnailColor(videoId: String): Int? = runCatching {
        val url = "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
        val conn = URL(url).openConnection().apply { connectTimeout = 3000; readTimeout = 3000 }
        val bmp = conn.getInputStream().use { BitmapFactory.decodeStream(it) } ?: return null
        val small = Bitmap.createScaledBitmap(bmp, 8, 8, true)
        var r = 0L; var g = 0L; var b = 0L; var n = 0L
        for (y in 0 until small.height) for (x in 0 until small.width) {
            val p = small.getPixel(x, y)
            r += Color.red(p); g += Color.green(p); b += Color.blue(p); n++
        }
        small.recycle(); bmp.recycle()
        if (n > 0) Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt()) else null
    }.getOrNull()
}
