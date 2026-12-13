package com.strata.remote.ui.components

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.strata.remote.KeyTriggerMode
import com.strata.remote.MacroStep
import com.strata.remote.MouseBtn
import com.strata.remote.NormalizedDesktopRect
import com.strata.remote.PcKeyCatalog
import com.strata.remote.PcKeySpecEntry
import com.strata.remote.StrataSessionManager
import com.strata.remote.TouchAndPeripheralController
import com.strata.remote.VirtualControlItem
import com.strata.remote.VirtualControlKind
import com.strata.remote.VirtualControlPresets
import com.strata.remote.VirtualControlProfile
import com.strata.remote.VirtualControlShape
import com.strata.remote.VirtualGamepadButton
import com.strata.remote.VirtualGamepadSide
import com.strata.remote.VirtualKeymapRuntimeController
import com.strata.remote.VirtualProfileStore
import com.strata.remote.WindowsVkMap
import com.strata.remote.ui.theme.LocalStrataPalette
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hardware-accelerated Android View hosting true 10-finger independent touch tracking & crisp
 * Canvas vector rendering for all 12 v2 virtual control kinds.
 *
 * Lives inside [com.strata.remote.StreamVideoContainer] directly over `StreamPeripheralInputView`;
 * per-pointer split routing guarantees 100% empty-space passthrough in play mode.
 */
