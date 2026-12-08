// Adapted from compose-miuix-ui example (IosLiquidGlassNavigationBar) — Apache 2.0.

package com.vorthas.yusu.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceIn
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.launch
import com.vorthas.yusu.ui.component.liquid.InnerShadow
import com.vorthas.yusu.ui.component.liquid.innerShadow
import com.vorthas.yusu.ui.component.liquid.lens
import com.vorthas.yusu.ui.component.liquid.vibrancy
import com.vorthas.yusu.ui.component.miuix.animation.DampedDragAnimation
import com.vorthas.yusu.ui.component.miuix.animation.InteractiveHighlight
import com.vorthas.yusu.ui.theme.isInDarkTheme
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.blur
import com.vorthas.yusu.ui.component.liquid.rememberCombinedBackdrop
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.EdgeLightSource
import top.yukonga.miuix.kmp.material.EdgePeak
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.drawEdgeStroke
import top.yukonga.miuix.kmp.material.sensor.rememberDeviceTilt
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

val LocalFloatingBottomBarTabScale = staticCompositionLocalOf { { 1f } }

private val iosIndicatorSpecular = EdgeStroke(
    width = 1.dp,
    bevel = 2.dp,
    color = Color.White.copy(alpha = 0.12f),
    primary = EdgeLightSource(0.5f, -0.3f, -0.05f),
    secondary = EdgeLightSource(0.5f, 0.8f, -0.5f, intensity = 0.4f),
    peak = EdgePeak.Dual,
)

// The reference point used by the EdgeStroke shader.
private const val LIGHT_REF_X = 0.5f
private const val LIGHT_REF_Y = 0.7f
private const val GRAVITY_DIR_THRESHOLD_SQ = 0.01f // |g_xy| > 0.1, ≈ 6° tilt
private const val GRAVITY_ANGLE_STEP_RAD = (3.0 * PI / 180.0).toFloat()

// Baseline proportions measured in the reference state: file manager + terminal both
// enabled (six destinations). The pill is 80x77dp inside a 56dp shell with 4dp insets,
// drawn at 0.625 scale while idle. The shell width is fixed by the parent, so one
// reference tab is 1/6 of its content width: pill width / reference tab width = 80dp.
// Keeping that ratio means the pill (both idle and pressed) grows with each tab that
// disappears instead of staying at a hard-coded width.
private const val CAPSULE_REFERENCE_TABS_COUNT = 6
private const val CAPSULE_BAR_HEIGHT_DP = 56f
private const val CAPSULE_BAR_PADDING_DP = 4f
private const val CAPSULE_REFERENCE_PILL_WIDTH_DP = 80f
private const val CAPSULE_REFERENCE_PILL_HEIGHT_DP = 77f
private const val CAPSULE_REFERENCE_IDLE_SCALE = 0.625f

private data class CapsuleStyle(
    val barHeight: Dp,
    val barPadding: Dp,
    val pillWidth: Dp,
    val pillHeight: Dp,
    val pillHalfWidthPx: Float,
    val idleScale: Float,
)

/** Tracks gravity for the rim's primary light with a clockwise offset. */
@Composable
private fun rememberQuantizedGravityAngle(): State<Float> {
    val tiltState = rememberDeviceTilt()
    return remember(tiltState) {
        derivedStateOf {
            val tilt = tiltState.value
            val magnitudeSquared = tilt.gravityX * tilt.gravityX + tilt.gravityY * tilt.gravityY
            if (magnitudeSquared > GRAVITY_DIR_THRESHOLD_SQ) {
                (atan2(tilt.gravityY, tilt.gravityX) / GRAVITY_ANGLE_STEP_RAD).roundToInt() * GRAVITY_ANGLE_STEP_RAD
            } else {
                (-PI / 2).toFloat()
            }
        }
    }
}

@Composable
private fun rememberGravityRotatedHighlight(
    base: EdgeStroke,
    extraDegrees: Float,
): State<EdgeStroke> {
    val angle = rememberQuantizedGravityAngle()
    return remember(angle, base, extraDegrees) {
        derivedStateOf {
            val rad = angle.value + (extraDegrees * PI / 180.0).toFloat()
            base.copy(primary = base.primary.copy(x = LIGHT_REF_X + cos(rad), y = LIGHT_REF_Y + sin(rad)))
        }
    }
}

