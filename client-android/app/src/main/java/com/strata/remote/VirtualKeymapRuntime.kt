package com.strata.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

data class NormalizedDesktopRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
) {
    val width: Float get() = (right - left).coerceAtLeast(0.01f)
    val height: Float get() = (bottom - top).coerceAtLeast(0.01f)
}

/**
 * Pure 10-finger multi-touch keymap runtime engine shared by [MultiTouchGameOverlayView]
 * and JVM unit tests. Handles:
 * - Independent per-PointerId tracking (up to 10+ simultaneous fingers)
 * - `wasdJoystick` with `outerSprintShift` & `floatingOrigin`
 * - `lookPad` & `dragToAim` sub-pixel relative mouse delta accumulation
 * - `hold | toggle | turbo` trigger modes
 * - `mobaSkillWheel` directional vector aim + cancel zone
 * - `comboKeys` ordered chord press & reverse release
 * - `macroSequence` coroutine runner with zero-leak cancellation
 * - `gamepadStick` + `gamepadButton` XInput aggregation & neutral release
 * - `screenTap` desktop-normalized absolute click
 */
class VirtualKeymapRuntimeController(
    private val controller: TouchAndPeripheralController,
    private val coroutineScope: CoroutineScope,
    private val onStateChanged: () -> Unit = {},
    private val onHapticLight: (() -> Unit)? = null,
) {
    data class ActiveTouchState(
        val pointerId: Int,
        val itemId: String,
        val kind: VirtualControlKind,
        var originX: Float,
        var originY: Float,
        var currentX: Float,
        var currentY: Float,
        var prevX: Float,
        var prevY: Float,
        var aimRemX: Float = 0f,
        var aimRemY: Float = 0f,
        var activeW: Boolean = false,
        var activeA: Boolean = false,
        var activeS: Boolean = false,
        var activeD: Boolean = false,
        var activeSprint: Boolean = false,
        var skillCancelled: Boolean = false,
        var stickX: Int = 0,
        var stickY: Int = 0,
        var turboJob: Job? = null,
        var turboDown: Boolean = false,
    )

    var viewWidthPx: Float = 1920f
    var viewHeightPx: Float = 1080f
    var density: Float = 1f
    var canControl: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                if (!value) {
                    releaseAllActiveTouches()
                }
            }
        }

    var items: List<VirtualControlItem> = emptyList()
        private set
    var overlayOpacity: Float = 0.72f
        private set

    private val activeTouches = LinkedHashMap<Int, ActiveTouchState>()
    private val toggledOnItems = LinkedHashSet<String>()
    private val macroJobs = LinkedHashMap<String, Job>()
    private val macroHeldReleases = LinkedHashMap<String, BinaryInputItem>()
    private var lastSentGamepadState: VirtualGamepadSnapshot = VirtualGamepadSnapshot.NEUTRAL
    private var hasSentNonNeutralGamepad: Boolean = false

    fun applyProfile(profile: VirtualControlProfile, isCompactPhone: Boolean, editMode: Boolean) {
        val nextItems = profile.activeItems(isCompactPhone)
        val nextOp = profile.opacity.toFloat().coerceIn(0.15f, 1f)
        if (nextItems != items || kotlin.math.abs(nextOp - overlayOpacity) > 0.005f) {
            if (nextItems != items && !editMode) {
                releaseAllActiveTouches()
            }
            items = nextItems
            overlayOpacity = nextOp
            onStateChanged()
        }
    }

    fun setItemsForTest(nextItems: List<VirtualControlItem>) {
        if (nextItems != items) {
            releaseAllActiveTouches()
            items = nextItems
            onStateChanged()
        }
    }

    fun activeTouchForItem(itemId: String): ActiveTouchState? =
        activeTouches.values.firstOrNull { it.itemId == itemId }

    fun isItemToggledOn(itemId: String): Boolean = itemId in toggledOnItems

    fun hasActiveTouches(): Boolean = activeTouches.isNotEmpty() || toggledOnItems.isNotEmpty() || macroJobs.isNotEmpty()

    /**
     * Returns `[left, top, right, bottom]` in view pixels for [item].
     */
    fun frameFor(item: VirtualControlItem): FloatArray {
        val safeDensity = density.coerceAtLeast(0.5f)
        val w = item.size.toFloat() * safeDensity
        val h = when {
            item.heightSize != null -> item.heightSize.toFloat() * safeDensity
            item.shape == VirtualControlShape.capsule &&
                item.kind != VirtualControlKind.wasdJoystick &&
                item.kind != VirtualControlKind.gamepadStick &&
                item.kind != VirtualControlKind.lookPad &&
                item.kind != VirtualControlKind.crosshair ->
                item.size.toFloat() * 0.62f * safeDensity
            else -> item.size.toFloat() * safeDensity
        }
        val cx = item.x.toFloat() * viewWidthPx
        val cy = item.y.toFloat() * viewHeightPx
        return floatArrayOf(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f)
    }

    fun hitTestItem(x: Float, y: Float, editMode: Boolean): VirtualControlItem? {
        var padFallback: VirtualControlItem? = null
        val slop = 8f * density.coerceAtLeast(0.5f)
        for (i in items.indices.reversed()) {
            val item = items[i]
            if (item.kind == VirtualControlKind.crosshair && !editMode) continue
            val r = frameFor(item)
            if (item.kind == VirtualControlKind.lookPad) {
                if (x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]) {
                    padFallback = item
                }
            } else {
                if (x >= r[0] - slop && x <= r[2] + slop && y >= r[1] - slop && y <= r[3] + slop) {
                    return item
                }
            }
        }
        return padFallback
    }

    fun onTouchDown(pointerId: Int, x: Float, y: Float): Boolean {
        if (!canControl || !controller.canControl) return false
        val item = hitTestItem(x, y, editMode = false) ?: return false

        val cx = item.x.toFloat() * viewWidthPx
        val cy = item.y.toFloat() * viewHeightPx
        val useFloating = (item.kind == VirtualControlKind.wasdJoystick || item.kind == VirtualControlKind.gamepadStick) &&
            item.floatingOrigin
        val st = ActiveTouchState(
            pointerId = pointerId,
            itemId = item.id,
            kind = item.kind,
            originX = if (useFloating) x else cx,
            originY = if (useFloating) y else cy,
            currentX = x,
            currentY = y,
            prevX = x,
            prevY = y,
        )

        when (item.kind) {
            VirtualControlKind.wasdJoystick -> updateJoystickState(st, item, x, y)
            VirtualControlKind.gamepadStick -> updateGamepadStickState(st, item, x, y)
            VirtualControlKind.lookPad -> Unit
            VirtualControlKind.keyButton,
            VirtualControlKind.mouseButton,
            VirtualControlKind.gamepadButton,
            VirtualControlKind.screenTap -> {
                onHapticLight?.invoke()
                handleActionTriggerBegan(pointerId, item, st)
            }
            VirtualControlKind.mobaSkillWheel -> {
                onHapticLight?.invoke()
                val m = ScancodeTable.toWinKey(item.scancode, item.extended)
                controller.sendVirtualKeyState(m.vk, m.scan, true, m.extended)
            }
            VirtualControlKind.comboKeys -> {
                onHapticLight?.invoke()
                val evs = item.comboScancodes.map { sc ->
                    val ext = PcKeyCatalog.defaultExtended(sc)
                    val m = ScancodeTable.toWinKey(sc, ext)
                    BinaryInputItem.Key(m.vk, m.scan, true, m.extended)
                }
                if (evs.isNotEmpty()) controller.sendVirtualBatch(evs)
            }
            VirtualControlKind.macroSequence -> {
                onHapticLight?.invoke()
                executeMacro(item.id, item.macroSteps)
            }
            VirtualControlKind.mouseWheel -> {
                onHapticLight?.invoke()
                controller.sendMouseWheel(0, item.wheelDelta)
            }
            VirtualControlKind.crosshair -> Unit
        }

        activeTouches[pointerId] = st
        if (item.kind == VirtualControlKind.gamepadStick || item.kind == VirtualControlKind.gamepadButton) {
            syncGamepadStateIfNeeded()
        }
        onStateChanged()
        return true
    }

    fun onTouchMove(pointerId: Int, x: Float, y: Float) {
        val st = activeTouches[pointerId] ?: return
        val item = items.firstOrNull { it.id == st.itemId } ?: return
        val dx = x - st.prevX
        val dy = y - st.prevY
        st.prevX = x
        st.prevY = y
        st.currentX = x
        st.currentY = y

        when (st.kind) {
            VirtualControlKind.wasdJoystick -> updateJoystickState(st, item, x, y)
            VirtualControlKind.gamepadStick -> {
                updateGamepadStickState(st, item, x, y)
                syncGamepadStateIfNeeded()
            }
            VirtualControlKind.lookPad -> emitDragAimDelta(dx, dy, st)
            VirtualControlKind.keyButton,
            VirtualControlKind.mouseButton -> {
                if (item.dragToAim) emitDragAimDelta(dx, dy, st)
            }
            VirtualControlKind.mobaSkillWheel -> {
                val vx = x - st.originX
                val vy = y - st.originY
                val dist = hypot(vx, vy)
                val cancelDist = item.size.toFloat() * density.coerceAtLeast(0.5f) * 1.65f
                st.skillCancelled = dist > cancelDist
                if (!st.skillCancelled && dist > 8f * density.coerceAtLeast(0.5f)) {
                    val angle = atan2(vy.toDouble(), vx.toDouble())
                    val aimRadius = 0.22
                    val nx = (0.5 + cos(angle) * aimRadius).coerceIn(0.05, 0.95)
                    val ny = (0.5 + sin(angle) * aimRadius).coerceIn(0.05, 0.95)
                    controller.sendMouseMoveAbs(
                        (nx * 65535.0).roundToInt(),
                        (ny * 65535.0).roundToInt(),
                    )
                }
            }
            else -> Unit
        }
        onStateChanged()
    }

    fun onTouchUp(pointerId: Int, cancelled: Boolean = false) {
        val st = activeTouches.remove(pointerId) ?: return
        st.turboJob?.cancel()
        st.turboJob = null
        if (cancelled) {
            cancelMacroForKey(st.itemId)
        }

        val item = items.firstOrNull { it.id == st.itemId }
        if (item == null) {
            releaseJoystickState(st)
            if (st.kind == VirtualControlKind.gamepadStick || st.kind == VirtualControlKind.gamepadButton) {
                syncGamepadStateIfNeeded(forceNeutral = true)
            }
            onStateChanged()
            return
        }

        when (st.kind) {
            VirtualControlKind.wasdJoystick -> releaseJoystickState(st)
            VirtualControlKind.gamepadStick,
            VirtualControlKind.gamepadButton -> syncGamepadStateIfNeeded(forceNeutral = true)
            VirtualControlKind.keyButton,
            VirtualControlKind.mouseButton,
            VirtualControlKind.screenTap -> {
                if (item.triggerMode == KeyTriggerMode.hold) {
                    emitSingleAction(item, down = false)
                } else if (item.triggerMode == KeyTriggerMode.turbo && st.turboDown) {
                    emitSingleAction(item, down = false)
                }
            }
            VirtualControlKind.mobaSkillWheel -> {
                val m = ScancodeTable.toWinKey(item.scancode, item.extended)
                if (cancelled || st.skillCancelled) {
                    controller.sendVirtualBatch(
                        listOf(
                            BinaryInputItem.Key(m.vk, m.scan, false, m.extended),
                            BinaryInputItem.MouseButton(MouseBtn.RIGHT, true),
                            BinaryInputItem.MouseButton(MouseBtn.RIGHT, false),
                        ),
                    )
                } else {
                    controller.sendVirtualBatch(
                        listOf(
                            BinaryInputItem.MouseButton(MouseBtn.LEFT, true),
                            BinaryInputItem.MouseButton(MouseBtn.LEFT, false),
                            BinaryInputItem.Key(m.vk, m.scan, false, m.extended),
                        ),
                    )
                }
            }
            VirtualControlKind.comboKeys -> {
                val evs = item.comboScancodes.reversed().map { sc ->
                    val ext = PcKeyCatalog.defaultExtended(sc)
                    val m = ScancodeTable.toWinKey(sc, ext)
                    BinaryInputItem.Key(m.vk, m.scan, false, m.extended)
                }
                if (evs.isNotEmpty()) controller.sendVirtualBatch(evs)
            }
            else -> Unit
        }
        onStateChanged()
    }

    fun releaseAllActiveTouches() {
        val macroKeys = macroJobs.keys.toList()
        for (mk in macroKeys) {
            cancelMacroForKey(mk)
        }
        val pointerIds = activeTouches.keys.toList()
        for (pid in pointerIds) {
            onTouchUp(pid, cancelled = true)
        }
        val toggles = toggledOnItems.toList()
        toggledOnItems.clear()
        for (id in toggles) {
            val item = items.firstOrNull { it.id == id } ?: continue
            if (item.kind != VirtualControlKind.gamepadButton) {
                emitSingleAction(item, down = false)
            }
        }
        syncGamepadStateIfNeeded(forceNeutral = true)
        onStateChanged()
    }

    private fun releaseJoystickState(st: ActiveTouchState) {
        val evs = mutableListOf<BinaryInputItem.Key>()
        if (st.activeW) { st.activeW = false; evs.add(BinaryInputItem.Key(0x57, 0x11, false, false)) }
        if (st.activeA) { st.activeA = false; evs.add(BinaryInputItem.Key(0x41, 0x1E, false, false)) }
        if (st.activeS) { st.activeS = false; evs.add(BinaryInputItem.Key(0x53, 0x1F, false, false)) }
        if (st.activeD) { st.activeD = false; evs.add(BinaryInputItem.Key(0x44, 0x20, false, false)) }
        if (st.activeSprint) { st.activeSprint = false; evs.add(BinaryInputItem.Key(0xA0, 0x2A, false, false)) }
        if (evs.isNotEmpty()) controller.sendVirtualBatch(evs)
    }

    private fun handleActionTriggerBegan(
        pointerId: Int,
        item: VirtualControlItem,
        state: ActiveTouchState,
    ) {
        when (item.triggerMode) {
            KeyTriggerMode.hold -> {
                if (item.kind != VirtualControlKind.gamepadButton) {
                    emitSingleAction(item, down = true)
                }
            }
            KeyTriggerMode.toggle -> {
                if (item.id in toggledOnItems) {
                    toggledOnItems.remove(item.id)
                    if (item.kind != VirtualControlKind.gamepadButton) {
                        emitSingleAction(item, down = false)
                    }
                } else {
                    toggledOnItems.add(item.id)
                    if (item.kind != VirtualControlKind.gamepadButton) {
                        emitSingleAction(item, down = true)
                    }
                }
            }
            KeyTriggerMode.turbo -> {
                val hz = item.turboHz.coerceIn(2.0, 30.0)
                val halfPeriodMs = (500.0 / hz).roundToLong().coerceAtLeast(16L)
                state.turboDown = true
                if (item.kind != VirtualControlKind.gamepadButton) {
                    emitSingleAction(item, down = true)
                }
                val itemCopy = item
                state.turboJob = coroutineScope.launch {
                    var isDown = true
                    while (isActive) {
                        delay(halfPeriodMs)
                        val active = activeTouches[pointerId] ?: break
                        isDown = !isDown
                        active.turboDown = isDown
                        if (itemCopy.kind == VirtualControlKind.gamepadButton) {
                            syncGamepadStateIfNeeded()
                        } else {
                            emitSingleAction(itemCopy, down = isDown)
                        }
                    }
                }
            }
        }
    }

    private fun emitSingleAction(item: VirtualControlItem, down: Boolean) {
        when (item.kind) {
            VirtualControlKind.mouseButton -> controller.sendMouseButton(item.mouseButton, down)
            VirtualControlKind.keyButton -> {
                val m = ScancodeTable.toWinKey(item.scancode, item.extended)
                controller.sendVirtualKeyState(m.vk, m.scan, down, m.extended)
            }
            VirtualControlKind.screenTap -> {
                if (down) {
                    val xNorm = (item.targetXNorm.coerceIn(0.0, 1.0) * 65535.0).roundToInt()
                    val yNorm = (item.targetYNorm.coerceIn(0.0, 1.0) * 65535.0).roundToInt()
                    controller.sendVirtualBatch(
                        listOf(
                            BinaryInputItem.MouseMoveAbs(xNorm, yNorm),
                            BinaryInputItem.MouseButton(MouseBtn.LEFT, true),
                        ),
                    )
                } else {
                    controller.sendMouseButton(MouseBtn.LEFT, false)
                }
            }
            else -> Unit
        }
    }

    private fun emitDragAimDelta(dxPx: Float, dyPx: Float, state: ActiveTouchState) {
        val safeDensity = density.coerceAtLeast(1f)
        val scale = (controller.gameMouseSensitivity * 1.4f) / safeDensity
        val fx = dxPx * scale + state.aimRemX
        val fy = dyPx * scale + state.aimRemY
        val ix = fx.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        val iy = fy.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        state.aimRemX = fx - ix
        state.aimRemY = fy - iy
        if (ix != 0 || iy != 0) {
            controller.sendMouseRel(ix, iy)
        }
    }

    private fun updateJoystickState(st: ActiveTouchState, item: VirtualControlItem, x: Float, y: Float) {
        val maxR = (item.size.toFloat() * density.coerceAtLeast(0.5f)) * 0.42f
        val safeR = maxOf(maxR, 1f)
        val dx = x - st.originX
        val dy = y - st.originY
        val nx = dx / safeR
        val ny = dy / safeR
        val mag = hypot(nx, ny)
        val dead = 0.24f

        val w = ny < -dead
        val s = ny > dead
        val a = nx < -dead
        val d = nx > dead
        val sprint = item.outerSprintShift && (mag >= 0.88f)

        val evs = mutableListOf<BinaryInputItem.Key>()
        if (w != st.activeW) { st.activeW = w; evs.add(BinaryInputItem.Key(0x57, 0x11, w, false)) }
        if (a != st.activeA) { st.activeA = a; evs.add(BinaryInputItem.Key(0x41, 0x1E, a, false)) }
        if (s != st.activeS) { st.activeS = s; evs.add(BinaryInputItem.Key(0x53, 0x1F, s, false)) }
        if (d != st.activeD) { st.activeD = d; evs.add(BinaryInputItem.Key(0x44, 0x20, d, false)) }
        if (sprint != st.activeSprint) { st.activeSprint = sprint; evs.add(BinaryInputItem.Key(0xA0, 0x2A, sprint, false)) }
        if (evs.isNotEmpty()) controller.sendVirtualBatch(evs)
    }

    private fun updateGamepadStickState(st: ActiveTouchState, item: VirtualControlItem, x: Float, y: Float) {
        val maxR = (item.size.toFloat() * density.coerceAtLeast(0.5f)) * 0.40
        val dx = (x - st.originX).toDouble()
        val dy = (y - st.originY).toDouble()
        val (sx, sy) = VirtualGamepadAggregator.normalizeStick(dx, dy, maxR)
        st.stickX = sx
        st.stickY = sy
    }

    private fun syncGamepadStateIfNeeded(forceNeutral: Boolean = false) {
        val sticks = mutableListOf<Triple<VirtualGamepadSide, Int, Int>>()
        val pressedButtons = mutableListOf<VirtualGamepadButton>()

        for (st in activeTouches.values) {
            val item = items.firstOrNull { it.id == st.itemId } ?: continue
            if (st.kind == VirtualControlKind.gamepadStick) {
                sticks.add(Triple(item.gamepadSide ?: VirtualGamepadSide.left, st.stickX, st.stickY))
            } else if (st.kind == VirtualControlKind.gamepadButton) {
                val btn = item.gamepadButton ?: continue
                if (item.triggerMode == KeyTriggerMode.hold || (item.triggerMode == KeyTriggerMode.turbo && st.turboDown)) {
                    pressedButtons.add(btn)
                }
            }
        }

        for (id in toggledOnItems) {
            val item = items.firstOrNull { it.id == id } ?: continue
            if (item.kind == VirtualControlKind.gamepadButton) {
                item.gamepadButton?.let { pressedButtons.add(it) }
            }
        }

        val next = VirtualGamepadAggregator.aggregate(sticks, pressedButtons)
        if (next != lastSentGamepadState ||
            (forceNeutral && hasSentNonNeutralGamepad && next == VirtualGamepadSnapshot.NEUTRAL)
        ) {
            lastSentGamepadState = next
            hasSentNonNeutralGamepad = (next != VirtualGamepadSnapshot.NEUTRAL)
            controller.sendVirtualGamepad(
                buttons = next.buttons,
                lt = next.lt,
                rt = next.rt,
                lx = next.lx,
                ly = next.ly,
                rx = next.rx,
                ry = next.ry,
            )
        }
    }

    private fun executeMacro(itemId: String, steps: List<MacroStep>) {
        cancelMacroForKey(itemId)
        if (steps.isEmpty()) return
        macroJobs[itemId] = coroutineScope.launch {
            try {
                for (step in steps) {
                    if (!isActive || !canControl) break
                    val down: BinaryInputItem
                    val up: BinaryInputItem
                    if (step.mouseButton > 0) {
                        down = BinaryInputItem.MouseButton(step.mouseButton, true)
                        up = BinaryInputItem.MouseButton(step.mouseButton, false)
                    } else {
                        val m = ScancodeTable.toWinKey(step.scancode, step.extended)
                        down = BinaryInputItem.Key(m.vk, m.scan, true, m.extended)
                        up = BinaryInputItem.Key(m.vk, m.scan, false, m.extended)
                    }
                    macroHeldReleases[itemId] = up
                    controller.sendVirtualBatch(listOf(down))
                    delay(step.holdMs.coerceAtLeast(20).toLong())
                    macroHeldReleases.remove(itemId)
                    controller.sendVirtualBatch(listOf(up))
                    val after = step.delayAfterMs.coerceAtLeast(0).toLong()
                    if (after > 0L) delay(after)
                }
            } finally {
                macroHeldReleases.remove(itemId)?.let { pendingUp ->
                    controller.sendVirtualBatch(listOf(pendingUp))
                }
                val selfJob = coroutineContext[Job]
                if (macroJobs[itemId] === selfJob) {
                    macroJobs.remove(itemId)
                }
            }
        }
    }

    private fun cancelMacroForKey(key: String) {
        macroJobs.remove(key)?.cancel()
        macroHeldReleases.remove(key)?.let { pendingUp ->
            controller.sendVirtualBatch(listOf(pendingUp))
        }
    }

    companion object {
        fun screenPointForDesktopTarget(
            targetXNorm: Double,
            targetYNorm: Double,
            desktopRect: NormalizedDesktopRect,
            viewWidthPx: Float,
            viewHeightPx: Float,
        ): Pair<Float, Float> {
            val vx = desktopRect.left + targetXNorm.toFloat().coerceIn(0f, 1f) * desktopRect.width
            val vy = desktopRect.top + targetYNorm.toFloat().coerceIn(0f, 1f) * desktopRect.height
            return (vx * viewWidthPx) to (vy * viewHeightPx)
        }

        fun desktopTargetForScreenPoint(
            screenX: Float,
            screenY: Float,
            desktopRect: NormalizedDesktopRect,
            viewWidthPx: Float,
            viewHeightPx: Float,
        ): Pair<Double, Double> {
            val vx = screenX / viewWidthPx.coerceAtLeast(1f)
            val vy = screenY / viewHeightPx.coerceAtLeast(1f)
            val u = ((vx - desktopRect.left) / desktopRect.width).coerceIn(0f, 1f)
            val v = ((vy - desktopRect.top) / desktopRect.height).coerceIn(0f, 1f)
            return u.toDouble() to v.toDouble()
        }
    }
}
