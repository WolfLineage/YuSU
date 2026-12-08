/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.component.material

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.core.content.edit
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.theme.FolkMotion
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Whether setting sliders expose discrete steps, which also draws the tick marks on their track.
 *
 * Playback and progress sliders ignore it: those values are a position in a file, not a setting.
 */
object SliderTrackConfig {

    private const val PREFS = "settings"
    private const val KEY = "discrete_slider"

    const val DEFAULT_STEPS = 19

    var isDiscrete: Boolean by mutableStateOf(true)
        private set

    val steps: Int
        get() = if (isDiscrete) DEFAULT_STEPS else 0

    fun setDiscreteSteps(discrete: Boolean) {
        if (isDiscrete == discrete) return
        isDiscrete = discrete
        ksuApp.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(KEY, discrete) }
    }

    fun load(context: Context) {
        isDiscrete = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)
    }
}

/**
 * Rounds [value] to the whole percent a percent slider's label shows, so the stored setting and the
 * label can never drift apart and a drag never writes float noise.
 */
fun snapToPercent(value: Float): Float = (value * 100f).roundToInt() / 100f

/**
 * Commits a [value] that has stopped changing, and flushes whatever is still pending on the way out.
 */
@Composable
fun SliderCommitEffect(value: Float, commit: () -> Unit) {
    // Both are re-read at call time: the effects below outlive the composition they were started in.
    val currentCommit by rememberUpdatedState(commit)
    val currentValue by rememberUpdatedState(value)
    var committed by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value == committed) return@LaunchedEffect
        delay(400)
        currentCommit()
        committed = value
    }
    DisposableEffect(Unit) {
        onDispose { if (currentValue != committed) currentCommit() }
    }
}

/**
 * Scale on press instead of a ripple. Pair it with `indication = null` on the clickable and the
 * same [MutableInteractionSource]; a press must still feel like something, so callers should also
 * fire a haptic.
 */
@Composable
fun Modifier.folkPressScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) FolkMotion.PressedScale else 1f,
        // Squeeze in fast so even a quick tap reads; release uses the spring.
        animationSpec = if (pressed && enabled) FolkMotion.PressDown else FolkMotion.PressScale,
        label = "folkPressScale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * A settings row with a slider.
 *
 * Pass [onValueChange] when the caller owns the value: the thumb, the label and the stored value
 * then come from one place and can never disagree, so a gesture that never reports its end cannot
 * leave a stale value behind. Callers that only want a commit-on-release value leave it unset and
 * keep the local slider state.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SegmentedSliderItem(
    icon: ImageVector? = null,
    title: String,
    summary: String? = null,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    valueText: (Float) -> String,
    colors: ListItemColors = defaultSegmentedColors(),
    enabled: Boolean = true,
    discreteSteps: Int = 19,
    onValueChange: ((Float) -> Unit)? = null,
    onValueChangeFinished: (Float) -> Unit,
) {
    val hoisted = onValueChange != null
    val steps = if (SliderTrackConfig.isDiscrete) discreteSteps else 0
    val sliderState = rememberSliderState(value = value, steps = steps, trackRange = valueRange)

    SegmentedListItem(
        enabled = enabled,
        colors = colors,
        headlineContent = { Text(title) },
        leadingContent = icon?.let { { Icon(it, title) } },
        trailingContent = { Text(valueText(if (hoisted) value else sliderState.value)) },
        supportingContent = {
            Column {
                summary?.let { Text(it) }
                if (hoisted) {
                    val state = remember(valueRange, steps) {
                        SliderState(value = value, steps = steps, trackRange = valueRange)
                    }
                    if (state.value != value) state.value = value
                    SliderCommitEffect(value) { onValueChangeFinished(state.value) }
                    Slider(
                        state = state,
                        onValueChange = onValueChange,
                        onValueChangeFinished = { onValueChangeFinished(state.value) },
                        enabled = enabled,
                        modifier = Modifier
                            .fillMaxWidth()
                            .pointerInput(title) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(
                                        requireUnconsumed = false,
                                        pass = PointerEventPass.Initial,
                                    )
                                    var dragged = false
                                    do {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                                            dragged = true
                                        }
                                        if (!change.pressed && !dragged) change.consume()
                                    } while (event.changes.any { it.pressed })
                                }
                            },
                    )
                } else {
                    Slider(
                        state = sliderState,
                        onValueChange = { sliderState.value = it },
                        onValueChangeFinished = { onValueChangeFinished(sliderState.value) },
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
    )
}
