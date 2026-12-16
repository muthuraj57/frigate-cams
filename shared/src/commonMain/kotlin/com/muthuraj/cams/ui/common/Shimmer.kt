package com.muthuraj.cams.ui.common

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

/**
 * A light band sweeping across the element (skeleton placeholders while the first data loads).
 * [highlight]: the band's colour (keep it translucent; on dark video tiles use white).
 * The animation only redraws: no recomposition per frame.
 */
fun Modifier.shimmer(highlight: Color? = null): Modifier = composed {
    val band = highlight ?: MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    // a skeleton group shares one transition ([ShimmerGroup]); a lone element runs its own
    val progress = LocalShimmerProgress.current ?: rememberShimmerProgress()
    clipToBounds().drawWithContent {
        drawContent()
        val w = size.width
        val x = -w + 2 * w * progress.value // the band crosses from off the left edge to off the right
        drawRect(
            Brush.linearGradient(
                colors = listOf(Color.Transparent, band, Color.Transparent),
                start = Offset(x, 0f),
                end = Offset(x + w, size.height),
            ),
        )
    }
}

@Composable
private fun rememberShimmerProgress(): State<Float> {
    val transition = rememberInfiniteTransition(label = "shimmer")
    return transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_200, easing = LinearEasing), RepeatMode.Restart),
        label = "shimmer",
    )
}

private val LocalShimmerProgress = compositionLocalOf<State<Float>?> { null }

/** Every [shimmer] inside [content] uses one shared animation (a skeleton screen = one transition). */
@Composable
fun ShimmerGroup(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalShimmerProgress provides rememberShimmerProgress(), content = content)
}

/** A grey block that shimmers (skeleton building block). */
@Composable
fun SkeletonBlock(modifier: Modifier = Modifier) {
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest).shimmer())
}

/** Event card skeletons in the card grid's geometry ([minCellDp] as the grid's adaptive cells), [rows] rows. */
@Composable
fun SkeletonCardGrid(minCellDp: Int, modifier: Modifier = Modifier, rows: Int = 3) {
    ShimmerGroup { SkeletonCardGridBody(minCellDp, modifier, rows) }
}

@Composable
private fun SkeletonCardGridBody(minCellDp: Int, modifier: Modifier, rows: Int) {
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 8.dp).clearAndSetSemantics {}) {
        val gap = 6.dp
        val columns = (((maxWidth + gap) / (minCellDp.dp + gap)).toInt()).coerceAtLeast(1)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            SkeletonBlock(Modifier.padding(top = 12.dp, bottom = 6.dp).width(120.dp).height(18.dp))
            repeat(rows) {
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    repeat(columns) {
                        Column(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainer),
                        ) {
                            SkeletonBlock(Modifier.fillMaxWidth().aspectRatio(1f))
                            SkeletonBlock(Modifier.padding(start = 6.dp, top = 6.dp).fillMaxWidth(0.6f).height(14.dp))
                            SkeletonBlock(Modifier.padding(6.dp).fillMaxWidth(0.4f).height(12.dp))
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }
        }
    }
}
