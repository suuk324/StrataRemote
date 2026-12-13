package com.strata.remote.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.strata.remote.BinaryInputItem
import com.strata.remote.MouseBtn
import com.strata.remote.StrataSessionManager
import com.strata.remote.TouchCoordinateMath
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Translucent silhouette virtual mouse (1:1 parity with iOS `VirtualMouseWidget.swift`) for
 * `DIRECT_TOUCH` mode:
 * - Attached crisp white cursor arrow directly atop an `84×116dp` oval mouse body.
 * - Dragging palm or L-button moves the arrow tip 1:1 with Windows coordinates (enabling
 *   effortless 1-hand drag selection!).
 * - Upper curved halves = L / R mouse buttons; center capsule = smooth sub-pixel scroll wheel.
 * - Double-tapping the palm toggles Drag Lock.
 * - Auto-dims to 38% after 2.5s idle; persists arrow-tip normalized `(x, y)` coordinates.
 */
@Composable
fun VirtualMouseSilhouette(
    manager: StrataSessionManager,
    modifier: Modifier = Modifier,
    onDragLockChanged: (Boolean) -> Unit = {},
) {
    val settings by manager.settings.collectAsState()
    val snap by manager.session.collectAsState()
    val zoomTransform by manager.videoTransform.collectAsState()
    val keyboardShift by manager.keyboardShiftPx.collectAsState()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current

    val bodyW = 84.dp
    val bodyH = 116.dp
    val arrowW = 18.dp
    val arrowH = 22.dp
    val arrowOverlap = 2.dp
    val totalH = arrowH + bodyH - arrowOverlap

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val canvasW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val canvasH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val bodyWPx = with(density) { bodyW.toPx() }
        val totalHPx = with(density) { totalH.toPx() }
        val tipOffsetXPx = with(density) { (-7).dp.toPx() }
        val tipOffsetYPx = -totalHPx * 0.5f + with(density) { 1.dp.toPx() }

        fun clampCenter(raw: Offset): Offset {
            val minX = bodyWPx * 0.5f + with(density) { 8.dp.toPx() }
            val maxX = (canvasW - minX).coerceAtLeast(minX)
            val minY = totalHPx * 0.5f + with(density) { 10.dp.toPx() }
            val maxY = (canvasH - minY).coerceAtLeast(minY)
            return Offset(raw.x.coerceIn(minX, maxX), raw.y.coerceIn(minY, maxY))
        }

        fun sendTipMove(center: Offset) {
            val tipX = center.x + tipOffsetXPx
            val tipY = center.y + tipOffsetYPx
            val mapped = TouchCoordinateMath.screenToNormalized(
                screenX = tipX,
                screenY = tipY,
                viewWidth = canvasW,
                viewHeight = canvasH,
                videoWidth = snap.videoWidth,
                videoHeight = snap.videoHeight,
                aspectMode = settings.aspectMode,
                zoom = zoomTransform.first,
                panX = zoomTransform.second,
                panY = zoomTransform.third,
                keyboardShiftPx = keyboardShift,
                clampForDrag = true,
            ) ?: return
            manager.touchController.sendMouseMoveAbs(mapped.first, mapped.second)
        }

        var centerX by remember { mutableFloatStateOf(0f) }
        var centerY by remember { mutableFloatStateOf(0f) }
        var leftPressed by remember { mutableStateOf(false) }
        var rightPressed by remember { mutableStateOf(false) }
        var dragLocked by remember { mutableStateOf(false) }
        var isInteracting by remember { mutableStateOf(false) }
        var wheelDragging by remember { mutableStateOf(false) }
        var wheelAccumY by remember { mutableFloatStateOf(0f) }
        var lastWakeEpoch by remember { mutableLongStateOf(0L) }
        var dimmed by remember { mutableStateOf(false) }

        val latestCenter by rememberUpdatedState(Offset(centerX, centerY))
        val latestDragLockCallback by rememberUpdatedState(onDragLockChanged)

        fun wakeWidget() {
            dimmed = false
            lastWakeEpoch++
        }

        fun persistPosition(center: Offset) {
            if (canvasW <= 1f || canvasH <= 1f) return
            val tipNormX = ((center.x + tipOffsetXPx) / canvasW).coerceIn(0.05f, 0.95f)
            val tipNormY = ((center.y + tipOffsetYPx) / canvasH).coerceIn(0.05f, 0.95f)
            manager.updateSettings({
                it.copy(virtualMouseTipX = tipNormX, virtualMouseTipY = tipNormY)
            })
        }

        LaunchedEffect(canvasW, canvasH, settings.virtualMouseTipX, settings.virtualMouseTipY) {
            val tip = Offset(canvasW * settings.virtualMouseTipX, canvasH * settings.virtualMouseTipY)
            val restored = clampCenter(Offset(tip.x - tipOffsetXPx, tip.y - tipOffsetYPx))
            centerX = restored.x
            centerY = restored.y
            sendTipMove(restored)
        }

        LaunchedEffect(lastWakeEpoch, dragLocked, leftPressed, rightPressed, isInteracting, wheelDragging) {
            if (dragLocked || leftPressed || rightPressed || isInteracting || wheelDragging) {
                dimmed = false
            } else {
                delay(2500L)
                dimmed = true
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                persistPosition(latestCenter)
                val releases = mutableListOf<BinaryInputItem>()
                if (leftPressed || dragLocked) {
                    leftPressed = false
                    dragLocked = false
                    latestDragLockCallback(false)
                    releases.add(BinaryInputItem.MouseButton(MouseBtn.LEFT, false))
                }
                if (rightPressed) {
                    rightPressed = false
                    releases.add(BinaryInputItem.MouseButton(MouseBtn.RIGHT, false))
                }
                if (releases.isNotEmpty()) {
                    manager.sendReliableInput(releases)
                }
            }
        }

        val widgetAlpha by animateFloatAsState(
            targetValue = if (dimmed) 0.38f else 1f,
            animationSpec = tween(durationMillis = 220),
            label = "virtualMouseDim",
        )

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .offset {
                    IntOffset(
                        (centerX - bodyWPx * 0.5f).roundToInt(),
                        (centerY - totalHPx * 0.5f).roundToInt(),
                    )
                }
                .width(bodyW)
                .alpha(widgetAlpha),
        ) {
            // Crisp white Windows cursor arrow perched right atop the oval body
            Canvas(
                modifier = Modifier
                    .size(width = arrowW, height = arrowH)
                    .offset(y = arrowOverlap),
            ) {
                val p = Path().apply {
                    moveTo(2.dp.toPx(), 1.dp.toPx())
                    lineTo(2.dp.toPx(), size.height - 2.dp.toPx())
                    lineTo(size.width * 0.44f, size.height - 6.5.dp.toPx())
                    lineTo(size.width - 1.5.dp.toPx(), size.height - 7.5.dp.toPx())
                    close()
                }
                drawPath(p, color = Color.White)
                drawPath(
                    p,
                    color = Color.Black.copy(alpha = 0.82f),
                    style = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Round),
                )
            }

            // Translucent Glass Oval Body
            val activeBlueTint = leftPressed || dragLocked
            val shellShape = RoundedCornerShape(percent = 50)
            Box(
                modifier = Modifier
                    .size(width = bodyW, height = bodyH)
                    .shadow(14.dp, shellShape, clip = false)
                    .clip(shellShape)
                    .background(
                        if (activeBlueTint) {
                            Color(0xFF2473FF).copy(alpha = 0.28f)
                        } else {
                            Color(0xFF0E131E).copy(alpha = 0.62f)
                        },
                    )
                    .border(
                        1.dp,
                        if (activeBlueTint) Color(0xFF5FA5FF).copy(alpha = 0.55f) else Color.White.copy(alpha = 0.24f),
                        shellShape,
                    ),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    // Upper L / R Curved Halves
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        horizontalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        // Left Button (+ 1-hand drag-select!)
                        val leftShape = RoundedCornerShape(topStart = 42.dp, bottomStart = 4.dp, bottomEnd = 4.dp, topEnd = 4.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(leftShape)
                                .background(
                                    if (leftPressed || dragLocked) {
                                        Color(0xFF267AFF).copy(alpha = 0.68f)
                                    } else {
                                        Color.White.copy(alpha = 0.08f)
                                    },
                                )
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        wakeWidget()
                                        if (!leftPressed) {
                                            leftPressed = true
                                            sendTipMove(latestCenter)
                                            manager.touchController.sendMouseButton(MouseBtn.LEFT, down = true)
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        val startPos = down.position
                                        var movedEnough = false
                                        var currentStartCenter = latestCenter
                                        var accDrag = Offset.Zero
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                                            if (change == null || change.changedToUpIgnoreConsumed()) {
                                                change?.consume()
                                                break
                                            }
                                            val delta = change.positionChange()
                                            if (delta != Offset.Zero) {
                                                change.consume()
                                                accDrag += delta
                                                if (!movedEnough && hypot(
                                                        change.position.x - startPos.x,
                                                        change.position.y - startPos.y,
                                                    ) > 5f
                                                ) {
                                                    movedEnough = true
                                                    currentStartCenter = latestCenter
                                                }
                                                if (movedEnough) {
                                                    val next = clampCenter(currentStartCenter + accDrag)
                                                    centerX = next.x
                                                    centerY = next.y
                                                    sendTipMove(next)
                                                }
                                            }
                                        }
                                        if (leftPressed && !dragLocked) {
                                            leftPressed = false
                                            manager.touchController.sendMouseButton(MouseBtn.LEFT, down = false)
                                        }
                                        if (movedEnough) {
                                            persistPosition(latestCenter)
                                        }
                                        wakeWidget()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "L",
                                color = Color.White.copy(alpha = 0.90f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }

                        // Right Button
                        val rightShape = RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, bottomEnd = 4.dp, topEnd = 42.dp)
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(rightShape)
                                .background(
                                    if (rightPressed) {
                                        Color(0xFF267AFF).copy(alpha = 0.68f)
                                    } else {
                                        Color.White.copy(alpha = 0.08f)
                                    },
                                )
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        wakeWidget()
                                        if (!rightPressed) {
                                            rightPressed = true
                                            sendTipMove(latestCenter)
                                            manager.touchController.sendMouseButton(MouseBtn.RIGHT, down = true)
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                                            if (change == null || change.changedToUpIgnoreConsumed()) {
                                                change?.consume()
                                                break
                                            }
                                            change.consume()
                                        }
                                        if (rightPressed) {
                                            rightPressed = false
                                            manager.touchController.sendMouseButton(MouseBtn.RIGHT, down = false)
                                        }
                                        wakeWidget()
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "R",
                                color = Color.White.copy(alpha = 0.90f),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }

                    // Hairline divider
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .width(bodyW - 14.dp)
                            .height(0.8.dp)
                            .background(Color.White.copy(alpha = 0.18f)),
                    )

                    // Lower Palm: drag glides pointer; double-tap toggles Drag Lock
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        wakeWidget()
                                        val nextLocked = !dragLocked
                                        dragLocked = nextLocked
                                        latestDragLockCallback(nextLocked)
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        if (nextLocked) {
                                            sendTipMove(latestCenter)
                                            manager.touchController.sendMouseButton(MouseBtn.LEFT, down = true)
                                        } else {
                                            leftPressed = false
                                            manager.touchController.sendMouseButton(MouseBtn.LEFT, down = false)
                                        }
                                    },
                                )
                            }
                            .pointerInput(Unit) {
                                detectDragGestures(
                                    onDragStart = {
                                        wakeWidget()
                                        isInteracting = true
                                    },
                                    onDragEnd = {
                                        isInteracting = false
                                        persistPosition(latestCenter)
                                        wakeWidget()
                                    },
                                    onDragCancel = {
                                        isInteracting = false
                                        persistPosition(latestCenter)
                                        wakeWidget()
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        wakeWidget()
                                        val next = clampCenter(latestCenter + dragAmount)
                                        centerX = next.x
                                        centerY = next.y
                                        sendTipMove(next)
                                    },
                                )
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            imageVector = if (dragLocked) Icons.Rounded.Lock else Icons.Rounded.TouchApp,
                            contentDescription = null,
                            tint = if (dragLocked) Color(0xFF59B8FF) else Color.White.copy(alpha = 0.68f),
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (dragLocked) "拖拽锁定" else "拖动移动",
                            color = if (dragLocked) Color(0xFF59B8FF) else Color.White.copy(alpha = 0.60f),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                // Center Tactile Scroll Wheel Pill overlapping L/R seam
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .offset(y = (-30).dp)
                        .size(width = 12.dp, height = 28.dp)
                        .shadow(3.dp, CircleShape)
                        .clip(CircleShape)
                        .background(if (wheelDragging) Color(0xFF388FFF) else Color.White.copy(alpha = 0.88f))
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = {
                                    wakeWidget()
                                    wheelDragging = true
                                    wheelAccumY = 0f
                                },
                                onDragEnd = {
                                    wheelDragging = false
                                    wheelAccumY = 0f
                                    wakeWidget()
                                },
                                onDragCancel = {
                                    wheelDragging = false
                                    wheelAccumY = 0f
                                    wakeWidget()
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    wakeWidget()
                                    wheelAccumY += dragAmount.y * 4.5f
                                    val stepY = wheelAccumY.toInt()
                                    if (abs(stepY) >= 8) {
                                        wheelAccumY -= stepY
                                        sendTipMove(latestCenter)
                                        manager.touchController.sendMouseWheel(0, -stepY)
                                    }
                                },
                            )
                        },
                )
            }
        }
    }
}

