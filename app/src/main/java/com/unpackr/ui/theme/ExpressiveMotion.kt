package com.unpackr.ui.theme

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

object ExpressiveMotion {
    val SpatialFast = spring<Float>(
        dampingRatio = 0.78f,
        stiffness = 700f
    )

    val SpatialDefault = spring<Float>(
        dampingRatio = 0.82f,
        stiffness = 400f
    )

    val SpatialOffset = spring<IntOffset>(
        dampingRatio = 0.84f,
        stiffness = 400f
    )

    val EffectsDefault = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 450f
    )
}

/**
 * Adds tactile Android 16 / Material 3 Expressive press spring feedback to interactive surfaces.
 */
fun Modifier.expressivePressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.97f
): Modifier = composed {
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed) pressedScale else 1f,
        animationSpec = ExpressiveMotion.SpatialFast,
        label = "expressive_press_scale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Wraps secondary screens or sub-tabs with native Android 14-16 finger-driven predictive back animations
 * (live scale, edge-aware horizontal shift, and dynamic corner rounding during gesture progress).
 */
@Composable
fun PredictiveBackContainer(
    enabled: Boolean = true,
    onBack: () -> Unit,
    content: @Composable () -> Unit
) {
    var rawProgress by remember { mutableFloatStateOf(0f) }
    var swipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }

    val animatedProgress by animateFloatAsState(
        targetValue = rawProgress,
        animationSpec = if (rawProgress == 0f) ExpressiveMotion.SpatialDefault else spring(stiffness = Spring.StiffnessHigh),
        label = "predictive_back_progress"
    )

    PredictiveBackHandler(enabled = enabled) { progressFlow: Flow<BackEventCompat> ->
        try {
            progressFlow.collect { backEvent ->
                rawProgress = backEvent.progress.coerceIn(0f, 1f)
                swipeEdge = backEvent.swipeEdge
            }
            rawProgress = 0f
            onBack()
        } catch (e: CancellationException) {
            rawProgress = 0f
            throw e
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                val p = animatedProgress
                if (p > 0.001f) {
                    val scale = 1f - (0.09f * p)
                    scaleX = scale
                    scaleY = scale
                    val dir = if (swipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
                    translationX = dir * 24.dp.toPx() * p
                    shape = RoundedCornerShape((28f * p).dp)
                    clip = true
                }
            }
    ) {
        content()
    }
}
