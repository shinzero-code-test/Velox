package com.exapps.velox.feature.equalizer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import com.exapps.velox.core.ui.theme.VeloxColors
import com.exapps.velox.core.ui.theme.VeloxShapes
import com.exapps.velox.core.ui.theme.accentColor
import com.exapps.velox.core.ui.theme.glassSurfaceColor

/**
 * One vertical EQ band (SCREEN_EQUALIZER.md §3): drag to move, fill is measured
 * from the 0dB midpoint like a hardware fader, accent-colored, 48dp wide
 * (the touch target; the visual track inside stays 8dp). Levels are in millibel.
 *
 * M-9: when [contentDescription] is supplied the control exposes
 * accessibility semantics — a band/level description, progress range
 * info, and raise/lower custom actions (1 dB steps, persisted via
 * [onDragFinished] exactly like a completed drag) — so TalkBack and
 * switch users can operate it without the drag gesture. Placeholder
 * sliders pass no description and get no semantics node.
 *
 * M10 (features review): the previous implementation reseeded `dragLevel`
 * from `levelMillibel` on every prop change, so the in-progress drag
 * snapped back to the parent's reported value when the audio-effects
 * controller published the optimistic update. We now remember the prop
 * value separately, track an `isDragging` flag, and only sync from the
 * prop when the user is not actively dragging.
 */
@Composable
internal fun VerticalBandSlider(
    levelMillibel: Int,
    minLevelMillibel: Int,
    maxLevelMillibel: Int,
    enabled: Boolean,
    onLevelChange: (Int) -> Unit,
    onDragFinished: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    increaseLabel: String? = null,
    decreaseLabel: String? = null,
) {
    val range = (maxLevelMillibel - minLevelMillibel).coerceAtLeast(1)
    var dragLevel by remember { mutableFloatStateOf(levelMillibel.toFloat()) }
    // M10: only re-seed dragLevel from the prop when the user is not
    // currently dragging, so an in-progress gesture is never undone by
    // a parent recomposition that arrives with the same logical value.
    var isDragging by remember { mutableStateOf(false) }
    LaunchedEffect(levelMillibel) {
        if (!isDragging) dragLevel = levelMillibel.toFloat()
    }
    // Composable-scoped so the Canvas draw lambda (a DrawScope, not a composable)
    // can use the live theme colors. Canvas's draw scope is not a composable
    // context, so both colors are hoisted here.
    val accent = accentColor()
    val trackColor = glassSurfaceColor(elevated = true)
    val fraction = ((dragLevel - minLevelMillibel) / range.toFloat()).coerceIn(0f, 1f)
    // Distinct name: inside semantics {} the receiver's own
    // contentDescription property would shadow the parameter.
    val bandDescription = contentDescription

    Box(
        modifier = modifier
            .width(48.dp)
            .fillMaxHeight()
            .clip(VeloxShapes.sm)
            .then(
                if (contentDescription == null) {
                    Modifier
                } else {
                    Modifier.semantics {
                        this.contentDescription = bandDescription.orEmpty()
                        progressBarRangeInfo = ProgressBarRangeInfo(
                            current = fraction,
                            range = 0f..1f,
                        )
                        if (!enabled) disabled()
                        if (increaseLabel != null && decreaseLabel != null) {
                            // 100 millibel = 1 dB per action step.
                            val step = 100f
                            fun steppedLevel(delta: Float): Boolean {
                                if (!enabled) return false
                                val next = (dragLevel + delta)
                                    .coerceIn(minLevelMillibel.toFloat(), maxLevelMillibel.toFloat())
                                if (next.toInt() == dragLevel.toInt()) return false
                                dragLevel = next
                                onLevelChange(next.toInt())
                                onDragFinished()
                                return true
                            }
                            customActions = listOf(
                                CustomAccessibilityAction(increaseLabel) { steppedLevel(step) },
                                CustomAccessibilityAction(decreaseLabel) { steppedLevel(-step) },
                            )
                        }
                    }
                },
            )
            .pointerInput(enabled, minLevelMillibel, maxLevelMillibel) {
                if (!enabled) return@pointerInput
                detectVerticalDragGestures(
                    onDragStart = {
                        isDragging = true
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        // Drag up = boost: invert the Y delta over the track height.
                        val fractionDelta = -dragAmount / size.height.toFloat()
                        dragLevel = (dragLevel + fractionDelta * range)
                            .coerceIn(minLevelMillibel.toFloat(), maxLevelMillibel.toFloat())
                        onLevelChange(dragLevel.toInt())
                    },
                    onDragEnd = {
                        isDragging = false
                        onDragFinished()
                    },
                    onDragCancel = {
                        isDragging = false
                        onDragFinished()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxHeight().padding(horizontal = 12.dp)) {
            val trackWidth = 8.dp.toPx()
            val midY = size.height / 2f
            val zeroDbY = midY

            // Full track
            drawRoundRect(
                color = trackColor,
                topLeft = Offset((size.width - trackWidth) / 2f, 0f),
                size = Size(trackWidth, size.height),
                cornerRadius = CornerRadius(trackWidth / 2f),
            )
            // 0dB reference line
            drawRoundRect(
                color = VeloxColors.OnSurfaceVariant.copy(alpha = 0.35f),
                topLeft = Offset(0f, zeroDbY - 1.dp.toPx() / 2f),
                size = Size(size.width, 1.dp.toPx()),
                cornerRadius = CornerRadius(1.dp.toPx() / 2f),
            )

            if (enabled) {
                val fraction = (dragLevel - minLevelMillibel) / range.toFloat()
                val thumbY = (1f - fraction) * size.height
                // Fill from the 0dB midpoint toward the thumb
                val fillTop = minOf(thumbY, zeroDbY)
                val fillHeight = maxOf(1f, abs(thumbY - zeroDbY))
                drawRoundRect(
                    color = accent,
                    topLeft = Offset((size.width - trackWidth) / 2f, fillTop),
                    size = Size(trackWidth, fillHeight),
                    cornerRadius = CornerRadius(trackWidth / 2f),
                )
                // Thumb
                val thumbRadius = 6.dp.toPx()
                drawCircle(
                    color = Color.White,
                    radius = thumbRadius,
                    center = Offset(size.width / 2f, thumbY),
                )
            }
        }
    }
}