@SuppressLint("ViewConstructor")
class MultiTouchGameOverlayView(
    context: Context,
    private val controller: TouchAndPeripheralController,
) : View(context) {
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val runtime = VirtualKeymapRuntimeController(
        controller = controller,
        coroutineScope = viewScope,
        onStateChanged = { invalidate() },
        onHapticLight = { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) },
    )

    var renderedDesktopRect: () -> NormalizedDesktopRect = { NormalizedDesktopRect() }
    var onItemMoved: ((String, Double, Double) -> Unit)? = null
    var onItemTargetMoved: ((String, Double, Double) -> Unit)? = null
    var onItemSelected: ((String?) -> Unit)? = null
    var onItemDeleteRequested: ((String) -> Unit)? = null

    var snapToGrid: Boolean = true
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var selectedEditItemId: String? = null
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var editMode: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                editingItemId = null
                editingTargetItemId = null
                pendingEditX = null
                pendingEditY = null
                pendingTargetX = null
                pendingTargetY = null
                runtime.releaseAllActiveTouches()
                invalidate()
            }
        }

    private var editingItemId: String? = null
    private var editingTargetItemId: String? = null
    private var pendingEditX: Double? = null
    private var pendingEditY: Double? = null
    private var pendingTargetX: Double? = null
    private var pendingTargetY: Double? = null

    private val densityPx: Float get() = resources.displayMetrics.density.coerceAtLeast(1f)
    private val dashEffect by lazy { DashPathEffect(floatArrayOf(6f * densityPx, 4f * densityPx), 0f) }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        setWillNotDraw(false)
        runtime.density = densityPx
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        runtime.density = densityPx
        runtime.viewWidthPx = w.toFloat().coerceAtLeast(1f)
        runtime.viewHeightPx = h.toFloat().coerceAtLeast(1f)
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            releaseAllActiveTouches()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) {
            releaseAllActiveTouches()
        }
    }

    override fun onDetachedFromWindow() {
        releaseAllActiveTouches()
        viewScope.cancel()
        super.onDetachedFromWindow()
    }

    fun applyState(
        active: Boolean,
        profile: VirtualControlProfile,
        isCompactPhone: Boolean,
        editMode: Boolean,
        canControl: Boolean,
        snapToGrid: Boolean,
        selectedItemId: String?,
    ) {
        this.snapToGrid = snapToGrid
        this.selectedEditItemId = selectedItemId
        this.editMode = editMode
        runtime.canControl = canControl
        runtime.applyProfile(profile, isCompactPhone, editMode)
        val nextVis = if (active) VISIBLE else GONE
        if (visibility != nextVis) {
            if (!active) {
                releaseAllActiveTouches()
            }
            visibility = nextVis
        }
        invalidate()
    }

    fun releaseAllActiveTouches() {
        editingItemId = null
        editingTargetItemId = null
        pendingEditX = null
        pendingEditY = null
        pendingTargetX = null
        pendingTargetY = null
        runtime.releaseAllActiveTouches()
    }

    fun hitTestPoint(x: Float, y: Float): VirtualControlItem? =
        runtime.hitTestItem(x, y, editMode)

    private fun displayItem(item: VirtualControlItem): VirtualControlItem {
        var out = item
        if (editingItemId == item.id && pendingEditX != null && pendingEditY != null) {
            out = out.copy(x = pendingEditX!!, y = pendingEditY!!)
        }
        if (editingTargetItemId == item.id && pendingTargetX != null && pendingTargetY != null) {
            out = out.copy(targetXNorm = pendingTargetX!!, targetYNorm = pendingTargetY!!)
        }
        return out
    }

    private fun rectFor(item: VirtualControlItem): RectF {
        val f = runtime.frameFor(displayItem(item))
        return RectF(f[0], f[1], f[2], f[3])
    }

    private fun deleteBadgeCenter(r: RectF): Pair<Float, Float> =
        (r.right - 4f * densityPx) to (r.top + 4f * densityPx)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != VISIBLE) return false
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)

        if (editMode) {
            val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
            val x = event.getX(idx)
            val y = event.getY(idx)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    for (item in runtime.items.reversed()) {
                        val r = rectFor(item)
                        val (bx, by) = deleteBadgeCenter(r)
                        if (hypot(x - bx, y - by) <= 18f * densityPx) {
                            releaseAllActiveTouches()
                            onItemDeleteRequested?.invoke(item.id)
                            invalidate()
                            return true
                        }
                    }
                    val orderedForTarget = runtime.items.sortedBy { if (it.id == selectedEditItemId) 1 else 0 }
                    for (item in orderedForTarget.reversed()) {
                        if (item.kind != VirtualControlKind.screenTap) continue
                        val dItem = displayItem(item)
                        val (txPx, tyPx) = VirtualKeymapRuntimeController.screenPointForDesktopTarget(
                            dItem.targetXNorm,
                            dItem.targetYNorm,
                            renderedDesktopRect(),
                            w,
                            h,
                        )
                        if (hypot(x - txPx, y - tyPx) <= 24f * densityPx) {
                            editingTargetItemId = item.id
                            editingItemId = null
                            pendingTargetX = dItem.targetXNorm
                            pendingTargetY = dItem.targetYNorm
                            selectedEditItemId = item.id
                            onItemSelected?.invoke(item.id)
                            invalidate()
                            return true
                        }
                    }
                    val hit = runtime.hitTestItem(x, y, editMode = true)
                    if (hit != null) {
                        editingTargetItemId = null
                        editingItemId = hit.id
                        pendingEditX = hit.x
                        pendingEditY = hit.y
                        selectedEditItemId = hit.id
                        onItemSelected?.invoke(hit.id)
                    } else {
                        editingTargetItemId = null
                        editingItemId = null
                        selectedEditItemId = null
                        onItemSelected?.invoke(null)
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val eid = editingItemId
                    val tid = editingTargetItemId
                    if (tid != null) {
                        val (tx, ty) = VirtualKeymapRuntimeController.desktopTargetForScreenPoint(
                            x,
                            y,
                            renderedDesktopRect(),
                            w,
                            h,
                        )
                        pendingTargetX = tx
                        pendingTargetY = ty
                        onItemTargetMoved?.invoke(tid, tx, ty)
                        invalidate()
                    } else if (eid != null) {
                        var nx = (x / w).toDouble().coerceIn(0.03, 0.97)
                        var ny = (y / h).toDouble().coerceIn(0.05, 0.95)
                        if (snapToGrid) {
                            nx = ((nx / 0.025).roundToInt() * 0.025).coerceIn(0.025, 0.975)
                            ny = ((ny / 0.025).roundToInt() * 0.025).coerceIn(0.05, 0.95)
                        }
                        pendingEditX = nx
                        pendingEditY = ny
                        onItemMoved?.invoke(eid, nx, ny)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    editingItemId = null
                    editingTargetItemId = null
                    pendingEditX = null
                    pendingEditY = null
                    pendingTargetX = null
                    pendingTargetY = null
                    invalidate()
                    return true
                }
            }
            return true
        }

        // Play Mode: independent 10-finger tracking by PointerId
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                runtime.onTouchDown(event.getPointerId(0), event.getX(0), event.getY(0))
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                runtime.onTouchDown(event.getPointerId(i), event.getX(i), event.getY(i))
                true
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    runtime.onTouchMove(event.getPointerId(i), event.getX(i), event.getY(i))
                }
                true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = event.actionIndex
                runtime.onTouchUp(event.getPointerId(i), cancelled = false)
                true
            }
            MotionEvent.ACTION_UP -> {
                val i = event.actionIndex
                runtime.onTouchUp(event.getPointerId(i), cancelled = false)
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                runtime.releaseAllActiveTouches()
                true
            }
            else -> false
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val d = densityPx

        if (editMode && snapToGrid) {
            strokePaint.color = android.graphics.Color.argb(28, 255, 255, 255)
            strokePaint.strokeWidth = 0.75f * d
            strokePaint.pathEffect = null
            for (step in 1 until 20) {
                val gx = w * step * 0.05f
                canvas.drawLine(gx, 0f, gx, h, strokePaint)
                val gy = h * step * 0.05f
                canvas.drawLine(0f, gy, w, gy, strokePaint)
            }
        }

        val ordered = runtime.items.sortedBy { if (it.kind == VirtualControlKind.lookPad) 0 else 1 }
        for (rawItem in ordered) {
            val item = displayItem(rawItem)
            val r = rectFor(item)
            val itemAlpha = if (editMode) {
                0.92f
            } else {
                (item.itemOpacity ?: runtime.overlayOpacity.toDouble()).toFloat().coerceIn(0.15f, 1f)
            }
            val activeState = runtime.activeTouchForItem(item.id)
            val toggled = runtime.isItemToggledOn(item.id)
            val isPressed = activeState != null || toggled

            when (item.kind) {
                VirtualControlKind.crosshair -> {
                    drawCrosshair(canvas, r.centerX(), r.centerY(), r.width(), android.graphics.Color.rgb(52, 199, 89))
                }
                VirtualControlKind.lookPad -> {
                    if (editMode) {
                        fillPaint.color = android.graphics.Color.argb((0.14f * 255).toInt(), 56, 189, 248)
                        canvas.drawRoundRect(r, 18f * d, 18f * d, fillPaint)
                        dashPaint.color = android.graphics.Color.argb((0.68f * 255).toInt(), 56, 189, 248)
                        dashPaint.strokeWidth = 1.5f * d
                        dashPaint.pathEffect = dashEffect
                        canvas.drawRoundRect(r, 18f * d, 18f * d, dashPaint)
                        drawCenteredText(canvas, item.label, r, 12f * d, android.graphics.Color.argb(215, 255, 255, 255))
                    }
                }
                VirtualControlKind.wasdJoystick -> {
                    drawJoystick(canvas, r, item, activeState, itemAlpha, isXboxStick = false)
                }
                VirtualControlKind.gamepadStick -> {
                    drawJoystick(canvas, r, item, activeState, itemAlpha, isXboxStick = true)
                }
                VirtualControlKind.mobaSkillWheel -> {
                    drawStyledButton(
                        canvas = canvas,
                        r = r,
                        shape = item.shape,
                        label = item.label,
                        pressed = isPressed,
                        toggled = toggled,
                        accent = android.graphics.Color.rgb(99, 102, 241),
                        alpha = itemAlpha,
                        badge = null,
                    )
                    if (activeState != null) {
                        strokePaint.pathEffect = null
                        strokePaint.strokeWidth = 3f * d
                        strokePaint.color = if (activeState.skillCancelled) {
                            android.graphics.Color.argb(220, 239, 68, 68)
                        } else {
                            android.graphics.Color.argb(220, 56, 189, 248)
                        }
                        canvas.drawLine(activeState.originX, activeState.originY, activeState.currentX, activeState.currentY, strokePaint)
                        if (activeState.skillCancelled) {
                            val hintRect = RectF(r.centerX() - 54f * d, r.top - 28f * d, r.centerX() + 54f * d, r.top - 6f * d)
                            fillPaint.color = android.graphics.Color.argb(210, 185, 28, 28)
                            canvas.drawRoundRect(hintRect, 8f * d, 8f * d, fillPaint)
                            drawCenteredText(canvas, "松手取消施法", hintRect, 11f * d, android.graphics.Color.WHITE)
                        }
                    }
                }
                VirtualControlKind.screenTap -> {
                    drawStyledButton(
                        canvas = canvas,
                        r = r,
                        shape = item.shape,
                        label = item.label,
                        pressed = isPressed,
                        toggled = toggled,
                        accent = android.graphics.Color.rgb(20, 184, 166),
                        alpha = itemAlpha,
                        badge = "◎",
                    )
                    if (editMode) {
                        val (tx, ty) = VirtualKeymapRuntimeController.screenPointForDesktopTarget(
                            item.targetXNorm,
                            item.targetYNorm,
                            renderedDesktopRect(),
                            w,
                            h,
                        )
                        val isSel = selectedEditItemId == item.id
                        dashPaint.color = if (isSel) {
                            android.graphics.Color.argb(235, 20, 184, 166)
                        } else {
                            android.graphics.Color.argb(145, 56, 189, 248)
                        }
                        dashPaint.strokeWidth = (if (isSel) 2.0f else 1.4f) * d
                        dashPaint.pathEffect = dashEffect
                        canvas.drawLine(r.centerX(), r.centerY(), tx, ty, dashPaint)

                        val tr = 14f * d
                        fillPaint.color = android.graphics.Color.argb(if (isSel) 88 else 52, 20, 184, 166)
                        canvas.drawCircle(tx, ty, tr, fillPaint)
                        strokePaint.pathEffect = null
                        strokePaint.color = android.graphics.Color.argb(if (isSel) 250 else 185, 20, 184, 166)
                        strokePaint.strokeWidth = (if (isSel) 2.2f else 1.5f) * d
                        canvas.drawCircle(tx, ty, tr, strokePaint)
                        drawCrosshair(canvas, tx, ty, 16f * d, android.graphics.Color.WHITE)
                    }
                }
                VirtualControlKind.gamepadButton -> {
                    drawStyledButton(
                        canvas = canvas,
                        r = r,
                        shape = item.shape,
                        label = item.label,
                        pressed = isPressed,
                        toggled = toggled,
                        accent = accentColorForGamepad(item.gamepadButton),
                        alpha = itemAlpha,
                        badge = null,
                    )
                }
                else -> {
                    val accent = when (item.kind) {
                        VirtualControlKind.macroSequence -> android.graphics.Color.rgb(249, 115, 22)
                        VirtualControlKind.comboKeys -> android.graphics.Color.rgb(168, 85, 247)
                        else -> android.graphics.Color.rgb(23, 120, 255)
                    }
                    val badge = if (item.dragToAim) "⌖" else null
                    drawStyledButton(
                        canvas = canvas,
                        r = r,
                        shape = item.shape,
                        label = item.label,
                        pressed = isPressed,
                        toggled = toggled,
                        accent = accent,
                        alpha = itemAlpha,
                        badge = badge,
                    )
                }
            }

            if (editMode) {
                if (selectedEditItemId == item.id) {
                    val selRect = RectF(r).apply { inset(-5f * d, -5f * d) }
                    strokePaint.pathEffect = null
                    strokePaint.color = android.graphics.Color.argb(235, 56, 189, 248)
                    strokePaint.strokeWidth = 2.4f * d
                    drawShapePath(canvas, item.shape, selRect, strokePaint)
                }
                val (bx, by) = deleteBadgeCenter(r)
                val br = 10f * d
                fillPaint.color = android.graphics.Color.rgb(239, 68, 68)
                canvas.drawCircle(bx, by, br, fillPaint)
                drawCenteredText(
                    canvas,
                    "×",
                    RectF(bx - br, by - br, bx + br, by + br),
                    13.5f * d,
                    android.graphics.Color.WHITE,
                )
            }
        }
    }

    private fun drawShapePath(canvas: Canvas, shape: VirtualControlShape, r: RectF, paint: Paint) {
        when (shape) {
            VirtualControlShape.circle -> canvas.drawOval(r, paint)
            VirtualControlShape.capsule -> {
                val radius = min(r.width(), r.height()) * 0.5f
                canvas.drawRoundRect(r, radius, radius, paint)
            }
            VirtualControlShape.roundedRect -> {
                val radius = min(r.width(), r.height()) * 0.24f
                canvas.drawRoundRect(r, radius, radius, paint)
            }
        }
    }

    private fun accentColorForGamepad(btn: VirtualGamepadButton?): Int = when (btn) {
        VirtualGamepadButton.A -> android.graphics.Color.rgb(34, 197, 94)
        VirtualGamepadButton.B -> android.graphics.Color.rgb(239, 68, 68)
        VirtualGamepadButton.X -> android.graphics.Color.rgb(36, 133, 255)
        VirtualGamepadButton.Y -> android.graphics.Color.rgb(245, 184, 36)
        VirtualGamepadButton.LB,
        VirtualGamepadButton.RB,
        VirtualGamepadButton.LT,
        VirtualGamepadButton.RT -> android.graphics.Color.rgb(99, 102, 241)
        VirtualGamepadButton.DPAD_UP,
        VirtualGamepadButton.DPAD_DOWN,
        VirtualGamepadButton.DPAD_LEFT,
        VirtualGamepadButton.DPAD_RIGHT -> android.graphics.Color.rgb(20, 184, 166)
        else -> android.graphics.Color.rgb(64, 87, 128)
    }

    private fun drawJoystick(
        canvas: Canvas,
        rect: RectF,
        item: VirtualControlItem,
        active: VirtualKeymapRuntimeController.ActiveTouchState?,
        alpha: Float,
        isXboxStick: Boolean,
    ) {
        val d = densityPx
        val cx = active?.originX ?: rect.centerX()
        val cy = active?.originY ?: rect.centerY()
        val radius = rect.width() * 0.5f
        val baseRect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)

        fillPaint.color = android.graphics.Color.argb((0.42f * alpha * 255).toInt(), 20, 26, 38)
        canvas.drawOval(baseRect, fillPaint)

        val innerRect = RectF(baseRect).apply { inset(2.5f * d, 2.5f * d) }
        strokePaint.pathEffect = null
        strokePaint.color = android.graphics.Color.argb((0.14f * alpha * 255).toInt(), 255, 255, 255)
        strokePaint.strokeWidth = 1f * d
        canvas.drawOval(innerRect, strokePaint)

        val activeSprint = active?.activeSprint == true
        strokePaint.color = when {
            isXboxStick && active != null -> android.graphics.Color.rgb(34, 197, 94)
            activeSprint -> android.graphics.Color.rgb(249, 115, 22)
            else -> android.graphics.Color.argb((0.46f * alpha * 255).toInt(), 255, 255, 255)
        }
        strokePaint.strokeWidth = if (activeSprint || (isXboxStick && active != null)) 2.4f * d else 1.6f * d
        canvas.drawOval(baseRect, strokePaint)

        val lblColor = android.graphics.Color.argb((0.58f * alpha * 255).toInt(), 255, 255, 255)
        if (!isXboxStick) {
            drawCenteredText(canvas, "W", RectF(cx - 12f * d, baseRect.top + 6f * d, cx + 12f * d, baseRect.top + 22f * d), 10.5f * d, lblColor)
            drawCenteredText(canvas, "S", RectF(cx - 12f * d, baseRect.bottom - 22f * d, cx + 12f * d, baseRect.bottom - 6f * d), 10.5f * d, lblColor)
            drawCenteredText(canvas, "A", RectF(baseRect.left + 6f * d, cy - 8f * d, baseRect.left + 26f * d, cy + 8f * d), 10.5f * d, lblColor)
            drawCenteredText(canvas, "D", RectF(baseRect.right - 26f * d, cy - 8f * d, baseRect.right - 6f * d, cy + 8f * d), 10.5f * d, lblColor)
        }

        var knobX = cx
        var knobY = cy
        if (active != null) {
            val maxOffset = radius * 0.62f
            val dx = active.currentX - cx
            val dy = active.currentY - cy
            val dist = hypot(dx, dy)
            val scale = if (dist > maxOffset) maxOffset / dist.coerceAtLeast(0.001f) else 1f
            knobX = cx + dx * scale
            knobY = cy + dy * scale
        }
        val knobR = radius * 0.36f
        val knobRect = RectF(knobX - knobR, knobY - knobR, knobX + knobR, knobY + knobR)
        val knobBaseColor = when {
            isXboxStick -> android.graphics.Color.rgb(34, 197, 94)
            activeSprint -> android.graphics.Color.rgb(249, 115, 22)
            else -> android.graphics.Color.rgb(41, 133, 255)
        }
        fillPaint.color = withAlpha(knobBaseColor, 0.78f * alpha)
        canvas.drawOval(knobRect, fillPaint)
        strokePaint.color = android.graphics.Color.argb((0.78f * alpha * 255).toInt(), 255, 255, 255)
        strokePaint.strokeWidth = 1.6f * d
        canvas.drawOval(knobRect, strokePaint)

        if (isXboxStick) {
            drawCenteredText(canvas, item.gamepadSide?.shortLabel ?: item.label, knobRect, 11f * d, android.graphics.Color.WHITE)
        }
    }

    private fun drawStyledButton(
        canvas: Canvas,
        r: RectF,
        shape: VirtualControlShape,
        label: String,
        pressed: Boolean,
        toggled: Boolean,
        accent: Int,
        alpha: Float,
        badge: String?,
    ) {
        val d = densityPx
        val drawRect = RectF(r).apply {
            if (pressed) inset(2f * d, 2f * d)
        }
        fillPaint.color = if (pressed) {
            withAlpha(accent, 0.80f)
        } else {
            android.graphics.Color.argb((0.52f * alpha * 255).toInt(), 26, 31, 46)
        }
        drawShapePath(canvas, shape, drawRect, fillPaint)

        val innerRect = RectF(drawRect).apply { inset(1.8f * d, 1.8f * d) }
        strokePaint.pathEffect = null
        strokePaint.color = android.graphics.Color.argb(
            ((if (pressed) 0.45f else 0.18f * alpha) * 255).toInt(),
            255,
            255,
            255,
        )
        strokePaint.strokeWidth = 1f * d
        drawShapePath(canvas, shape, innerRect, strokePaint)

        strokePaint.color = if (toggled) {
            android.graphics.Color.rgb(56, 189, 248)
        } else if (pressed) {
            android.graphics.Color.WHITE
        } else {
            withAlpha(accent, 0.58f * alpha)
        }
        strokePaint.strokeWidth = (if (pressed || toggled) 2.2f else 1.5f) * d
        drawShapePath(canvas, shape, drawRect, strokePaint)

        val minDim = min(drawRect.width(), drawRect.height())
        val fontSize = (minDim * 0.25f).coerceIn(9.5f * d, 14.5f * d)
        val textRect = RectF(drawRect).apply { inset(4f * d, 3f * d) }
        drawCenteredText(
            canvas,
            label,
            textRect,
            fontSize,
            android.graphics.Color.argb(
                ((if (pressed) 1f else maxOf(0.88f, alpha)) * 255).toInt(),
                255,
                255,
                255,
            ),
        )

        if (badge != null) {
            val bRect = RectF(drawRect.right - 15f * d, drawRect.bottom - 15f * d, drawRect.right - 2f * d, drawRect.bottom - 2f * d)
            drawCenteredText(canvas, badge, bRect, 9.5f * d, android.graphics.Color.argb(230, 56, 189, 248))
        }
        if (toggled) {
            fillPaint.color = android.graphics.Color.rgb(56, 189, 248)
            canvas.drawCircle(drawRect.left + 8f * d, drawRect.top + 8f * d, 3f * d, fillPaint)
        }
    }

    private fun drawCrosshair(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        val d = densityPx
        val half = size * 0.5f
        val gap = maxOf(2.5f * d, size * 0.15f)
        strokePaint.pathEffect = null
        strokePaint.color = withAlpha(color, 0.90f)
        strokePaint.strokeWidth = 1.8f * d
        canvas.drawLine(cx - half, cy, cx - gap, cy, strokePaint)
        canvas.drawLine(cx + gap, cy, cx + half, cy, strokePaint)
        canvas.drawLine(cx, cy - half, cx, cy - gap, strokePaint)
        canvas.drawLine(cx, cy + gap, cx, cy + half, strokePaint)
    }

    private fun drawCenteredText(canvas: Canvas, text: String, rect: RectF, sizePx: Float, color: Int) {
        if (text.isEmpty()) return
        textPaint.color = color
        textPaint.textSize = sizePx
        val fm = textPaint.fontMetrics
        val baseline = rect.centerY() - (fm.ascent + fm.descent) * 0.5f
        val available = (rect.width() - 4f).coerceAtLeast(8f)
        val measured = textPaint.measureText(text)
        if (measured > available && text.length > 2) {
            val scaled = (sizePx * (available / measured)).coerceAtLeast(8f * densityPx)
            textPaint.textSize = scaled
            val fmScaled = textPaint.fontMetrics
            canvas.drawText(text, rect.centerX(), rect.centerY() - (fmScaled.ascent + fmScaled.descent) * 0.5f, textPaint)
        } else {
            canvas.drawText(text, rect.centerX(), baseline, textPaint)
        }
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return android.graphics.Color.argb(
            a,
            android.graphics.Color.red(color),
            android.graphics.Color.green(color),
            android.graphics.Color.blue(color),
        )
    }
}

