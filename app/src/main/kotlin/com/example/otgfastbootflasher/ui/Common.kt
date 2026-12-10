package com.example.otgfastbootflasher.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
fun ScreenTitle(text: String) {
    val scheme = MaterialTheme.colorScheme
    val fx = LocalFxEnabled.current
    // A short gradient rule under the title draws itself in from the left each time a screen opens.
    val grow = remember { Animatable(if (fx) 0f else 1f) }
    LaunchedEffect(fx) {
        if (fx) grow.animateTo(1f, tween(durationMillis = 520, easing = FastOutSlowInEasing)) else grow.snapTo(1f)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text,
            style = MaterialTheme.typography.headlineSmall,
            letterSpacing = 0.3.sp,
            modifier = Modifier.semantics { heading() },
        )
        Box(
            Modifier
                .width(56.dp)
                .height(3.dp)
                .graphicsLayer {
                    scaleX = grow.value
                    transformOrigin = TransformOrigin(0f, 0.5f)
                }
                .clip(RoundedCornerShape(50))
                .background(Brush.horizontalGradient(listOf(scheme.primary, scheme.tertiary))),
        )
    }
}

/** [highlight] tints the card with the theme's primary container (it follows the wallpaper colours). */
@Composable
fun SectionCard(title: String, modifier: Modifier = Modifier, highlight: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val container: Color by animateColorAsState(
        targetValue = if (highlight) scheme.primaryContainer else scheme.surfaceVariant,
        animationSpec = tween(durationMillis = 320),
        label = "cardContainer",
    )
    val onContainer: Color by animateColorAsState(
        targetValue = if (highlight) scheme.onPrimaryContainer else scheme.onSurfaceVariant,
        animationSpec = tween(durationMillis = 320),
        label = "cardContent",
    )
    // Hairline gradient edge: brighter and more colourful on a highlighted card.
    val edge: Float by animateFloatAsState(
        targetValue = if (highlight) 1f else 0f,
        animationSpec = tween(durationMillis = 320),
        label = "cardEdge",
    )
    val border = BorderStroke(
        1.dp,
        Brush.linearGradient(
            listOf(
                scheme.primary.copy(alpha = 0.30f + 0.45f * edge),
                scheme.tertiary.copy(alpha = 0.10f + 0.40f * edge),
            ),
        ),
    )
    val fx = LocalFxEnabled.current
    val tick = remember { Animatable(if (fx) 0f else 1f) }
    LaunchedEffect(fx) {
        if (fx) tick.animateTo(1f, tween(durationMillis = 480, easing = FastOutSlowInEasing)) else tick.snapTo(1f)
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
        shape = RoundedCornerShape(20.dp),
        border = border,
        colors = CardDefaults.cardColors(containerColor = container, contentColor = onContainer),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .size(width = 3.dp, height = 16.dp)
                        .graphicsLayer { scaleY = tick.value }
                        .clip(RoundedCornerShape(50))
                        .background(Brush.verticalGradient(listOf(scheme.primary, scheme.tertiary))),
                )
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    letterSpacing = 0.2.sp,
                    modifier = Modifier.semantics { heading() },
                )
            }
            content()
        }
    }
}

@Composable
fun KeyValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = LocalContentColor.current, modifier = Modifier.padding(end = 4.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun StatusPill(text: String, tone: Tone, live: Boolean = false) {
    val (container, content) = toneColors(tone)
    val animContainer by animateColorAsState(
        targetValue = container,
        animationSpec = tween(durationMillis = 280),
        label = "pillContainer",
    )
    val animContent by animateColorAsState(
        targetValue = content,
        animationSpec = tween(durationMillis = 280),
        label = "pillContent",
    )
    Surface(color = animContainer, contentColor = animContent, shape = RoundedCornerShape(50)) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (live) {
                val pulse = rememberInfiniteTransition(label = "liveDot")
                val dotAlpha by pulse.animateFloat(
                    initialValue = 0.35f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "dotAlpha",
                )
                val dotScale by pulse.animateFloat(
                    initialValue = 0.8f,
                    targetValue = 1.15f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 850, easing = FastOutSlowInEasing),
                        repeatMode = RepeatMode.Reverse,
                    ),
                    label = "dotScale",
                )
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .graphicsLayer {
                            alpha = dotAlpha
                            scaleX = dotScale
                            scaleY = dotScale
                        }
                        .background(animContent, CircleShape),
                )
            }
            AnimatedContent(
                targetState = text,
                transitionSpec = {
                    (fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.96f)) togetherWith
                        fadeOut(tween(140))
                },
                label = "pillText",
            ) { label ->
                Text(label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun Notice(text: String, tone: Tone, modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) {
    val (container, content) = toneColors(tone)
    val animContainer by animateColorAsState(
        targetValue = container,
        animationSpec = tween(durationMillis = 260),
        label = "noticeContainer",
    )
    val animContent by animateColorAsState(
        targetValue = content,
        animationSpec = tween(durationMillis = 260),
        label = "noticeContent",
    )
    Surface(
        color = animContainer,
        contentColor = animContent,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
            ),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            if (onDismiss != null) TextButton(onClick = onDismiss) { Text("Dismiss") }
        }
    }
}

/** A destructive action button is visibly different from read-only ones. */
@Composable
fun DestructiveButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.96f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "destructiveScale",
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = Modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        },
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = MaterialTheme.colorScheme.surface,
        ),
    ) { Text(text) }
}


/**
 * Fades a block in and lifts it a few dp, [index] x 45 ms after it first appears. The block is laid out from the start,
 * so nothing below it jumps while it animates. Used for the card stack on the Dashboard.
 */
@Composable
fun StaggeredEntrance(index: Int, content: @Composable () -> Unit) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(index * 45L)
        progress.animateTo(1f, tween(durationMillis = 260, easing = FastOutSlowInEasing))
    }
    Box(
        Modifier.graphicsLayer {
            alpha = progress.value
            translationY = (1f - progress.value) * 20.dp.toPx()
        },
    ) { content() }
}

@Composable
fun SmoothProgressBar(progress: Float?, modifier: Modifier = Modifier) {
    if (progress != null) {
        val animated by animateFloatAsState(
            targetValue = progress.coerceIn(0f, 1f),
            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
            label = "smoothProgress",
        )
        GlowBar(animated, modifier)
    } else {
        GlowBar(null, modifier)
    }
}

@Composable
fun Mono(text: String) {
    Text(text, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
}

fun formatBytes(n: Long): String = when {
    n >= 1L shl 30 -> "%.2f GiB".format(n.toDouble() / (1L shl 30))
    n >= 1L shl 20 -> "%.1f MiB".format(n.toDouble() / (1L shl 20))
    n >= 1L shl 10 -> "%.1f KiB".format(n.toDouble() / (1L shl 10))
    else -> "$n B"
}

fun formatTime(epochMs: Long): String = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(epochMs))