/**
 * Floating Circular Left/Right Mouse Buttons (1:1 parity with iOS `FloatingMouseButtonsOverlay.swift`)
 * shown ONLY in `TRACKPAD` mode (`!showVirtualGamepad`). Enables 2-hand hold-and-swipe dragging.
 */
@Composable
fun FloatingMouseButtonsOverlay(
    manager: StrataSessionManager,
    modifier: Modifier = Modifier,
) {
    val settings by manager.settings.collectAsState()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val buttonDiameter = 56.dp

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val canvasW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val canvasH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val btnPx = with(density) { buttonDiameter.toPx() }
        val groupHalfW = btnPx * 0.5f + with(density) { 14.dp.toPx() }
        val groupHalfH = btnPx + with(density) { 30.dp.toPx() }

        fun clampCenter(raw: Offset): Offset {
            val minX = groupHalfW
            val maxX = (canvasW - minX).coerceAtLeast(minX)
            val minY = groupHalfH
            val maxY = (canvasH - minY).coerceAtLeast(minY)
            return Offset(raw.x.coerceIn(minX, maxX), raw.y.coerceIn(minY, maxY))
        }

        var centerX by remember { mutableFloatStateOf(canvasW * settings.floatingMouseNormX) }
        var centerY by remember { mutableFloatStateOf(canvasH * settings.floatingMouseNormY) }
        var leftDown by remember { mutableStateOf(false) }
        var rightDown by remember { mutableStateOf(false) }
        var movingGroup by remember { mutableStateOf(false) }

        val latestCenter by rememberUpdatedState(Offset(centerX, centerY))

        LaunchedEffect(canvasW, canvasH, settings.floatingMouseNormX, settings.floatingMouseNormY) {
            val restored = clampCenter(
                Offset(canvasW * settings.floatingMouseNormX, canvasH * settings.floatingMouseNormY),
            )
            centerX = restored.x
            centerY = restored.y
        }

        DisposableEffect(Unit) {
            onDispose {
                val releases = mutableListOf<BinaryInputItem>()
                if (leftDown) {
                    leftDown = false
                    releases.add(BinaryInputItem.MouseButton(MouseBtn.LEFT, false))
                }
                if (rightDown) {
                    rightDown = false
                    releases.add(BinaryInputItem.MouseButton(MouseBtn.RIGHT, false))
                }
                if (releases.isNotEmpty()) {
                    manager.sendReliableInput(releases)
                }
            }
        }

        val groupHalfActualW = with(density) { 28.dp.toPx() }
        val groupHalfActualH = with(density) { (56.dp + 12.dp + 5.dp).toPx() }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .offset {
                    IntOffset(
                        (centerX - groupHalfActualW).roundToInt(),
                        (centerY - groupHalfActualH).roundToInt(),
                    )
                },
        ) {
            MouseCircleButton(
                isLeft = true,
                isPressed = leftDown,
                diameter = buttonDiameter,
                onPressChanged = { pressed ->
                    if (pressed && !leftDown) {
                        leftDown = true
                        manager.touchController.sendMouseButton(MouseBtn.LEFT, down = true)
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    } else if (!pressed && leftDown) {
                        leftDown = false
                        manager.touchController.sendMouseButton(MouseBtn.LEFT, down = false)
                    }
                },
            )

            // Draggable grip pill to reposition floating button pair
            Box(
                modifier = Modifier
                    .padding(vertical = 2.dp)
                    .size(width = 36.dp, height = 16.dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { movingGroup = true },
                            onDragEnd = {
                                movingGroup = false
                                val normX = (latestCenter.x / canvasW).coerceIn(0.05f, 0.95f)
                                val normY = (latestCenter.y / canvasH).coerceIn(0.05f, 0.95f)
                                manager.updateSettings({
                                    it.copy(floatingMouseNormX = normX, floatingMouseNormY = normY)
                                })
                            },
                            onDragCancel = { movingGroup = false },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val next = clampCenter(latestCenter + dragAmount)
                                centerX = next.x
                                centerY = next.y
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 28.dp, height = 6.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = if (movingGroup) 0.85f else 0.36f)),
                )
            }

            MouseCircleButton(
                isLeft = false,
                isPressed = rightDown,
                diameter = buttonDiameter,
                onPressChanged = { pressed ->
                    if (pressed && !rightDown) {
                        rightDown = true
                        manager.touchController.sendMouseButton(MouseBtn.RIGHT, down = true)
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    } else if (!pressed && rightDown) {
                        rightDown = false
                        manager.touchController.sendMouseButton(MouseBtn.RIGHT, down = false)
                    }
                },
            )
        }
    }
}

