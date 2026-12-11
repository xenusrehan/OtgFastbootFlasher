package com.example.otgfastbootflasher.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/*
 * Native Compose motion (1.7.0): the glyphs, the aurora background and the LED are drawn with Canvas, so they take their
 * colours from the theme and need no animation files or extra library.
 *
 * Every loop is driven by one State<Float> that is only READ inside the draw lambda, so a running animation redraws but
 * does not recompose. When [LocalFxEnabled] is false (only if Android's animations are turned off) the
 * loops do not run: glyphs show a still frame and the success / failure marks are drawn finished.
 */

private const val TAU = 6.2831855f

/** False only when Android's own animation scale is 0 ("Remove animations" / Developer options); there is no in-app switch. */
val LocalFxEnabled = compositionLocalOf { true }

/** Animations are always on, except when Android itself is set to no animations (read once when the app starts). */
@Composable
fun rememberFxEnabled(): Boolean {
    val context = LocalContext.current
    val systemAllows = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
    return systemAllows
}

/** A 0..1 saw-tooth with the given period, or a fixed mid-cycle value when effects are off. */
@Composable
private fun loopPhase(periodMs: Int, enabled: Boolean): State<Float> {
    return if (enabled) {
        rememberInfiniteTransition(label = "fxLoop").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = periodMs, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "fxPhase",
        )
    } else {
        remember { mutableStateOf(0.6f) }
    }
}

private fun lerpF(a: Float, b: Float, t: Float): Float = a + (b - a) * t
private fun lerpO(a: Offset, b: Offset, t: Float): Offset = Offset(lerpF(a.x, b.x, t), lerpF(a.y, b.y, t))
private fun unit(x: Float): Float = x.coerceIn(0f, 1f)

enum class Glyph { USB_SEARCHING, USB_LINKED, WORKING, DOWNLOADING, SUCCESS, FAILURE }

/**
 * Decorative status picture. The meaning is always also written out next to it (status pill / text), so it has no
 * accessibility description of its own. Replaces the Lottie animations.
 */
@Composable
fun StatusGlyph(kind: Glyph, modifier: Modifier = Modifier.size(64.dp)) {
    val fx = LocalFxEnabled.current
    when (kind) {
        Glyph.USB_SEARCHING -> SearchingGlyph(modifier, fx)
        Glyph.USB_LINKED -> LinkedGlyph(modifier, fx)
        Glyph.WORKING -> WorkingGlyph(modifier, fx)
        Glyph.DOWNLOADING -> DownloadGlyph(modifier, fx)
        Glyph.SUCCESS -> ResultGlyph(modifier, fx, success = true)
        Glyph.FAILURE -> ResultGlyph(modifier, fx, success = false)
    }
}

/** Waiting for a cable: radar rings spread out from a small core. */
@Composable
private fun SearchingGlyph(modifier: Modifier, fx: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    val phase = loopPhase(2600, fx)
    Canvas(modifier) {
        val c = center
        val r = size.minDimension / 2f
        val t = phase.value
        for (i in 0..2) {
            val p = (t + i / 3f) % 1f
            drawCircle(
                color = color.copy(alpha = (1f - p) * 0.6f),
                radius = r * (0.26f + 0.72f * p),
                center = c,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
        drawCircle(color = color, radius = r * 0.2f, center = c)
    }
}

/** Linked: steady ring, breathing glow and one dot circling the ring. Uses the fixed "OK" green, like the status pill. */
@Composable
private fun LinkedGlyph(modifier: Modifier, fx: Boolean) {
    val color = toneColors(Tone.OK).second
    val phase = loopPhase(3200, fx)
    Canvas(modifier) {
        val c = center
        val r = size.minDimension / 2f
        val t = phase.value
        val breathe = 0.5f + 0.5f * sin(t * TAU)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(color.copy(alpha = 0.12f + 0.24f * breathe), Color.Transparent),
                center = c,
                radius = r,
            ),
            radius = r,
            center = c,
        )
        val ringR = r * 0.62f
        drawCircle(color = color, radius = ringR, center = c, style = Stroke(width = 2.5.dp.toPx()))
        drawCircle(color = color, radius = r * 0.3f, center = c)
        val a = t * TAU
        drawCircle(
            color = color,
            radius = 3.dp.toPx(),
            center = Offset(c.x + cos(a) * ringR, c.y + sin(a) * ringR),
        )
    }
}