private sealed class KeymapEditorModal {
    data object AddWidget : KeymapEditorModal()
    data class RebindPcKey(val itemId: String) : KeymapEditorModal()
    data class RebindGamepadButton(val itemId: String) : KeymapEditorModal()
    data class ComboBuilder(val itemId: String) : KeymapEditorModal()
    data class MacroEditor(val itemId: String) : KeymapEditorModal()
    data object JsonTransfer : KeymapEditorModal()
}

private enum class KeyPickerTab(val title: String) {
    MAIN_KEYBOARD("主键盘"),
    FUNC_AND_NAV("功能/方向键"),
    MOUSE_AND_PRO("鼠标"),
    XBOX_GAMEPAD("Xbox 手柄"),
}

private enum class KeyPickerMode {
    ADD_WIDGET,
    PC_KEY_ONLY,
    GAMEPAD_ONLY,
}

/**
 * Synchronizes runtime keymap state to [MultiTouchGameOverlayView] inside `StreamVideoContainer`
 * and renders the Pro v2 Visual Keymap Editor UI when [editMode] is active.
 */
@Composable
fun VirtualControlsOverlay(
    manager: StrataSessionManager,
    store: VirtualProfileStore,
    editMode: Boolean,
    showControls: Boolean,
    isPhoneLandscape: Boolean,
    canControl: Boolean,
    onExitEdit: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalStrataPalette.current
    val profiles by store.profilesFlow.collectAsState()
    val selectedIdx by store.selectedIndexFlow.collectAsState()
    val profile = profiles.getOrElse(selectedIdx.coerceIn(0, (profiles.size - 1).coerceAtLeast(0))) {
        store.currentProfile
    }

    var selectedItemId by remember(editMode) { mutableStateOf<String?>(null) }
    var snapToGrid by remember { mutableStateOf(true) }
    var activeModal by remember { mutableStateOf<KeymapEditorModal?>(null) }
    var profileMenuOpen by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var renameDraft by remember { mutableStateOf("") }
    var renameError by remember { mutableStateOf<String?>(null) }
    var jsonDraft by remember { mutableStateOf("") }
    var jsonStatus by remember { mutableStateOf<String?>(null) }

    val overlayActive = editMode || (showControls && canControl)

    fun updateItem(itemId: String, transform: (VirtualControlItem) -> VirtualControlItem) {
        store.updateItems(isPhoneLandscape) { items ->
            items.map { if (it.id == itemId) transform(it) else it }
        }
    }

    val attachEpoch by manager.overlayAttachEpoch.collectAsState()
    LaunchedEffect(
        attachEpoch,
        overlayActive,
        profile,
        isPhoneLandscape,
        editMode,
        canControl,
        snapToGrid,
        selectedItemId,
    ) {
        val ov = manager.getGameOverlayView() ?: return@LaunchedEffect
        ov.onItemSelected = { id -> selectedItemId = id }
        ov.onItemMoved = { id, nx, ny ->
            updateItem(id) { it.copy(x = nx, y = ny) }
        }
        ov.onItemTargetMoved = { id, tx, ty ->
            updateItem(id) { it.copy(targetXNorm = tx, targetYNorm = ty) }
        }
        ov.onItemDeleteRequested = { id ->
            store.updateItems(isPhoneLandscape) { list -> list.filterNot { it.id == id } }
            if (selectedItemId == id) selectedItemId = null
        }
        ov.applyState(
            active = overlayActive,
            profile = profile,
            isCompactPhone = isPhoneLandscape,
            editMode = editMode,
            canControl = canControl,
            snapToGrid = snapToGrid,
            selectedItemId = selectedItemId,
        )
    }

    DisposableEffect(manager) {
        onDispose {
            val ov = manager.getGameOverlayView()
            if (ov != null) {
                ov.releaseAllActiveTouches()
                ov.editMode = false
                ov.visibility = View.GONE
            }
        }
    }

    if (!editMode) return

    val activeItems = profile.activeItems(isPhoneLandscape)
    val selectedItem = selectedItemId?.let { sel -> activeItems.firstOrNull { it.id == sel } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .displayCutoutPadding(),
    ) {
        // Top Editor Productivity Bar
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            shape = CircleShape,
            color = Color(0xE8101522),
            border = BorderStroke(1.dp, Color(0x30FFFFFF)),
            shadowElevation = 14.dp,
        ) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "键位编辑 · ${if (isPhoneLandscape) "手机布局" else "平板布局"}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )

                // Profile Selector Menu
                Box {
                    Row(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color(0x22FFFFFF))
                            .clickable { profileMenuOpen = true }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, tint = p.cyan, modifier = Modifier.size(14.dp))
                        Text(profile.name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(15.dp))
                    }
                    DropdownMenu(
                        expanded = profileMenuOpen,
                        onDismissRequest = { profileMenuOpen = false },
                    ) {
                        profiles.forEachIndexed { idx, prof ->
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(prof.name, fontWeight = if (idx == selectedIdx) FontWeight.Bold else FontWeight.Normal)
                                        if (idx == selectedIdx) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, tint = p.brand, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                },
                                onClick = {
                                    profileMenuOpen = false
                                    selectedItemId = null
                                    store.selectProfile(idx)
                                },
                            )
                        }
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("新建空白方案") },
                            onClick = {
                                profileMenuOpen = false
                                selectedItemId = null
                                store.createProfile(copyCurrent = false)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("复制当前方案") },
                            onClick = {
                                profileMenuOpen = false
                                selectedItemId = null
                                store.createProfile(copyCurrent = true)
                            },
                        )
                        if (!store.currentProfileIsBuiltIn) {
                            DropdownMenuItem(
                                text = { Text("重命名当前方案") },
                                onClick = {
                                    profileMenuOpen = false
                                    renameDraft = profile.name
                                    renameError = null
                                    showRenameDialog = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("删除当前方案", color = p.danger) },
                                onClick = {
                                    profileMenuOpen = false
                                    showDeleteConfirm = true
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("重置全部内置方案", color = p.danger) },
                            onClick = {
                                profileMenuOpen = false
                                selectedItemId = null
                                store.resetToBuiltInDefaults()
                            },
                        )
                    }
                }

                // Opacity Slider
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "透明 ${(profile.opacity * 100).roundToInt()}%",
                        color = Color.White.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Slider(
                        value = profile.opacity.toFloat(),
                        onValueChange = { op ->
                            store.updateCurrentProfile { it.copy(opacity = op.toDouble()) }
                        },
                        valueRange = 0.20f..1.0f,
                        modifier = Modifier
                            .width(84.dp)
                            .height(28.dp),
                        colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                    )
                }

                // Snap-to-grid 2.5% toggle
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(if (snapToGrid) p.brand else Color(0x28FFFFFF))
                        .clickable { snapToGrid = !snapToGrid }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Rounded.GridOn, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                    Text("吸附网格", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }

                // Add Widget
                Button(
                    onClick = { activeModal = KeymapEditorModal.AddWidget },
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 4.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = p.brand),
                    modifier = Modifier.height(30.dp),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("添加控件", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }

                // Import / Export JSON
                OutlinedButton(
                    onClick = {
                        jsonDraft = store.exportCurrentProfileJSON()
                        jsonStatus = null
                        activeModal = KeymapEditorModal.JsonTransfer
                    },
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 4.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, Color(0x55FFFFFF)),
                    modifier = Modifier.height(30.dp),
                ) {
                    Text("导入/导出", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }

                // Done
                Button(
                    onClick = {
                        store.save()
                        selectedItemId = null
                        onExitEdit()
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = p.online),
                    modifier = Modifier.height(30.dp),
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("完成", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Bottom Per-Widget Inspector Bar
        if (selectedItem != null) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                shape = RoundedCornerShape(18.dp),
                color = Color(0xEB101522),
                border = BorderStroke(1.dp, Color(0x34FFFFFF)),
                shadowElevation = 14.dp,
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Label Edit
                    Box(
                        modifier = Modifier
                            .width(82.dp)
                            .height(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x22FFFFFF))
                            .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (selectedItem.label.isEmpty()) {
                            Text("标签", color = Color.White.copy(alpha = 0.45f), fontSize = 11.5.sp)
                        }
                        BasicTextField(
                            value = selectedItem.label,
                            onValueChange = { v -> updateItem(selectedItem.id) { it.copy(label = v.take(16)) } },
                            singleLine = true,
                            textStyle = TextStyle(color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                            cursorBrush = SolidColor(p.cyan),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    // Shape Picker
                    if (supportsShapePicker(selectedItem.kind)) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x1EFFFFFF))
                                .padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            VirtualControlShape.entries.forEach { sh ->
                                val active = selectedItem.shape == sh
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (active) p.brand else Color.Transparent)
                                        .clickable { updateItem(selectedItem.id) { it.copy(shape = sh) } }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        sh.displayName,
                                        color = if (active) Color.White else Color.White.copy(alpha = 0.72f),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }

                    // Size (or Width + Height for lookPad)
                    if (selectedItem.kind == VirtualControlKind.lookPad) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("宽 ${selectedItem.size.roundToInt()}", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            Slider(
                                value = selectedItem.size.toFloat().coerceIn(80f, 420f),
                                onValueChange = { w -> updateItem(selectedItem.id) { it.copy(size = w.toDouble()) } },
                                valueRange = 80f..420f,
                                modifier = Modifier
                                    .width(86.dp)
                                    .height(28.dp),
                                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                            )
                        }
                        val hVal = (selectedItem.heightSize ?: selectedItem.size).toFloat().coerceIn(80f, 360f)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("高 ${hVal.roundToInt()}", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            Slider(
                                value = hVal,
                                onValueChange = { h -> updateItem(selectedItem.id) { it.copy(heightSize = h.toDouble()) } },
                                valueRange = 80f..360f,
                                modifier = Modifier
                                    .width(86.dp)
                                    .height(28.dp),
                                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                            )
                        }
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("大小 ${selectedItem.size.roundToInt()}", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            Slider(
                                value = selectedItem.size.toFloat().coerceIn(26f, 200f),
                                onValueChange = { s -> updateItem(selectedItem.id) { it.copy(size = s.toDouble()) } },
                                valueRange = 26f..200f,
                                modifier = Modifier
                                    .width(86.dp)
                                    .height(28.dp),
                                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                            )
                        }
                    }

                    // Per-item Opacity
                    val effectiveOp = (selectedItem.itemOpacity ?: profile.opacity).toFloat().coerceIn(0.20f, 1.0f)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("透明 ${(effectiveOp * 100).roundToInt()}%", color = Color.White.copy(alpha = 0.85f), fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                        Slider(
                            value = effectiveOp,
                            onValueChange = { op -> updateItem(selectedItem.id) { it.copy(itemOpacity = op.toDouble()) } },
                            valueRange = 0.20f..1.0f,
                            modifier = Modifier
                                .width(76.dp)
                                .height(28.dp),
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                        )
                        if (selectedItem.itemOpacity != null) {
                            Text(
                                "全局",
                                color = p.cyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x26FFFFFF))
                                    .clickable { updateItem(selectedItem.id) { it.copy(itemOpacity = null) } }
                                    .padding(horizontal = 6.dp, vertical = 4.dp),
                            )
                        }
                    }

                    // Trigger Mode (hold / toggle / turbo)
                    if (supportsTriggerMode(selectedItem.kind)) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x1EFFFFFF))
                                .padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            listOf(
                                KeyTriggerMode.hold to "按住",
                                KeyTriggerMode.toggle to "切换",
                                KeyTriggerMode.turbo to "连发",
                            ).forEach { (mode, title) ->
                                val active = selectedItem.triggerMode == mode
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (active) p.brand else Color.Transparent)
                                        .clickable { updateItem(selectedItem.id) { it.copy(triggerMode = mode) } }
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        title,
                                        color = if (active) Color.White else Color.White.copy(alpha = 0.72f),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }

                        if (selectedItem.triggerMode == KeyTriggerMode.turbo) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    "${selectedItem.turboHz.roundToInt()}Hz",
                                    color = p.cyan,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                                Slider(
                                    value = selectedItem.turboHz.toFloat().coerceIn(2f, 30f),
                                    onValueChange = { hz -> updateItem(selectedItem.id) { it.copy(turboHz = hz.toDouble()) } },
                                    valueRange = 2f..30f,
                                    modifier = Modifier
                                        .width(74.dp)
                                        .height(28.dp),
                                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                                )
                            }
                        }
                    }

                    // dragToAim toggle
                    if (selectedItem.kind == VirtualControlKind.keyButton ||
                        selectedItem.kind == VirtualControlKind.mouseButton
                    ) {
                        InspectorTogglePill(
                            title = "拖动控视角",
                            active = selectedItem.dragToAim,
                            onClick = { updateItem(selectedItem.id) { it.copy(dragToAim = !it.dragToAim) } },
                        )
                    }

                    // Joystick toggles
                    if (selectedItem.kind == VirtualControlKind.wasdJoystick) {
                        InspectorTogglePill(
                            title = "外圈冲刺",
                            active = selectedItem.outerSprintShift,
                            onClick = { updateItem(selectedItem.id) { it.copy(outerSprintShift = !it.outerSprintShift) } },
                        )
                    }
                    if (selectedItem.kind == VirtualControlKind.wasdJoystick ||
                        selectedItem.kind == VirtualControlKind.gamepadStick
                    ) {
                        InspectorTogglePill(
                            title = "浮动中心",
                            active = selectedItem.floatingOrigin,
                            onClick = { updateItem(selectedItem.id) { it.copy(floatingOrigin = !it.floatingOrigin) } },
                        )
                    }

                    // Bind Key / Edit Combo / Edit Macro
                    when (selectedItem.kind) {
                        VirtualControlKind.keyButton,
                        VirtualControlKind.mobaSkillWheel -> {
                            InspectorActionPill("绑定按键", p.brand) {
                                activeModal = KeymapEditorModal.RebindPcKey(selectedItem.id)
                            }
                        }
                        VirtualControlKind.gamepadButton -> {
                            InspectorActionPill("绑定手柄键", p.brand) {
                                activeModal = KeymapEditorModal.RebindGamepadButton(selectedItem.id)
                            }
                        }
                        VirtualControlKind.comboKeys -> {
                            InspectorActionPill("编辑组合键", Color(0xFF8B5CF6)) {
                                activeModal = KeymapEditorModal.ComboBuilder(selectedItem.id)
                            }
                        }
                        VirtualControlKind.macroSequence -> {
                            InspectorActionPill("编辑宏步骤", Color(0xFFF97316)) {
                                activeModal = KeymapEditorModal.MacroEditor(selectedItem.id)
                            }
                        }
                        VirtualControlKind.screenTap -> {
                            Text(
                                "拖动◎选点",
                                color = p.cyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        else -> Unit
                    }

                    // 1-tap Duplicate
                    InspectorActionPill("复制", Color(0xFF4F46E5)) {
                        val copyId = store.duplicateItem(selectedItem.id, isPhoneLandscape)
                        if (copyId != null) selectedItemId = copyId
                    }

                    // Delete
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(p.danger)
                            .clickable {
                                store.updateItems(isPhoneLandscape) { list -> list.filterNot { it.id == selectedItem.id } }
                                selectedItemId = null
                            }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                    ) {
                        Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }

    // Rename Dialog
    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = Color(0xFF1A1F2E),
            title = { Text("重命名方案", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = renameDraft,
                        onValueChange = { renameDraft = it; renameError = null },
                        singleLine = true,
                        label = { Text("方案名称") },
                    )
                    renameError?.let { Text(it, color = p.danger, fontSize = 12.sp) }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (store.renameCurrentProfile(renameDraft)) {
                            showRenameDialog = false
                        } else {
                            renameError = "请输入 1–64 个字符且不重复的方案名称"
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("取消") }
            },
        )
    }

    // Delete Confirmation Dialog
    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = Color(0xFF1A1F2E),
            title = { Text("删除当前方案？", color = Color.White, fontWeight = FontWeight.Bold) },
            text = { Text("删除「${profile.name}」后将无法恢复。", color = Color(0xFF94A3B8), fontSize = 13.sp) },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        selectedItemId = null
                        store.deleteCurrentProfile()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = p.danger),
                ) { Text("删除方案") }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            },
        )
    }

    // Active Editor Sheets / Dialogs
    when (val modal = activeModal) {
        is KeymapEditorModal.AddWidget -> {
            VisualKeyPickerDialog(
                mode = KeyPickerMode.ADD_WIDGET,
                onAddWidget = { newItem ->
                    store.updateItems(isPhoneLandscape) { it + newItem }
                    selectedItemId = newItem.id
                    activeModal = when (newItem.kind) {
                        VirtualControlKind.comboKeys -> KeymapEditorModal.ComboBuilder(newItem.id)
                        VirtualControlKind.macroSequence -> KeymapEditorModal.MacroEditor(newItem.id)
                        else -> null
                    }
                },
                onPickPcKey = {},
                onPickGamepadButton = {},
                onDismiss = { activeModal = null },
            )
        }
        is KeymapEditorModal.RebindPcKey -> {
            VisualKeyPickerDialog(
                mode = KeyPickerMode.PC_KEY_ONLY,
                onAddWidget = {},
                onPickPcKey = { entry ->
                    updateItem(modal.itemId) {
                        it.copy(
                            scancode = entry.scancode,
                            extended = entry.extended,
                            label = entry.label,
                        )
                    }
                    activeModal = null
                },
                onPickGamepadButton = {},
                onDismiss = { activeModal = null },
            )
        }
        is KeymapEditorModal.RebindGamepadButton -> {
            VisualKeyPickerDialog(
                mode = KeyPickerMode.GAMEPAD_ONLY,
                onAddWidget = {},
                onPickPcKey = {},
                onPickGamepadButton = { btn ->
                    updateItem(modal.itemId) {
                        it.copy(gamepadButton = btn, label = btn.shortLabel)
                    }
                    activeModal = null
                },
                onDismiss = { activeModal = null },
            )
        }
        is KeymapEditorModal.ComboBuilder -> {
            val item = activeItems.firstOrNull { it.id == modal.itemId }
            if (item != null) {
                ComboKeyBuilderDialog(
                    item = item,
                    onUpdate = { updated -> updateItem(modal.itemId) { updated } },
                    onDismiss = { activeModal = null },
                )
            } else {
                activeModal = null
            }
        }
        is KeymapEditorModal.MacroEditor -> {
            val item = activeItems.firstOrNull { it.id == modal.itemId }
            if (item != null) {
                MacroStepEditorDialog(
                    item = item,
                    onUpdate = { updated -> updateItem(modal.itemId) { updated } },
                    onDismiss = { activeModal = null },
                )
            } else {
                activeModal = null
            }
        }
        is KeymapEditorModal.JsonTransfer -> {
            JsonTransferDialog(
                jsonText = jsonDraft,
                statusText = jsonStatus,
                onJsonChange = { jsonDraft = it },
                onCopy = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("StrataKeymapV2", jsonDraft))
                    jsonStatus = "已复制到剪贴板（兼容 iOS / Android v2）"
                },
                onPaste = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                    if (!clip.isNullOrBlank()) {
                        jsonDraft = clip
                        jsonStatus = "已粘贴剪贴板内容，点击下方导入生效"
                    } else {
                        jsonStatus = "剪贴板为空"
                    }
                },
                onImport = {
                    if (store.importProfileJSON(jsonDraft)) {
                        selectedItemId = null
                        jsonStatus = "导入成功，已切换到新方案！"
                    } else {
                        jsonStatus = "JSON 格式无效，请检查内容"
                    }
                },
                onDismiss = { activeModal = null },
            )
        }
        null -> Unit
    }
}