@Composable
fun RowScope.FloatingBottomBarItem(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val scale = LocalFloatingBottomBarTabScale.current
    Column(
        modifier
            .semantics(mergeDescendants = true) {
                this.selected = selected
                role = Role.Tab
                onClick {
                    onClick()
                    true
                }
            }
            .onKeyEvent { event ->
                val activationKey = event.key == Key.Enter ||
                        event.key == Key.NumPadEnter || event.key == Key.Spacebar
                if (activationKey) {
                    if (event.type == KeyEventType.KeyUp) onClick()
                    true
                } else false
            }
            .focusable()
            .fillMaxHeight()
            .weight(1f)
            .graphicsLayer {
                val scale = scale()
                scaleX = scale
                scaleY = scale
            },
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content
    )
}

@Composable
fun FloatingBottomBar(
    modifier: Modifier = Modifier,
    selectedIndex: Int,
    onSelected: (index: Int) -> Unit,
    backdrop: Backdrop,
    tabsCount: Int,
    isBlurEnabled: Boolean = true,
    content: @Composable RowScope.((Int) -> Unit) -> Unit
) {
    val isInDark = isInDarkTheme()
    val pillShape = remember { CircleShape }
    val accentColor = MiuixTheme.colorScheme.primary
    val tabContentColor = MiuixTheme.colorScheme.onSurface
    val wallpaperTokens = LocalFolkWallpaperTokens.current
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val containerColor = when {
        wallpaperTokens != null && isBlurEnabled ->
            surfaceContainer.copy(alpha = (0.20f + 0.25f * wallpaperTokens.group.alpha).coerceIn(0.20f, 0.45f))
        wallpaperTokens != null ->
            wallpaperTokens.chrome.tint.copy(alpha = wallpaperTokens.chrome.alpha.coerceAtLeast(0.55f))
        isBlurEnabled -> surfaceContainer.copy(0.4f)
        else -> surfaceContainer
    }

    val density = LocalDensity.current
    // Recomputed on every capsule rebuild (tab count / density change). The shell
    // width does not change: one reference tab is 1/6 of its content width, so the
    // recorded pill/tab ratio makes the pill width scale as 6 / tabsCount. Both the
    // idle pill and the pressed pill use this width, so a long press changes width
    // only through the same ratio-driven geometry instead of a fixed 80dp layout.
    val capsuleStyle = remember(tabsCount, density) {
        val barHeight = CAPSULE_BAR_HEIGHT_DP.dp
        val barPadding = CAPSULE_BAR_PADDING_DP.dp
        val pillHeight = barHeight * (CAPSULE_REFERENCE_PILL_HEIGHT_DP / CAPSULE_BAR_HEIGHT_DP)
        val pillWidth = barHeight *
            (CAPSULE_REFERENCE_PILL_WIDTH_DP / CAPSULE_BAR_HEIGHT_DP) *
            (CAPSULE_REFERENCE_TABS_COUNT.toFloat() / tabsCount.coerceAtLeast(1))
        CapsuleStyle(
            barHeight = barHeight,
            barPadding = barPadding,
            pillWidth = pillWidth,
            pillHeight = pillHeight,
            pillHalfWidthPx = with(density) { (pillWidth / 2).toPx() },
            idleScale = CAPSULE_REFERENCE_IDLE_SCALE,
        )
    }
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val tabsBackdrop = rememberLayerBackdrop()
    val animationScope = rememberCoroutineScope()

    var tabWidthPx by remember { mutableFloatStateOf(0f) }
    var totalWidthPx by remember { mutableFloatStateOf(0f) }

    val offsetAnimation = remember { Animatable(0f) }
    val rubberBandPx = with(density) { 4.dp.toPx() }
    val panelOffset by remember(rubberBandPx) {
        derivedStateOf {
            if (totalWidthPx == 0f) {
                0f
            } else {
                val fraction = (offsetAnimation.value / totalWidthPx).fastCoerceIn(-1f, 1f)
                rubberBandPx * fraction.sign * EaseOut.transform(abs(fraction))
            }
        }
    }

    // Both states describe tab indices, so they must be rebuilt with the tab strip.
    var currentIndex by remember(tabsCount) { mutableIntStateOf(selectedIndex) }
    val onSelectedUpdated by rememberUpdatedState(onSelected)

    fun indexAt(positionX: Float): Int {
        if (tabWidthPx == 0f) return currentIndex
        val horizontalPaddingPx = with(density) { capsuleStyle.barPadding.toPx() }
        val logicalX = if (isLtr) positionX else totalWidthPx - positionX
        return ((logicalX - horizontalPaddingPx) / tabWidthPx)
            .toInt()
            .coerceIn(0, tabsCount - 1)
    }

    // Direction lock for the capsule drag: without it a vertical swipe that merely
    // PASSES OVER the capsule (common when flinging a list) drag-scrolled the pill
    // and switched tabs, leaving dialogs stranded above the wrong page.
    val capsuleDragLock = remember(tabsCount) {
        object {
            var decided = false
            var vertical = false
            var startX = 0f
            var accX = 0f
            var accY = 0f
            var pendingIndex = 0
        }
    }
    val dragSlopPx = with(density) { 8.dp.toPx() }

    val dampedDragAnimation = remember(animationScope, tabsCount, density, isLtr) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = selectedIndex.toFloat(),
            valueRange = 0f..(tabsCount - 1).toFloat(),
            visibilityThreshold = 0.001f,
            // At six tabs this shrinks the 80x77dp pill to 50x48dp (fully inside
            // the 56dp shell); pressed = 1.0 renders it at its exact layout size.
            // The layout width itself is ratio-driven, so both idle and pressed
            // widths grow proportionally when tabs are hidden.
            initialScale = capsuleStyle.idleScale,
            pressedScale = 1f,
            canDrag = { offset ->
                offset.x in 0f..totalWidthPx
            },
            onDragStarted = { position ->
                // Taps route through here too. Commit the finger-down tab IMMEDIATELY
                // (pill jumps to it and grows in place — the iOS behavior), remember it
                // as pendingIndex for the stopped-commit below.
                capsuleDragLock.decided = false
                capsuleDragLock.vertical = false
                capsuleDragLock.startX = position.x
                capsuleDragLock.accX = 0f
                capsuleDragLock.accY = 0f
                capsuleDragLock.pendingIndex = indexAt(position.x)
                updateValue(capsuleDragLock.pendingIndex.toFloat())
            },
            onDragStopped = {
                if (capsuleDragLock.vertical) {
                    // Vertical drag that merely crossed the capsule: restore, no tab switch.
                    updateValue(currentIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                    }
                } else {
                    // A plain tap (no drag events, undecided) commits the tab under the
                    // finger; a proven-horizontal drag commits where the pill landed.
                    val targetIndex = if (capsuleDragLock.decided) {
                        targetValue.roundToInt().coerceIn(0, tabsCount - 1)
                    } else {
                        capsuleDragLock.pendingIndex
                    }
                    if (currentIndex != targetIndex) {
                        currentIndex = targetIndex
                        onSelectedUpdated(targetIndex)
                    }
                    updateValue(targetIndex.toFloat())
                    animationScope.launch {
                        offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                    }
                }
            },
            onDragCancelled = {
                updateValue(currentIndex.toFloat())
                animationScope.launch {
                    offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                }
            },
            onDrag = { _, dragAmount ->
                if (!capsuleDragLock.decided) {
                    capsuleDragLock.accX += dragAmount.x
                    capsuleDragLock.accY += dragAmount.y
                    if (abs(capsuleDragLock.accX) > dragSlopPx || abs(capsuleDragLock.accY) > dragSlopPx) {
                        capsuleDragLock.decided = true
                        // Horizontal wins only when it strictly dominates the vertical
                        // axis — same rule as the file rows.
                        capsuleDragLock.vertical = abs(capsuleDragLock.accY) >= abs(capsuleDragLock.accX)
                        if (!capsuleDragLock.vertical) {
                            updateValue(capsuleDragLock.pendingIndex.toFloat())
                        }
                    }
                }
                if (capsuleDragLock.decided && !capsuleDragLock.vertical) {
                    if (tabWidthPx > 0f && dragAmount.x != 0f) {
                        updateValue(
                            (targetValue + dragAmount.x / tabWidthPx * if (isLtr) 1f else -1f)
                                .coerceIn(0f, (tabsCount - 1).toFloat()),
                        )
                        animationScope.launch {
                            offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                        }
                    }
                }
            }
        )
    }

    LaunchedEffect(selectedIndex) {
        if (currentIndex != selectedIndex) {
            currentIndex = selectedIndex
            dampedDragAnimation.animateToValue(selectedIndex.toFloat())
        }
    }

    fun activateTab(index: Int) {
        if (index !in 0 until tabsCount) return
        if (currentIndex != index) {
            currentIndex = index
            onSelectedUpdated(index)
        }
        dampedDragAnimation.animateToValue(index.toFloat())
    }

    val interactiveHighlight = remember(animationScope, tabWidthPx, dampedDragAnimation) {
        InteractiveHighlight(
            animationScope = animationScope,
            position = { size, _ ->
                Offset(
                    if (isLtr) (dampedDragAnimation.value + 0.5f) * tabWidthPx + panelOffset
                    else size.width - (dampedDragAnimation.value + 0.5f) * tabWidthPx + panelOffset,
                    size.height / 2f
                )
            }
        )
    }

    val combinedBackdrop = rememberCombinedBackdrop(backdrop, tabsBackdrop)
    val baseHighlight = rememberGravityRotatedHighlight(iosIndicatorSpecular, extraDegrees = -45f)
    val pillHighlight = rememberGravityRotatedHighlight(iosIndicatorSpecular, extraDegrees = 90f)


    Box(
        modifier = modifier.width(IntrinsicSize.Min),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            Modifier
                .onGloballyPositioned { coords ->
                    totalWidthPx = coords.size.width.toFloat()
                    val contentWidthPx = totalWidthPx - with(density) { (capsuleStyle.barPadding * 2).toPx() }
                    tabWidthPx = (contentWidthPx / tabsCount).coerceAtLeast(0f)
                }
                .selectableGroup()
                .graphicsLayer { translationX = panelOffset }
                .dropShadow(
                    shape = pillShape,
                    shadow = Shadow(
                        radius = 10.dp,
                        color = Color.Black,
                        alpha = if (isInDark) 0.2f else 0.1f,
                    ),
                )
                .then(
                    if (isBlurEnabled) {
                        Modifier.drawBackdrop(
                            backdrop = backdrop,
                            shape = { pillShape },
                            effects = {
                                padding = maxOf(padding, 40.dp.toPx())
                                vibrancy()
                                blur(4.dp.toPx(), 4.dp.toPx())
                                // lens()/refraction intentionally omitted here: the shell
                                // re-renders every scroll frame (content behind changes)
                                // and refraction was the heaviest GPU pass — the main
                                // contributor to the reported scroll jank. The pill keeps
                                // its lens (small area).
                            },
                            onDrawFront = { drawEdgeStroke(pillShape, baseHighlight.value, 0.75f) },
                            layerBlock = {
                                val width = size.width.coerceAtLeast(1f)
                                val s = lerp(1f, 1f + 16.dp.toPx() / width, dampedDragAnimation.pressProgress)
                                scaleX = s
                                scaleY = s
                            },
                            onDrawSurface = { drawRect(containerColor) },
                        )
                    } else {
                        Modifier.background(containerColor, pillShape)
                    }
                )
                .then(
                    if (isBlurEnabled) {
                        interactiveHighlight.modifier.then(interactiveHighlight.gestureModifier)
                    } else Modifier
                )
                .then(dampedDragAnimation.modifier)
                .height(capsuleStyle.barHeight)
                .padding(capsuleStyle.barPadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CompositionLocalProvider(LocalContentColor provides tabContentColor) {
                content(::activateTab)
            }
        }

        if (isBlurEnabled) {
            CompositionLocalProvider(
                LocalFloatingBottomBarTabScale provides {
                    lerp(1f, 1.2f, dampedDragAnimation.pressProgress)
                },
                LocalContentColor provides accentColor,
            ) {
                Row(
                    Modifier
                        .clearAndSetSemantics {}
                        .alpha(0f)
                        .layerBackdrop(tabsBackdrop)
                        .graphicsLayer { translationX = panelOffset }
                        .drawBackdrop(
                            backdrop = backdrop,
                            shape = { pillShape },
                            effects = {
                                vibrancy()
                                blur(4.dp.toPx(), 4.dp.toPx())
                                lens(
                                    refractionHeight = 24.dp.toPx(),
                                    refractionAmount = 24.dp.toPx(),
                                )
                            },
                            onDrawSurface = { drawRect(containerColor) },
                        )
                        .then(interactiveHighlight.modifier)
                        .height(capsuleStyle.barHeight)
                        .padding(horizontal = capsuleStyle.barPadding),
                    verticalAlignment = Alignment.CenterVertically,
                    content = { content(::activateTab) }
                )
            }
        }

        if (tabWidthPx > 0f) {
            val tabWidthDp = with(density) { tabWidthPx.toDp() }
            if (isBlurEnabled) {
                Box(
                    Modifier
                        .graphicsLayer {
                            val progressOffset = dampedDragAnimation.value * tabWidthPx
                            // Center the ratio-derived pill on the active tab: tab
                            // centers sit at padding + (i + 0.5) * tabWidth.
                            val centerOffset = with(density) { capsuleStyle.barPadding.toPx() } +
                                tabWidthPx / 2f - capsuleStyle.pillHalfWidthPx
                            translationX = if (isLtr) {
                                progressOffset + panelOffset + centerOffset
                            } else {
                                -progressOffset + panelOffset - centerOffset
                            }
                        }
                        .drawBackdrop(
                            backdrop = combinedBackdrop,
                            shape = { pillShape },
                            effects = {
                                val progress = dampedDragAnimation.pressProgress
                                lens(
                                    refractionHeight = 10.dp.toPx() * progress,
                                    refractionAmount = 14.dp.toPx() * progress,
                                    depthEffect = true,
                                    chromaticAberration = 0.5f,
                                )
                            },
                            onDrawFront = { drawEdgeStroke(pillShape, pillHighlight.value, dampedDragAnimation.pressProgress) },
                            layerBlock = {
                                scaleX = dampedDragAnimation.scaleX
                                scaleY = dampedDragAnimation.scaleY
                                // |velocity| — the signed version made a rightward drag
                                // stretch horizontally while a leftward drag squashed
                                // horizontally AND stretched vertically (asymmetric).
                                // Inertia deformation should depend on speed only.
                                val velocity = abs(dampedDragAnimation.velocity) / 10f
                                scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                                scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                            },
                            onDrawSurface = {
                                val progress = dampedDragAnimation.pressProgress
                                drawRect(
                                    color = if (!isInDark) Color.Black.copy(alpha = 0.1f) else Color.White.copy(alpha = 0.1f),
                                    alpha = 1f - progress,
                                )
                                drawRect(Color.Black.copy(alpha = 0.03f * progress))
                            },
                        )
                        .innerShadow(shape = pillShape) {
                            InnerShadow(
                                radius = 8.dp * dampedDragAnimation.pressProgress,
                                color = Color.Black.copy(alpha = 0.15f),
                                alpha = dampedDragAnimation.pressProgress,
                            )
                        }
                        // Idle pill: the ratio-derived width at idleScale (50dp wide
                        // in the six-tab reference), fully inside the shell. Press
                        // scales it uniformly to the exact layout width, so the
                        // inner-shadow dip band keeps the same corner proportions.
                        .height(capsuleStyle.pillHeight)
                        .width(capsuleStyle.pillWidth)
                )
            } else {
                Box(
                    Modifier
                        .graphicsLayer {
                            val progressOffset = dampedDragAnimation.value * tabWidthPx
                            val centerOffset = with(density) { capsuleStyle.barPadding.toPx() } +
                                tabWidthPx / 2f - capsuleStyle.pillHalfWidthPx
                            translationX = if (isLtr) {
                                progressOffset + panelOffset + centerOffset
                            } else {
                                -progressOffset + panelOffset - centerOffset
                            }
                        }
                        .clip(pillShape)
                        .background(accentColor.copy(alpha = 0.15f), pillShape)
                        .height(capsuleStyle.pillHeight)
                        .width(capsuleStyle.pillWidth),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    CompositionLocalProvider(LocalContentColor provides accentColor) {
                        Row(
                            Modifier
                                .clearAndSetSemantics {}
                                .wrapContentWidth(align = Alignment.Start, unbounded = true)
                                .requiredWidth(
                                    with(density) {
                                        (totalWidthPx - (capsuleStyle.barPadding * 2).toPx()).toDp()
                                    }
                                )
                                .height(capsuleStyle.barHeight)
                                .graphicsLayer {
                                    val progressOffset = dampedDragAnimation.value * tabWidthPx
                                    translationX = if (isLtr) -progressOffset else progressOffset
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            content = { content(::activateTab) },
                        )
                    }
                }
            }
        }
    }
}