/** Flashing / running: two counter-rotating arcs around a pulsing chip. Uses the fixed "in progress" amber. */
@Composable
private fun WorkingGlyph(modifier: Modifier, fx: Boolean) {
    val color = toneColors(Tone.WARN).second
    val spinA = loopPhase(1700, fx)
    val spinB = loopPhase(2900, fx)
    Canvas(modifier) {
        val c = center
        val r = size.minDimension / 2f
        val stroke = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        val outer = r * 0.9f
        val inner = r * 0.66f
        drawCircle(color = color.copy(alpha = 0.16f), radius = outer, center = c, style = Stroke(width = 1.5.dp.toPx()))
        drawCircle(color = color.copy(alpha = 0.16f), radius = inner, center = c, style = Stroke(width = 1.5.dp.toPx()))
        drawArc(
            color = color,
            startAngle = spinA.value * 360f,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(c.x - outer, c.y - outer),
            size = Size(outer * 2f, outer * 2f),
            style = stroke,
        )
        drawArc(
            color = color.copy(alpha = 0.7f),
            startAngle = -spinB.value * 360f,
            sweepAngle = 80f,
            useCenter = false,
            topLeft = Offset(c.x - inner, c.y - inner),
            size = Size(inner * 2f, inner * 2f),
            style = stroke,
        )
        val pulse = 0.5f + 0.5f * sin(spinA.value * TAU)
        val side = r * (0.42f + 0.06f * pulse)
        drawRoundRect(
            color = color.copy(alpha = 0.25f + 0.25f * pulse),
            topLeft = Offset(c.x - side / 2f, c.y - side / 2f),
            size = Size(side, side),
            cornerRadius = CornerRadius(side * 0.22f),
        )
        drawRoundRect(
            color = color,
            topLeft = Offset(c.x - side / 2f, c.y - side / 2f),
            size = Size(side, side),
            cornerRadius = CornerRadius(side * 0.22f),
            style = Stroke(width = 2.dp.toPx()),
        )
    }
}

