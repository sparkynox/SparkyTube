package dev.sparkynox.sparkytube.lunokit.lyrics

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import dev.sparkynox.sparkytube.settings.UiPrefs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

private class FxParticle(
    var x: Float,
    var y: Float,
    val r: Float,
    val vx: Float,
    val vy: Float,
    var phase: Float,
    var rot: Float,
    val vrot: Float,
    val alpha: Float,
    val len: Float,
)

/**
 * Lightweight Compose Canvas atmospheric effect overlay for Music Mode Lyrics V3.0.
 * Automatically cuts particle count and frame rate when Lite motion is enabled.
 */
@Composable
fun LyricsEffectsCanvas(
    effectId: String,
    accent: Color,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    if (effectId == "none") return

    val lite = UiPrefs.liteMotion
    val particles = remember(effectId, lite) { createParticles(effectId, lite) }
    var tick by remember(effectId) { mutableFloatStateOf(0f) }

    LaunchedEffect(effectId, playing, lite) {
        var lastNanos = 0L
        val minStepNs = if (lite) 41_666_666L else 16_000_000L // ~24fps on Lite, ~60fps normal
        while (true) {
            withFrameNanos { now ->
                if (lastNanos == 0L) {
                    lastNanos = now
                    return@withFrameNanos
                }
                if (now - lastNanos < minStepNs) return@withFrameNanos
                val dt = ((now - lastNanos) / 16_666_667f).coerceIn(0.2f, 3f)
                lastNanos = now
                if (playing) {
                    stepParticles(particles, effectId, dt)
                    tick += dt
                }
            }
        }
    }

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f) return@Canvas
        // Read tick so Compose invalidates the draw pass without allocating per frame.
        val t = tick
        when (effectId) {
            "sakura" -> drawSakura(particles, w, h)
            "fireflies" -> drawFireflies(particles, w, h)
            "rain" -> drawRain(particles, w, h)
            "stars" -> drawStars(particles, w, h, t)
            "sunbeams" -> drawSunbeams(particles, w, h, t)
            "bokeh" -> drawBokeh(particles, w, h, accent)
        }
    }
}

private fun createParticles(effectId: String, lite: Boolean): Array<FxParticle> {
    val baseCount = when (effectId) {
        "sakura" -> 22
        "fireflies" -> 24
        "rain" -> 52
        "stars" -> 48
        "sunbeams" -> 5
        "bokeh" -> 14
        else -> 0
    }
    val count = if (lite) (baseCount * 0.45f).toInt().coerceAtLeast(3) else baseCount
    val rnd = Random(effectId.hashCode())
    return Array(count) {
        when (effectId) {
            "sakura" -> FxParticle(
                x = rnd.nextFloat(), y = rnd.nextFloat(),
                r = 4.5f + rnd.nextFloat() * 5.5f,
                vx = 0.0012f + rnd.nextFloat() * 0.0018f,
                vy = 0.0015f + rnd.nextFloat() * 0.0022f,
                phase = rnd.nextFloat() * (2f * PI).toFloat(),
                rot = rnd.nextFloat() * 360f,
                vrot = (rnd.nextFloat() - 0.5f) * 2.2f,
                alpha = 0.35f + rnd.nextFloat() * 0.55f,
                len = 0f,
            )
            "fireflies" -> FxParticle(
                x = rnd.nextFloat(), y = rnd.nextFloat(),
                r = 2.5f + rnd.nextFloat() * 3.5f,
                vx = (rnd.nextFloat() - 0.5f) * 0.0012f,
                vy = -0.0005f - rnd.nextFloat() * 0.0010f,
                phase = rnd.nextFloat() * (2f * PI).toFloat(),
                rot = 0f, vrot = 0f,
                alpha = 0.35f + rnd.nextFloat() * 0.6f,
                len = 0f,
            )
            "rain" -> FxParticle(
                x = rnd.nextFloat(), y = rnd.nextFloat(),
                r = 1.2f,
                vx = -0.004f - rnd.nextFloat() * 0.002f,
                vy = 0.018f + rnd.nextFloat() * 0.012f,
                phase = 0f, rot = 0f, vrot = 0f,
                alpha = 0.16f + rnd.nextFloat() * 0.32f,
                len = 16f + rnd.nextFloat() * 24f,
            )
            "stars" -> FxParticle(
                x = rnd.nextFloat(), y = rnd.nextFloat() * 0.85f,
                r = 1.0f + rnd.nextFloat() * 2.1f,
                vx = 0f, vy = 0f,
                phase = rnd.nextFloat() * (2f * PI).toFloat(),
                rot = 0f, vrot = 0f,
                alpha = 0.25f + rnd.nextFloat() * 0.7f,
                len = 0f,
            )
            "sunbeams" -> FxParticle(
                x = it / count.coerceAtLeast(1).toFloat(), y = 0f,
                r = 0f, vx = 0f, vy = 0f,
                phase = rnd.nextFloat() * (2f * PI).toFloat(),
                rot = 0f, vrot = 0f,
                alpha = 0.08f + rnd.nextFloat() * 0.08f,
                len = 0f,
            )
            else -> FxParticle(
                x = rnd.nextFloat(), y = rnd.nextFloat(),
                r = 16f + rnd.nextFloat() * 34f,
                vx = (rnd.nextFloat() - 0.5f) * 0.0008f,
                vy = -0.0004f - rnd.nextFloat() * 0.0007f,
                phase = rnd.nextFloat() * (2f * PI).toFloat(),
                rot = 0f, vrot = 0f,
                alpha = 0.10f + rnd.nextFloat() * 0.18f,
                len = 0f,
            )
        }
    }
}