@Composable
private fun InspectorTogglePill(
    title: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) p.brand else Color(0x24FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun InspectorActionPill(
    title: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tint)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(title, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

private fun supportsShapePicker(kind: VirtualControlKind): Boolean = when (kind) {
    VirtualControlKind.keyButton,
    VirtualControlKind.mouseButton,
    VirtualControlKind.mobaSkillWheel,
    VirtualControlKind.comboKeys,
    VirtualControlKind.macroSequence,
    VirtualControlKind.mouseWheel,
    VirtualControlKind.gamepadButton,
    VirtualControlKind.screenTap -> true
    VirtualControlKind.wasdJoystick,
    VirtualControlKind.lookPad,
    VirtualControlKind.crosshair,
    VirtualControlKind.gamepadStick -> false
}

private fun supportsTriggerMode(kind: VirtualControlKind): Boolean = when (kind) {
    VirtualControlKind.keyButton,
    VirtualControlKind.mouseButton,
    VirtualControlKind.gamepadButton,
    VirtualControlKind.screenTap -> true
    else -> false
}

// MARK: - Full Visual PC Keyboard, Function/Nav, Mouse & Pro Widgets, Xbox Gamepad Picker

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VisualKeyPickerDialog(
    mode: KeyPickerMode,
    onAddWidget: (VirtualControlItem) -> Unit,
    onPickPcKey: (PcKeySpecEntry) -> Unit,
    onPickGamepadButton: (VirtualGamepadButton) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    val availableTabs = when (mode) {
        KeyPickerMode.ADD_WIDGET -> KeyPickerTab.entries
        KeyPickerMode.PC_KEY_ONLY -> listOf(KeyPickerTab.MAIN_KEYBOARD, KeyPickerTab.FUNC_AND_NAV)
        KeyPickerMode.GAMEPAD_ONLY -> listOf(KeyPickerTab.XBOX_GAMEPAD)
    }
    var activeTab by remember(mode) { mutableStateOf(availableTabs.first()) }
    val title = when (mode) {
        KeyPickerMode.ADD_WIDGET -> "添加虚拟控件"
        KeyPickerMode.PC_KEY_ONLY -> "选择 PC 按键"
        KeyPickerMode.GAMEPAD_ONLY -> "选择 Xbox 手柄按键"
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF141927),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = Color.White)
                    }
                }

                if (availableTabs.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x1EFFFFFF))
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        availableTabs.forEach { tab ->
                            val selected = activeTab == tab
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) p.brand else Color.Transparent)
                                    .clickable { activeTab = tab }
                                    .padding(vertical = 7.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    tab.title,
                                    color = if (selected) Color.White else Color.White.copy(alpha = 0.72f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    when (activeTab) {
                        KeyPickerTab.MAIN_KEYBOARD -> {
                            Text("主键盘区（点击直接选取）", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            VisualKeyboardRow(PcKeyCatalog.numberRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    val shape = if (entry.widthWeight >= 1.4f) VirtualControlShape.capsule else VirtualControlShape.circle
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = shape))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                            VisualKeyboardRow(PcKeyCatalog.qwertyRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    val shape = if (entry.widthWeight >= 1.4f) VirtualControlShape.capsule else VirtualControlShape.circle
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = shape))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                            VisualKeyboardRow(PcKeyCatalog.asdfRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    val shape = if (entry.widthWeight >= 1.4f) VirtualControlShape.capsule else VirtualControlShape.circle
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = shape))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                            VisualKeyboardRow(PcKeyCatalog.zxcvRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    val shape = if (entry.widthWeight >= 1.4f) VirtualControlShape.capsule else VirtualControlShape.circle
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = shape))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                            VisualKeyboardRow(PcKeyCatalog.bottomModifierRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    val shape = if (entry.widthWeight >= 1.4f) VirtualControlShape.capsule else VirtualControlShape.circle
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = shape))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                        }
                        KeyPickerTab.FUNC_AND_NAV -> {
                            Text("Esc 与功能键 F1–F12", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            VisualKeyboardRow(PcKeyCatalog.functionRow) { entry ->
                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                    onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = VirtualControlShape.capsule))
                                } else {
                                    onPickPcKey(entry)
                                }
                            }
                            Text("方向与编辑导航键", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PcKeyCatalog.navigationAndArrows.forEach { entry ->
                                    VisualKeyGridChip(entry.label) {
                                        if (mode == KeyPickerMode.ADD_WIDGET) {
                                            onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5, shape = VirtualControlShape.roundedRect))
                                        } else {
                                            onPickPcKey(entry)
                                        }
                                    }
                                }
                            }
                            Text("小键盘 Numpad", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PcKeyCatalog.numpadKeys.forEach { entry ->
                                    VisualKeyGridChip(entry.label) {
                                        if (mode == KeyPickerMode.ADD_WIDGET) {
                                            onAddWidget(VirtualControlItem.key(entry.label, entry.scancode, entry.extended, 0.5, 0.5))
                                        } else {
                                            onPickPcKey(entry)
                                        }
                                    }
                                }
                            }
                        }
                        KeyPickerTab.MOUSE_AND_PRO -> {
                            Text("鼠标按键与滚轮", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                WidgetTile("鼠标左键 (LMB)", Icons.Rounded.Mouse) {
                                    onAddWidget(VirtualControlItem.mouse("左键", button = 1, x = 0.5, y = 0.5, dragToAim = true))
                                }
                                WidgetTile("鼠标右键 (RMB)", Icons.Rounded.Mouse) {
                                    onAddWidget(VirtualControlItem.mouse("右键", button = 2, x = 0.5, y = 0.5))
                                }
                                WidgetTile("鼠标中键 (MMB)", Icons.Rounded.Mouse) {
                                    onAddWidget(VirtualControlItem.mouse("中键", button = 3, x = 0.5, y = 0.5))
                                }
                                WidgetTile("侧键 X1 (后退)", Icons.Rounded.Mouse) {
                                    onAddWidget(VirtualControlItem.mouse("侧键X1", button = 4, x = 0.5, y = 0.5, shape = VirtualControlShape.capsule))
                                }
                                WidgetTile("侧键 X2 (前进)", Icons.Rounded.Mouse) {
                                    onAddWidget(VirtualControlItem.mouse("侧键X2", button = 5, x = 0.5, y = 0.5, shape = VirtualControlShape.capsule))
                                }
                                WidgetTile("滚轮向上", Icons.Rounded.ArrowUpward) {
                                    onAddWidget(VirtualControlItem.wheel("滚轮↑", delta = 120, x = 0.5, y = 0.4))
                                }
                                WidgetTile("滚轮向下", Icons.Rounded.ArrowDownward) {
                                    onAddWidget(VirtualControlItem.wheel("滚轮↓", delta = -120, x = 0.5, y = 0.6))
                                }
                            }
                            Text("高级交互组件", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                WidgetTile("WASD 摇杆", Icons.Rounded.Gamepad) {
                                    onAddWidget(VirtualControlItem.joystick(x = 0.2, y = 0.65, outerSprint = true))
                                }
                                WidgetTile("透明 3D 视角区", Icons.Rounded.TouchApp) {
                                    onAddWidget(VirtualControlItem.lookPad(x = 0.65, y = 0.45))
                                }
                                WidgetTile("MOBA 技能轮盘", Icons.Rounded.Tune) {
                                    onAddWidget(VirtualControlItem.skillWheel("Q", scancode = 0x10, x = 0.72, y = 0.72))
                                }
                                WidgetTile("屏幕定点点击", Icons.Rounded.TouchApp) {
                                    onAddWidget(VirtualControlItem.screenTap("定点", x = 0.5, y = 0.72, targetX = 0.5, targetY = 0.5))
                                }
                                WidgetTile("组合热键 (Combo)", Icons.Rounded.Keyboard) {
                                    onAddWidget(VirtualControlItem.combo("切窗", scancodes = listOf(0x38, 0x0F), x = 0.5, y = 0.5))
                                }
                                WidgetTile("一键宏序列 (Macro)", Icons.Rounded.Tune) {
                                    onAddWidget(
                                        VirtualControlItem.macro(
                                            "宏连招",
                                            steps = listOf(
                                                MacroStep(label = "左键", scancode = 0, extended = false, mouseButton = 1, holdMs = 45, delayAfterMs = 120),
                                                MacroStep(label = "右键", scancode = 0, extended = false, mouseButton = 2, holdMs = 50, delayAfterMs = 60),
                                            ),
                                            x = 0.55,
                                            y = 0.55,
                                        ),
                                    )
                                }
                                WidgetTile("屏幕中心准星", Icons.Rounded.Add) {
                                    onAddWidget(VirtualControlItem.crosshair())
                                }
                            }
                        }
                        KeyPickerTab.XBOX_GAMEPAD -> {
                            if (mode == KeyPickerMode.ADD_WIDGET) {
                                Text("模拟摇杆", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    WidgetTile("左摇杆 (LS)", Icons.Rounded.Gamepad) {
                                        onAddWidget(VirtualControlItem.gamepadStick(VirtualGamepadSide.left, x = 0.16, y = 0.65))
                                    }
                                    WidgetTile("右摇杆 (RS)", Icons.Rounded.Gamepad) {
                                        onAddWidget(VirtualControlItem.gamepadStick(VirtualGamepadSide.right, x = 0.70, y = 0.72))
                                    }
                                }
                            }
                            Text("Xbox 手柄按键（XInput 原生映射）", color = Color.White.copy(alpha = 0.65f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                VirtualGamepadButton.entries.forEach { btn ->
                                    Box(
                                        modifier = Modifier
                                            .widthIn(min = 92.dp)
                                            .height(38.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(p.brand.copy(alpha = 0.22f))
                                            .border(1.dp, p.brand.copy(alpha = 0.45f), RoundedCornerShape(9.dp))
                                            .clickable {
                                                if (mode == KeyPickerMode.ADD_WIDGET) {
                                                    val shape = if (
                                                        btn == VirtualGamepadButton.LB ||
                                                        btn == VirtualGamepadButton.RB ||
                                                        btn == VirtualGamepadButton.LT ||
                                                        btn == VirtualGamepadButton.RT ||
                                                        btn == VirtualGamepadButton.START ||
                                                        btn == VirtualGamepadButton.BACK
                                                    ) {
                                                        VirtualControlShape.capsule
                                                    } else {
                                                        VirtualControlShape.circle
                                                    }
                                                    onAddWidget(VirtualControlItem.gamepadBtn(btn, x = 0.5, y = 0.5, size = 54.0, shape = shape))
                                                } else {
                                                    onPickGamepadButton(btn)
                                                }
                                            }
                                            .padding(horizontal = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(btn.displayName, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VisualKeyboardRow(
    entries: List<PcKeySpecEntry>,
    selectedScancodes: Set<Int> = emptySet(),
    onTap: (PcKeySpecEntry) -> Unit,
) {
    val p = LocalStrataPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        entries.forEach { entry ->
            val selected = entry.scancode in selectedScancodes
            Box(
                modifier = Modifier
                    .weight(entry.widthWeight)
                    .height(36.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (selected) p.brand else Color(0x22FFFFFF))
                    .border(
                        1.dp,
                        if (selected) Color.White.copy(alpha = 0.7f) else Color(0x28FFFFFF),
                        RoundedCornerShape(7.dp),
                    )
                    .clickable { onTap(entry) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    entry.label,
                    color = Color.White,
                    fontSize = if (entry.label.length > 3) 9.5.sp else 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun VisualKeyGridChip(
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Box(
        modifier = Modifier
            .widthIn(min = 56.dp)
            .height(34.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (selected) p.brand else Color(0x22FFFFFF))
            .border(1.dp, if (selected) Color.White else Color(0x28FFFFFF), RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun WidgetTile(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Row(
        modifier = Modifier
            .widthIn(min = 128.dp)
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(p.brand.copy(alpha = 0.22f))
            .border(1.dp, p.brand.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, contentDescription = null, tint = p.cyan, modifier = Modifier.size(16.dp))
        Text(title, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

// MARK: - Visual Combo Key Builder Dialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComboKeyBuilderDialog(
    item: VirtualControlItem,
    onUpdate: (VirtualControlItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    fun syncCombo(nextCodes: List<Int>): VirtualControlItem {
        val joined = nextCodes.joinToString("+") { sc ->
            PcKeyCatalog.displayLabel(sc, PcKeyCatalog.defaultExtended(sc))
        }
        return item.copy(
            comboScancodes = nextCodes,
            label = if (joined.isNotEmpty()) joined else item.label,
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF141927),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("可视化组合键编辑", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                    ) { Text("完成", fontSize = 12.sp) }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("按键名称", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                    OutlinedTextField(
                        value = item.label,
                        onValueChange = { onUpdate(item.copy(label = it.take(16))) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("当前组合键序列（点击移除）：", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                        if (item.comboScancodes.isNotEmpty()) {
                            Text(
                                "清空",
                                color = p.cyan,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.clickable {
                                    onUpdate(item.copy(comboScancodes = emptyList()))
                                },
                            )
                        }
                    }
                    if (item.comboScancodes.isEmpty()) {
                        Text("请在下方键盘点选需要同时按下的按键（例如 Ctrl + Alt + Tab）", color = Color.White.copy(alpha = 0.55f), fontSize = 11.5.sp)
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item.comboScancodes.forEachIndexed { idx, sc ->
                                Row(
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(p.brand)
                                        .clickable {
                                            val next = item.comboScancodes.toMutableList().apply { removeAt(idx) }
                                            onUpdate(syncCombo(next))
                                        }
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(PcKeyCatalog.displayLabel(sc, PcKeyCatalog.defaultExtended(sc)), color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0x22FFFFFF))

                val selectedSet = item.comboScancodes.toSet()
                fun toggleKey(entry: PcKeySpecEntry) {
                    val next = item.comboScancodes.toMutableList()
                    val existing = next.indexOf(entry.scancode)
                    if (existing >= 0) {
                        next.removeAt(existing)
                    } else if (next.size < 6) {
                        next.add(entry.scancode)
                    }
                    onUpdate(syncCombo(next))
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    VisualKeyboardRow(PcKeyCatalog.functionRow, selectedSet, ::toggleKey)
                    VisualKeyboardRow(PcKeyCatalog.numberRow, selectedSet, ::toggleKey)
                    VisualKeyboardRow(PcKeyCatalog.qwertyRow, selectedSet, ::toggleKey)
                    VisualKeyboardRow(PcKeyCatalog.asdfRow, selectedSet, ::toggleKey)
                    VisualKeyboardRow(PcKeyCatalog.zxcvRow, selectedSet, ::toggleKey)
                    VisualKeyboardRow(PcKeyCatalog.bottomModifierRow, selectedSet, ::toggleKey)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PcKeyCatalog.navigationAndArrows.forEach { entry ->
                            VisualKeyGridChip(entry.label, selected = entry.scancode in selectedSet) {
                                toggleKey(entry)
                            }
                        }
                    }
                }
            }
        }
    }
}

// MARK: - Visual Macro Step Editor Dialog

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MacroStepEditorDialog(
    item: VirtualControlItem,
    onUpdate: (VirtualControlItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.90f),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF141927),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("可视化宏步骤编辑", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Button(
                        onClick = onDismiss,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                        modifier = Modifier.height(32.dp),
                    ) { Text("完成", fontSize = 12.sp) }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("宏名称", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
                        OutlinedTextField(
                            value = item.label,
                            onValueChange = { onUpdate(item.copy(label = it.take(16))) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    Text("执行步骤序列（按顺序触发）", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    if (item.macroSteps.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x16FFFFFF))
                                .padding(12.dp),
                        ) {
                            Text("暂无步骤，请在下方点击按键或鼠标动作添加步骤", color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
                        }
                    } else {
                        item.macroSteps.forEachIndexed { idx, step ->
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = Color(0x18FFFFFF),
                                border = BorderStroke(1.dp, Color(0x22FFFFFF)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            "#${idx + 1}",
                                            color = p.cyan,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(p.brand.copy(alpha = 0.25f))
                                                .padding(horizontal = 7.dp, vertical = 2.dp),
                                        )
                                        Text(step.label.ifEmpty { "动作" }, color = Color.White, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                                        Text(if (step.mouseButton > 0) "鼠标" else "键盘", color = Color.White.copy(alpha = 0.55f), fontSize = 11.sp)
                                        Spacer(Modifier.weight(1f))
                                        if (idx > 0) {
                                            IconButton(
                                                onClick = {
                                                    val list = item.macroSteps.toMutableList()
                                                    val tmp = list[idx]
                                                    list[idx] = list[idx - 1]
                                                    list[idx - 1] = tmp
                                                    onUpdate(item.copy(macroSteps = list))
                                                },
                                                modifier = Modifier.size(28.dp),
                                            ) {
                                                Icon(Icons.Rounded.ArrowUpward, contentDescription = "上移", tint = Color.White, modifier = Modifier.size(16.dp))
                                            }
                                        }
                                        if (idx + 1 < item.macroSteps.size) {
                                            IconButton(
                                                onClick = {
                                                    val list = item.macroSteps.toMutableList()
                                                    val tmp = list[idx]
                                                    list[idx] = list[idx + 1]
                                                    list[idx + 1] = tmp
                                                    onUpdate(item.copy(macroSteps = list))
                                                },
                                                modifier = Modifier.size(28.dp),
                                            ) {
                                                Icon(Icons.Rounded.ArrowDownward, contentDescription = "下移", tint = Color.White, modifier = Modifier.size(16.dp))
                                            }
                                        }
                                        IconButton(
                                            onClick = {
                                                val list = item.macroSteps.toMutableList().apply { removeAt(idx) }
                                                onUpdate(item.copy(macroSteps = list))
                                            },
                                            modifier = Modifier.size(28.dp),
                                        ) {
                                            Icon(Icons.Rounded.Delete, contentDescription = "删除步骤", tint = p.danger, modifier = Modifier.size(16.dp))
                                        }
                                    }

                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("按住 ${step.holdMs} ms", color = Color.White.copy(alpha = 0.8f), fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(92.dp))
                                        Slider(
                                            value = step.holdMs.toFloat().coerceIn(20f, 500f),
                                            onValueChange = { v ->
                                                val list = item.macroSteps.toMutableList()
                                                list[idx] = step.copy(holdMs = (v / 5f).roundToInt() * 5)
                                                onUpdate(item.copy(macroSteps = list))
                                            },
                                            valueRange = 20f..500f,
                                            modifier = Modifier.weight(1f),
                                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text("步后 ${step.delayAfterMs} ms", color = Color.White.copy(alpha = 0.8f), fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(92.dp))
                                        Slider(
                                            value = step.delayAfterMs.toFloat().coerceIn(0f, 1000f),
                                            onValueChange = { v ->
                                                val list = item.macroSteps.toMutableList()
                                                list[idx] = step.copy(delayAfterMs = (v / 10f).roundToInt() * 10)
                                                onUpdate(item.copy(macroSteps = list))
                                            },
                                            valueRange = 0f..1000f,
                                            modifier = Modifier.weight(1f),
                                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = p.cyan),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Text("添加鼠标动作", color = Color.White.copy(alpha = 0.7f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "鼠标左键" to 1,
                            "鼠标右键" to 2,
                            "鼠标中键" to 3,
                            "侧键 X1" to 4,
                            "侧键 X2" to 5,
                        ).forEach { (label, btn) ->
                            OutlinedButton(
                                onClick = {
                                    val next = item.macroSteps + MacroStep(label = label, scancode = 0, extended = false, mouseButton = btn, holdMs = 45, delayAfterMs = 80)
                                    onUpdate(item.copy(macroSteps = next))
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                modifier = Modifier.height(32.dp),
                            ) {
                                Text("+ $label", color = Color.White, fontSize = 11.5.sp)
                            }
                        }
                    }

                    Text("添加 PC 按键动作", color = Color.White.copy(alpha = 0.7f), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    val addKeyStep: (PcKeySpecEntry) -> Unit = { entry ->
                        val next = item.macroSteps + MacroStep(
                            label = entry.label,
                            scancode = entry.scancode,
                            extended = entry.extended,
                            mouseButton = 0,
                            holdMs = 45,
                            delayAfterMs = 80,
                        )
                        onUpdate(item.copy(macroSteps = next))
                    }
                    VisualKeyboardRow(PcKeyCatalog.functionRow, onTap = addKeyStep)
                    VisualKeyboardRow(PcKeyCatalog.numberRow, onTap = addKeyStep)
                    VisualKeyboardRow(PcKeyCatalog.qwertyRow, onTap = addKeyStep)
                    VisualKeyboardRow(PcKeyCatalog.asdfRow, onTap = addKeyStep)
                    VisualKeyboardRow(PcKeyCatalog.zxcvRow, onTap = addKeyStep)
                    VisualKeyboardRow(PcKeyCatalog.bottomModifierRow, onTap = addKeyStep)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PcKeyCatalog.navigationAndArrows.forEach { entry ->
                            VisualKeyGridChip(entry.label) { addKeyStep(entry) }
                        }
                    }
                }
            }
        }
    }
}

// MARK: - JSON Import / Export Dialog

@Composable
private fun JsonTransferDialog(
    jsonText: String,
    statusText: String?,
    onJsonChange: (String) -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onImport: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.84f),
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFF141927),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("键位配置导入 / 导出", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = onDismiss) { Text("完成") }
                }
                Text(
                    "支持 v2 跨端标准 JSON（与 iOS 端 100% 互通，同时兼容旧版 v1 配置导入）。",
                    color = Color.White.copy(alpha = 0.68f),
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = jsonText,
                    onValueChange = onJsonChange,
                    textStyle = TextStyle(color = Color.White, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
                statusText?.let {
                    Text(it, color = p.cyan, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("复制", fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = onPaste, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("粘贴", fontSize = 12.sp)
                    }
                    Button(onClick = onImport, modifier = Modifier.weight(1.3f)) {
                        Text("从内容导入新方案", fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun KeyboardShortcutBar(
    controller: TouchAndPeripheralController,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onSwitchToNativeIme: (() -> Unit)? = null,
    onSendClipboard: (() -> Unit)? = null,
    onSendCtrlAltDel: (() -> Unit)? = null,
) {
    val p = LocalStrataPalette.current
    var ctrlLatched by remember { mutableStateOf(false) }
    var altLatched by remember { mutableStateOf(false) }
    var shiftLatched by remember { mutableStateOf(false) }
    var winLatched by remember { mutableStateOf(false) }
    var showFullQwerty by remember { mutableStateOf(true) }
    var imeDraft by remember { mutableStateOf("") }

    fun releaseLatched() {
        if (winLatched) controller.sendVirtualKeyState(0x5B, 0x5B, false, extended = true)
        if (shiftLatched) controller.sendVirtualKeyState(0xA0, 0x2A, false)
        if (altLatched) controller.sendVirtualKeyState(0xA4, 0x38, false)
        if (ctrlLatched) controller.sendVirtualKeyState(0xA2, 0x1D, false)
        ctrlLatched = false
        altLatched = false
        shiftLatched = false
        winLatched = false
    }

    DisposableEffect(Unit) {
        onDispose { releaseLatched() }
    }

    fun sendWithLatchedMods(vk: Int, scan: Int, extended: Boolean = false) {
        if (ctrlLatched) controller.sendVirtualKeyState(0xA2, 0x1D, true)
        if (altLatched) controller.sendVirtualKeyState(0xA4, 0x38, true)
        if (shiftLatched) controller.sendVirtualKeyState(0xA0, 0x2A, true)
        if (winLatched) controller.sendVirtualKeyState(0x5B, 0x5B, true, extended = true)
        controller.sendVirtualKeyTap(vk, scan, extended)
        releaseLatched()
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        color = Color(0xEA121622),
        border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        shadowElevation = 14.dp,
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onSwitchToNativeIme != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = p.brand.copy(alpha = 0.25f),
                        border = BorderStroke(1.dp, p.brand.copy(alpha = 0.55f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onSwitchToNativeIme),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Rounded.Keyboard, contentDescription = null, tint = p.cyan, modifier = Modifier.size(14.dp))
                            Text("系统输入法", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x1EFFFFFF))
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (imeDraft.isEmpty()) {
                        Text("粘贴或输入中文直发到电脑…", color = Color(0x80FFFFFF), fontSize = 11.5.sp)
                    }
                    BasicTextField(
                        value = imeDraft,
                        onValueChange = { imeDraft = it },
                        singleLine = true,
                        textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                        cursorBrush = SolidColor(p.cyan),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (imeDraft.isNotEmpty()) {
                                    controller.sendUnicodeText(imeDraft)
                                    imeDraft = ""
                                }
                            },
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                IconButton(
                    onClick = {
                        if (imeDraft.isNotEmpty()) {
                            controller.sendUnicodeText(imeDraft)
                            imeDraft = ""
                        }
                    },
                    modifier = Modifier.size(32.dp),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "发送文本", tint = p.cyan, modifier = Modifier.size(18.dp))
                }
                TextButton(
                    onClick = { showFullQwerty = !showFullQwerty },
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(if (showFullQwerty) "仅快捷" else "65%键盘", color = p.cyan, fontSize = 11.sp)
                }
                IconButton(onClick = onClose, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "收起键盘", tint = Color.White, modifier = Modifier.size(18.dp))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                KeyCap("Esc") { sendWithLatchedMods(0x1B, 0x01) }
                KeyCap("Tab") { sendWithLatchedMods(0x09, 0x0F) }
                ModCap("Ctrl", ctrlLatched) { ctrlLatched = !ctrlLatched }
                ModCap("Alt", altLatched) { altLatched = !altLatched }
                ModCap("Shift", shiftLatched) { shiftLatched = !shiftLatched }
                ModCap("Win", winLatched) { winLatched = !winLatched }
                KeyCap("Del") { sendWithLatchedMods(0x2E, 0x53, true) }
                KeyCap("←") { sendWithLatchedMods(0x25, 0x4B, true) }
                KeyCap("↑") { sendWithLatchedMods(0x26, 0x48, true) }
                KeyCap("↓") { sendWithLatchedMods(0x28, 0x50, true) }
                KeyCap("→") { sendWithLatchedMods(0x27, 0x4D, true) }
                if (onSendClipboard != null) {
                    KeyCap("同步剪贴板") { onSendClipboard() }
                }
                if (onSendCtrlAltDel != null) {
                    KeyCap("Ctrl+Alt+Del") { onSendCtrlAltDel() }
                }
                (1..12).forEach { f ->
                    val vk = 0x6F + f
                    val scan = if (f <= 10) 0x3A + f else if (f == 11) 0x57 else 0x58
                    KeyCap("F$f") { sendWithLatchedMods(vk, scan) }
                }
            }

            if (showFullQwerty) {
                val rows = remember {
                    listOf(
                        listOf("1" to KeyEvent.KEYCODE_1, "2" to KeyEvent.KEYCODE_2, "3" to KeyEvent.KEYCODE_3, "4" to KeyEvent.KEYCODE_4, "5" to KeyEvent.KEYCODE_5, "6" to KeyEvent.KEYCODE_6, "7" to KeyEvent.KEYCODE_7, "8" to KeyEvent.KEYCODE_8, "9" to KeyEvent.KEYCODE_9, "0" to KeyEvent.KEYCODE_0, "-" to KeyEvent.KEYCODE_MINUS, "=" to KeyEvent.KEYCODE_EQUALS, "⌫" to KeyEvent.KEYCODE_DEL),
                        listOf("Q" to KeyEvent.KEYCODE_Q, "W" to KeyEvent.KEYCODE_W, "E" to KeyEvent.KEYCODE_E, "R" to KeyEvent.KEYCODE_R, "T" to KeyEvent.KEYCODE_T, "Y" to KeyEvent.KEYCODE_Y, "U" to KeyEvent.KEYCODE_U, "I" to KeyEvent.KEYCODE_I, "O" to KeyEvent.KEYCODE_O, "P" to KeyEvent.KEYCODE_P, "[" to KeyEvent.KEYCODE_LEFT_BRACKET, "]" to KeyEvent.KEYCODE_RIGHT_BRACKET),
                        listOf("A" to KeyEvent.KEYCODE_A, "S" to KeyEvent.KEYCODE_S, "D" to KeyEvent.KEYCODE_D, "F" to KeyEvent.KEYCODE_F, "G" to KeyEvent.KEYCODE_G, "H" to KeyEvent.KEYCODE_H, "J" to KeyEvent.KEYCODE_J, "K" to KeyEvent.KEYCODE_K, "L" to KeyEvent.KEYCODE_L, ";" to KeyEvent.KEYCODE_SEMICOLON, "⏎" to KeyEvent.KEYCODE_ENTER),
                        listOf("Z" to KeyEvent.KEYCODE_Z, "X" to KeyEvent.KEYCODE_X, "C" to KeyEvent.KEYCODE_C, "V" to KeyEvent.KEYCODE_V, "B" to KeyEvent.KEYCODE_B, "N" to KeyEvent.KEYCODE_N, "M" to KeyEvent.KEYCODE_M, "," to KeyEvent.KEYCODE_COMMA, "." to KeyEvent.KEYCODE_PERIOD, "/" to KeyEvent.KEYCODE_SLASH, "Space" to KeyEvent.KEYCODE_SPACE),
                    )
                }
                rows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(3.5.dp),
                    ) {
                        row.forEach { (label, keyCode) ->
                            val weight = if (label == "Space") 1.85f else if (label == "⏎" || label == "⌫") 1.35f else 1f
                            Box(
                                modifier = Modifier
                                    .weight(weight)
                                    .height(33.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0x28FFFFFF))
                                    .clickable {
                                        val m = WindowsVkMap.lookup(keyCode)
                                        if (m != null) sendWithLatchedMods(m.vk, m.scan, m.extended)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KeyCap(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x26FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ModCap(label: String, active: Boolean, onClick: () -> Unit) {
    val p = LocalStrataPalette.current
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) p.brand else Color(0x26FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}