@Composable
private fun MouseCircleButton(
    isLeft: Boolean,
    isPressed: Boolean,
    diameter: androidx.compose.ui.unit.Dp,
    onPressChanged: (Boolean) -> Unit,
) {
    val latestCallback by rememberUpdatedState(onPressChanged)
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 0.93f else 1.0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "mouseCircleScale",
    )

    Box(
        modifier = Modifier
            .size(diameter)
            .scale(scale)
            .shadow(10.dp, CircleShape, clip = false)
            .clip(CircleShape)
            .background(
                if (isPressed) Color(0xFF297DFF).copy(alpha = 0.60f) else Color(0xFF0E131E).copy(alpha = 0.64f),
            )
            .border(
                1.dp,
                if (isPressed) Color(0xFF6BB2FF).copy(alpha = 0.75f) else Color.White.copy(alpha = 0.25f),
                CircleShape,
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    latestCallback(true)
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || change.changedToUpIgnoreConsumed()) {
                            change?.consume()
                            break
                        }
                        change.consume()
                    }
                    latestCallback(false)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        // Miniature mouse silhouette with Left or Right ear highlighted
        Column(
            modifier = Modifier
                .size(width = 22.dp, height = 30.dp)
                .clip(RoundedCornerShape(11.dp))
                .border(1.5.dp, Color.White.copy(alpha = 0.86f), RoundedCornerShape(11.dp))
                .padding(2.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp),
                horizontalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                val activeFill = if (isPressed) Color.White else Color(0xFF4099FF)
                val idleFill = Color.White.copy(alpha = 0.16f)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(topStart = 9.dp, bottomStart = 1.dp, bottomEnd = 1.dp, topEnd = 1.dp))
                        .background(if (isLeft) activeFill else idleFill),
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(topStart = 1.dp, bottomStart = 1.dp, bottomEnd = 1.dp, topEnd = 9.dp))
                        .background(if (!isLeft) activeFill else idleFill),
                )
            }
        }
    }
}