private fun stepParticles(particles: Array<FxParticle>, effectId: String, dt: Float) {
    for (p in particles) {
        p.phase += 0.032f * dt
        p.rot += p.vrot * dt
        when (effectId) {
            "sakura" -> {
                p.x += (p.vx + sin(p.phase) * 0.0011f) * dt
                p.y += p.vy * dt
            }
            "fireflies" -> {
                p.x += (p.vx + sin(p.phase * 0.7f) * 0.0009f) * dt
                p.y += (p.vy + cos(p.phase * 0.5f) * 0.0004f) * dt
            }
            "rain" -> {
                p.x += p.vx * dt
                p.y += p.vy * dt
            }
            "bokeh" -> {
                p.x += p.vx * dt
                p.y += p.vy * dt
            }
        }
        if (p.y > 1.08f) p.y = -0.06f
        if (p.y < -0.08f) p.y = 1.06f
        if (p.x > 1.08f) p.x = -0.06f
        if (p.x < -0.08f) p.x = 1.06f
    }
}

private fun DrawScope.drawSakura(particles: Array<FxParticle>, w: Float, h: Float) {
    for (p in particles) {
        val cx = p.x * w
        val cy = p.y * h
        val rad = p.r * density * 0.85f
        rotate(degrees = p.rot, pivot = Offset(cx, cy)) {
            drawOval(
                color = Color(0xFFFFC1DA).copy(alpha = p.alpha * 0.88f),
                topLeft = Offset(cx - rad, cy - rad * 0.56f),
                size = Size(rad * 2f, rad * 1.12f),
            )
            drawOval(
                color = Color(0xFFFFE6F0).copy(alpha = p.alpha * 0.7f),
                topLeft = Offset(cx - rad * 0.55f, cy - rad * 0.34f),
                size = Size(rad * 0.9f, rad * 0.45f),
            )
        }
    }
}

private fun DrawScope.drawFireflies(particles: Array<FxParticle>, w: Float, h: Float) {
    for (p in particles) {
        val cx = p.x * w
        val cy = p.y * h
        val pulse = 0.28f + 0.72f * (0.5f + 0.5f * sin(p.phase * 1.4f))
        val glowR = p.r * 5.2f * density * 0.7f
        val center = Offset(cx, cy)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFFFFF5B0).copy(alpha = p.alpha * pulse),
                    Color(0xFFFBBF24).copy(alpha = p.alpha * pulse * 0.5f),
                    Color.Transparent,
                ),
                center = center,
                radius = glowR,
            ),
            radius = glowR,
            center = center,
        )
    }
}

private fun DrawScope.drawRain(particles: Array<FxParticle>, w: Float, h: Float) {
    for (p in particles) {
        val sx = p.x * w
        val sy = p.y * h
        val len = p.len * density * 0.65f
        drawLine(
            color = Color(0xFFD2E8FF).copy(alpha = p.alpha),
            start = Offset(sx, sy),
            end = Offset(sx - len * 0.22f, sy + len),
            strokeWidth = 1.1f * density * 0.65f,
        )
    }
}

private fun DrawScope.drawStars(particles: Array<FxParticle>, w: Float, h: Float, t: Float) {
    for (p in particles) {
        val tw = 0.22f + 0.78f * (0.5f + 0.5f * sin(p.phase * 1.5f))
        drawCircle(
            color = Color(0xFFFFFAF0).copy(alpha = p.alpha * tw),
            radius = p.r * density * 0.65f,
            center = Offset(p.x * w, p.y * h),
        )
    }
    // Periodic diagonal shooting star every ~240 frames
    val cycle = t % 240f
    if (cycle < 34f) {
        val u = cycle / 34f
        val alpha = sin(u * PI).toFloat() * 0.9f
        val sx = w * (0.12f + 0.68f * u)
        val sy = h * (0.08f + 0.30f * u)
        val tailX = sx - 58f * density * 0.7f
        val tailY = sy - 28f * density * 0.7f
        drawLine(
            brush = Brush.linearGradient(
                colors = listOf(Color.White.copy(alpha = alpha), Color.Transparent),
                start = Offset(sx, sy),
                end = Offset(tailX, tailY),
            ),
            start = Offset(sx, sy),
            end = Offset(tailX, tailY),
            strokeWidth = 2.0f * density * 0.7f,
        )
    }
}

private fun DrawScope.drawSunbeams(particles: Array<FxParticle>, w: Float, h: Float, t: Float) {
    val path = Path()
    for (p in particles) {
        val sway = sin(t * 0.015f + p.phase) * w * 0.09f
        val x0 = p.x * w + sway
        val a = p.alpha * (0.7f + 0.35f * sin(t * 0.022f + p.phase))
        path.reset()
        path.moveTo(x0 - w * 0.06f, 0f)
        path.lineTo(x0 + w * 0.14f, 0f)
        path.lineTo(x0 + w * 0.52f, h)
        path.lineTo(x0 + w * 0.24f, h)
        path.close()
        drawPath(
            path = path,
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFFFFF4C8).copy(alpha = a * 1.45f),
                    Color(0xFFFFE0A0).copy(alpha = a * 0.65f),
                    Color.Transparent,
                ),
                start = Offset(x0, 0f),
                end = Offset(x0 + w * 0.25f, h),
            ),
        )
    }
}

private fun DrawScope.drawBokeh(particles: Array<FxParticle>, w: Float, h: Float, accent: Color) {
    for (p in particles) {
        val center = Offset(p.x * w, p.y * h)
        val rad = p.r * density * 0.65f
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = p.alpha * 0.65f),
                    accent.copy(alpha = p.alpha * 0.48f),
                    Color.Transparent,
                ),
                center = center,
                radius = rad,
            ),
            radius = rad,
            center = center,
        )
    }
}