/** Downloading: an arrow that keeps dropping into a tray. */
@Composable
private fun DownloadGlyph(modifier: Modifier, fx: Boolean) {
    val color = toneColors(Tone.WARN).second
    val phase = loopPhase(1500, fx)
    Canvas(modifier) {
        val c = center
        val r = size.minDimension / 2f
        val w = 2.5.dp.toPx()
        drawCircle(color = color.copy(alpha = 0.2f), radius = r * 0.9f, center = c, style = Stroke(width = 1.5.dp.toPx()))
        val t = phase.value
        val dy = (t - 0.5f) * r * 0.5f
        val fade = sin(t * PI.toFloat())
        val top = Offset(c.x, c.y - r * 0.38f + dy)
        val tip = Offset(c.x, c.y + r * 0.18f + dy)
        val arrow = color.copy(alpha = 0.25f + 0.75f * fade)
        drawLine(arrow, top, tip, strokeWidth = w, cap = StrokeCap.Round)
        drawLine(arrow, tip, Offset(tip.x - r * 0.24f, tip.y - r * 0.24f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(arrow, tip, Offset(tip.x + r * 0.24f, tip.y - r * 0.24f), strokeWidth = w, cap = StrokeCap.Round)
        drawLine(
            color,
            Offset(c.x - r * 0.38f, c.y + r * 0.5f),
            Offset(c.x + r * 0.38f, c.y + r * 0.5f),
            strokeWidth = w,
            cap = StrokeCap.Round,
        )
    }
}

/**
 * Plays once when it first appears: the ring draws itself, then the tick (or cross) is drawn, then a faint ripple
 * leaves the ring. The cross also gives one short sideways shake. Finished at once when effects are off.
 */
@Composable
private fun ResultGlyph(modifier: Modifier, fx: Boolean, success: Boolean) {
    val color = toneColors(if (success) Tone.OK else Tone.BAD).second
    val progress = remember { Animatable(if (fx) 0f else 1f) }
    LaunchedEffect(fx) {
        if (fx) progress.animateTo(1f, tween(durationMillis = 900, easing = LinearEasing)) else progress.snapTo(1f)
    }
    Canvas(modifier) {
        val c = center
        val r = size.minDimension / 2f
        val p = progress.value
        val w = 3.dp.toPx()
        val ringT = unit(p / 0.5f)
        val markT = unit((p - 0.45f) / 0.4f)
        val rippleT = unit((p - 0.6f) / 0.4f)
        val ringR = r * 0.8f

        drawCircle(color = color.copy(alpha = 0.12f * ringT), radius = ringR, center = c)
        drawArc(
            color = color,
            startAngle = -90f,
            sweepAngle = 360f * ringT,
            useCenter = false,
            topLeft = Offset(c.x - ringR, c.y - ringR),
            size = Size(ringR * 2f, ringR * 2f),
            style = Stroke(width = w, cap = StrokeCap.Round),
        )
        if (rippleT > 0f && rippleT < 1f) {
            drawCircle(
                color = color.copy(alpha = 0.35f * (1f - rippleT)),
                radius = ringR + r * 0.2f * rippleT,
                center = c,
                style = Stroke(width = 2.dp.toPx()),
            )
        }
        if (success) {
            val a = Offset(c.x - r * 0.32f, c.y + r * 0.02f)
            val b = Offset(c.x - r * 0.08f, c.y + r * 0.28f)
            val d = Offset(c.x + r * 0.36f, c.y - r * 0.24f)
            val first = unit(markT / 0.4f)
            val second = unit((markT - 0.4f) / 0.6f)
            if (first > 0f) drawLine(color, a, lerpO(a, b, first), strokeWidth = w, cap = StrokeCap.Round)
            if (second > 0f) drawLine(color, b, lerpO(b, d, second), strokeWidth = w, cap = StrokeCap.Round)
        } else {
            val shake = if (markT > 0f) sin(markT * 3f * TAU) * (1f - markT) * r * 0.07f else 0f
            val cx = c.x + shake
            val k = r * 0.3f
            val first = unit(markT / 0.5f)
            val second = unit((markT - 0.5f) / 0.5f)
            if (first > 0f) {
                drawLine(
                    color,
                    Offset(cx - k, c.y - k),
                    lerpO(Offset(cx - k, c.y - k), Offset(cx + k, c.y + k), first),
                    strokeWidth = w,
                    cap = StrokeCap.Round,
                )
            }
            if (second > 0f) {
                drawLine(
                    color,
                    Offset(cx + k, c.y - k),
                    lerpO(Offset(cx + k, c.y - k), Offset(cx - k, c.y + k), second),
                    strokeWidth = w,
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * Very faint, slow-moving colour wash behind the whole app, from the theme's primary and tertiary colours. The two
 * blobs are at most 22% and 16% opaque, so text on the plain background keeps its contrast (checked: with the built-in palette the
 * worst case, both blobs overlapping, is 7.3:1 against a 4.5:1 minimum). Cards are opaque and sit on top of it.
 */
@Composable
fun AuroraLayer(modifier: Modifier = Modifier) {
    val fx = LocalFxEnabled.current
    val first = MaterialTheme.colorScheme.primary
    val second = MaterialTheme.colorScheme.tertiary
    val phase = loopPhase(45000, fx)
    Canvas(modifier.fillMaxSize()) {
        val t = phase.value * TAU
        val w = size.width
        val h = size.height
        val reach = max(w, h) * 0.6f
        val c1 = Offset(w * (0.18f + 0.12f * cos(t)), h * (0.12f + 0.10f * sin(t)))
        val c2 = Offset(w * (0.86f - 0.12f * sin(t)), h * (0.88f - 0.10f * cos(t)))
        drawRect(brush = Brush.radialGradient(listOf(first.copy(alpha = 0.22f), Color.Transparent), center = c1, radius = reach))
        drawRect(brush = Brush.radialGradient(listOf(second.copy(alpha = 0.16f), Color.Transparent), center = c2, radius = reach))
    }
}

/** Small status light. [active] makes the halo breathe; the colour is the fixed tone colour, never the wallpaper. */
@Composable
fun StatusLed(tone: Tone, active: Boolean, modifier: Modifier = Modifier, diameter: Dp = 14.dp) {
    val fx = LocalFxEnabled.current
    val color = if (tone == Tone.NEUTRAL) MaterialTheme.colorScheme.outline else toneColors(tone).second
    val phase = loopPhase(1800, fx && active)
    Canvas(modifier.size(diameter)) {
        val c = center
        val r = min(size.width, size.height) / 2f
        if (active) {
            val breathe = 0.5f + 0.5f * sin(phase.value * TAU)
            drawCircle(color = color.copy(alpha = 0.15f + 0.3f * breathe), radius = r, center = c)
        }
        drawCircle(color = color, radius = r * 0.5f, center = c)
    }
}

/** Progress bar with a gradient fill and a light sheen moving along it; an unknown amount shows a gliding segment. */
@Composable
fun GlowBar(fraction: Float?, modifier: Modifier = Modifier, height: Dp = 8.dp) {
    val fx = LocalFxEnabled.current
    val scheme = MaterialTheme.colorScheme
    val track = LocalContentColor.current.copy(alpha = 0.16f)
    val brush = Brush.horizontalGradient(listOf(scheme.primary, scheme.tertiary))
    val phase = loopPhase(if (fraction == null) 1400 else 1800, fx)
    val shown = fraction?.coerceIn(0f, 1f)
    Canvas(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(50))
            .semantics {
                progressBarRangeInfo = if (shown != null) ProgressBarRangeInfo(shown, 0f..1f) else ProgressBarRangeInfo.Indeterminate
            },
    ) {
        val w = size.width
        val h = size.height
        val round = CornerRadius(h / 2f)
        drawRoundRect(color = track, cornerRadius = round)
        if (shown != null) {
            val fillW = w * shown
            if (fillW > 0f) {
                drawRoundRect(brush = brush, size = Size(max(fillW, h), h), cornerRadius = round)
                val band = max(h * 4f, fillW * 0.25f)
                val x = lerpF(-band, fillW, phase.value)
                val x0 = max(0f, x)
                val x1 = min(fillW, x + band)
                if (fx && x1 > x0) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            colors = listOf(Color.Transparent, Color.White.copy(alpha = 0.4f), Color.Transparent),
                            startX = x0,
                            endX = x1,
                        ),
                        topLeft = Offset(x0, 0f),
                        size = Size(x1 - x0, h),
                        cornerRadius = round,
                    )
                }
            }
        } else {
            val seg = w * 0.35f
            val x = lerpF(-seg, w, phase.value)
            val left = max(0f, x)
            val right = min(w, x + seg)
            if (right > left) {
                drawRoundRect(brush = brush, topLeft = Offset(left, 0f), size = Size(right - left, h), cornerRadius = round)
            }
        }
    }
}
