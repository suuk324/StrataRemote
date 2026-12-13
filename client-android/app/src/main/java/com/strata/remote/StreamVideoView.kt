package com.strata.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.strata.remote.ui.components.MultiTouchGameOverlayView
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Zero-copy hardware overlay video renderer backed by [SurfaceView].
 *
 * Unlike `TextureView`, `SurfaceView` hands MediaCodec frames directly to SurfaceFlinger without an
 * extra GPU compositor copy (3-15 ms lower latency and sharper H.265/4:4:4 text), while View
 * pivot/scale/translation stays 100% mathematically aligned with
 * [RenderedVideoViewport.computeRenderedRect] (including `keyboardShiftPx`), [HardwareCursorView],
 * and [TouchCoordinateMath]. Sits in the default background Z-plane so [HardwareCursorView] and
 * Compose overlays composite cleanly on top.
 */
class StreamSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private var videoW: Int = 1920
    private var videoH: Int = 1080
    private var scaleMode: AspectScaleMode = AspectScaleMode.FIT
    private var zoomScale: Float = 1f
    private var panOffsetX: Float = 0f
    private var panOffsetY: Float = 0f
    private var keyboardShiftPx: Float = 0f

    private var lastAppliedW: Float = -1f
    private var lastAppliedH: Float = -1f
    private var lastAppliedVideoW: Int = -1
    private var lastAppliedVideoH: Int = -1
    private var lastAppliedScaleMode: AspectScaleMode? = null
    private var lastAppliedZoom: Float = Float.NaN
    private var lastAppliedPanX: Float = Float.NaN
    private var lastAppliedPanY: Float = Float.NaN
    private var lastAppliedKeyboardShift: Float = Float.NaN

    val videoWidthPx: Int get() = videoW
    val videoHeightPx: Int get() = videoH

    val renderedVideoRect = RectF(0f, 0f, 1f, 1f)
    val renderedVideoRectNormalized = RectF(0f, 0f, 1f, 1f)

    var onSurfaceReady: ((Surface) -> Unit)? = null
    var onSurfaceDestroyed: (() -> Unit)? = null
    var onViewportChanged: ((RectF) -> Unit)? = null

    init {
        holder.setFormat(PixelFormat.OPAQUE)
        holder.addCallback(this)
    }

    fun applyViewportTransform(
        videoWidth: Int,
        videoHeight: Int,
        aspectMode: AspectScaleMode,
        zoom: Float,
        panX: Float,
        panY: Float,
        keyboardShift: Float = 0f,
    ) {
        val nextVideoW = if (videoWidth > 0) videoWidth else videoW
        val nextVideoH = if (videoHeight > 0) videoHeight else videoH
        val nextZoom = zoom.coerceIn(1f, 5f)
        if (nextVideoW == videoW &&
            nextVideoH == videoH &&
            aspectMode == scaleMode &&
            nextZoom == zoomScale &&
            panX == panOffsetX &&
            panY == panOffsetY &&
            keyboardShift == keyboardShiftPx &&
            lastAppliedW == width.toFloat() &&
            lastAppliedH == height.toFloat()
        ) {
            return
        }
        videoW = nextVideoW
        videoH = nextVideoH
        scaleMode = aspectMode
        zoomScale = nextZoom
        panOffsetX = panX
        panOffsetY = panY
        keyboardShiftPx = keyboardShift
        recomputeTransform()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeTransform()
    }

    private fun recomputeTransform() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        if (lastAppliedW == vw &&
            lastAppliedH == vh &&
            lastAppliedVideoW == videoW &&
            lastAppliedVideoH == videoH &&
            lastAppliedScaleMode == scaleMode &&
            lastAppliedZoom == zoomScale &&
            lastAppliedPanX == panOffsetX &&
            lastAppliedPanY == panOffsetY &&
            lastAppliedKeyboardShift == keyboardShiftPx
        ) {
            return
        }
        lastAppliedW = vw
        lastAppliedH = vh
        lastAppliedVideoW = videoW
        lastAppliedVideoH = videoH
        lastAppliedScaleMode = scaleMode
        lastAppliedZoom = zoomScale
        lastAppliedPanX = panOffsetX
        lastAppliedPanY = panOffsetY
        lastAppliedKeyboardShift = keyboardShiftPx

        val base = RenderedVideoViewport.computeBaseRect(vw, vh, videoW, videoH, scaleMode)
        val drawW = (base[2] - base[0]).coerceAtLeast(1f)
        val drawH = (base[3] - base[1]).coerceAtLeast(1f)
        val z = zoomScale.coerceIn(1f, 5f)

        pivotX = vw * 0.5f
        pivotY = vh * 0.5f
        scaleX = (drawW / vw) * z
        scaleY = (drawH / vh) * z
        translationX = panOffsetX
        translationY = panOffsetY - keyboardShiftPx

        val px = RenderedVideoViewport.computeRenderedRect(
            viewW = vw,
            viewH = vh,
            videoW = videoW,
            videoH = videoH,
            mode = scaleMode,
            zoom = z,
            panX = panOffsetX,
            panY = panOffsetY,
            keyboardShiftPx = keyboardShiftPx,
        )
        renderedVideoRect.set(px[0], px[1], px[2], px[3])
        renderedVideoRectNormalized.set(px[0] / vw, px[1] / vh, px[2] / vw, px[3] / vh)
        onViewportChanged?.invoke(RectF(renderedVideoRect))
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        recomputeTransform()
        val s = holder.surface
        if (s != null && s.isValid) {
            onSurfaceReady?.invoke(s)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        recomputeTransform()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyed?.invoke()
    }
}

@SuppressLint("ViewConstructor")
class StreamPeripheralInputView(
    context: Context,
    var controller: TouchAndPeripheralController,
) : View(context) {
    @Volatile
    var imeOpen: Boolean = false

    var extraExclusionRects: List<Rect> = emptyList()
        set(value) {
            field = value
            controller.updateSystemGestureExclusion(this, value)
        }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        controller.updateSystemGestureExclusion(this, extraExclusionRects)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!imeOpen && !hasFocus()) requestFocus()
        return controller.onTouchOrMouseEvent(event) || super.onTouchEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        return controller.onGenericMotion(event) || super.onGenericMotionEvent(event)
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        return controller.onCapturedPointer(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (controller.onKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (controller.onKeyEvent(event)) return true
        return super.onKeyUp(keyCode, event)
    }
}

@SuppressLint("ViewConstructor")
class StreamVideoContainer(
    context: Context,
    private val manager: StrataSessionManager,
) : FrameLayout(context) {
    val surfaceView = StreamSurfaceView(context)
    val inputView = StreamPeripheralInputView(context, manager.touchController)
    val gameOverlayView = MultiTouchGameOverlayView(context, manager.touchController).apply {
        visibility = View.GONE
    }

    private val overlayPointerIds = LinkedHashSet<Int>()
    private val canvasPointerIds = LinkedHashSet<Int>()
    private var overlayDownTime: Long = 0L
    private var canvasDownTime: Long = 0L

    init {
        clipChildren = true
        clipToPadding = true
        clipToOutline = true

        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(surfaceView, lp)

        val cursor = manager.cursorView
        (cursor.parent as? ViewGroup)?.removeView(cursor)
        addView(cursor, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        addView(inputView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        manager.registerInputView(inputView)

        gameOverlayView.renderedDesktopRect = {
            val r = surfaceView.renderedVideoRectNormalized
            NormalizedDesktopRect(r.left, r.top, r.right, r.bottom)
        }
        addView(gameOverlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        manager.registerGameOverlayView(gameOverlayView)

        surfaceView.onViewportChanged = {
            if (gameOverlayView.visibility == View.VISIBLE && gameOverlayView.editMode) {
                gameOverlayView.invalidate()
            }
        }
        surfaceView.onSurfaceReady = { surface ->
            manager.attachVideoSurfaceView(surfaceView)
            manager.attachVideoSurface(surface)
            syncRenderState()
        }
        surfaceView.onSurfaceDestroyed = {
            manager.attachVideoSurfaceView(null)
            manager.detachVideoSurface()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (gameOverlayView.visibility != View.VISIBLE) {
            if (overlayPointerIds.isNotEmpty() || canvasPointerIds.isNotEmpty()) {
                overlayPointerIds.clear()
                canvasPointerIds.clear()
            }
            return inputView.dispatchTouchEvent(ev)
        }
        if (gameOverlayView.editMode) {
            if (canvasPointerIds.isNotEmpty()) canvasPointerIds.clear()
            return gameOverlayView.dispatchTouchEvent(ev)
        }

        val action = ev.actionMasked
        return when (action) {
            MotionEvent.ACTION_DOWN -> {
                overlayPointerIds.clear()
                canvasPointerIds.clear()
                val pid = ev.getPointerId(0)
                val tool = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_FINGER
                val bypassOverlay = ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
                    tool == MotionEvent.TOOL_TYPE_STYLUS ||
                    tool == MotionEvent.TOOL_TYPE_ERASER
                val hit = !bypassOverlay && gameOverlayView.hitTestPoint(ev.getX(0), ev.getY(0)) != null
                if (hit) {
                    overlayPointerIds.add(pid)
                    overlayDownTime = ev.eventTime
                    gameOverlayView.dispatchTouchEvent(ev)
                } else {
                    canvasPointerIds.add(pid)
                    canvasDownTime = ev.eventTime
                    inputView.dispatchTouchEvent(ev)
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = ev.actionIndex
                val pid = ev.getPointerId(idx)
                val tool = ev.getToolType(idx)
                val bypassOverlay = ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
                    tool == MotionEvent.TOOL_TYPE_STYLUS ||
                    tool == MotionEvent.TOOL_TYPE_ERASER
                val hit = !bypassOverlay && gameOverlayView.hitTestPoint(ev.getX(idx), ev.getY(idx)) != null
                if (hit) {
                    val wasEmpty = overlayPointerIds.isEmpty()
                    overlayPointerIds.add(pid)
                    if (wasEmpty) overlayDownTime = ev.eventTime
                    if (canvasPointerIds.isEmpty()) {
                        gameOverlayView.dispatchTouchEvent(ev)
                    } else {
                        val act = if (wasEmpty) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
                        dispatchSubset(ev, overlayPointerIds, act, pid, overlayDownTime, gameOverlayView)
                        dispatchSubset(ev, canvasPointerIds, MotionEvent.ACTION_MOVE, null, canvasDownTime, inputView)
                        true
                    }
                } else {
                    val wasEmpty = canvasPointerIds.isEmpty()
                    canvasPointerIds.add(pid)
                    if (wasEmpty) canvasDownTime = ev.eventTime
                    if (overlayPointerIds.isEmpty()) {
                        inputView.dispatchTouchEvent(ev)
                    } else {
                        val act = if (wasEmpty) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
                        dispatchSubset(ev, canvasPointerIds, act, pid, canvasDownTime, inputView)
                        dispatchSubset(ev, overlayPointerIds, MotionEvent.ACTION_MOVE, null, overlayDownTime, gameOverlayView)
                        true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when {
                    overlayPointerIds.isNotEmpty() && canvasPointerIds.isEmpty() ->
                        gameOverlayView.dispatchTouchEvent(ev)
                    canvasPointerIds.isNotEmpty() && overlayPointerIds.isEmpty() ->
                        inputView.dispatchTouchEvent(ev)
                    overlayPointerIds.isNotEmpty() && canvasPointerIds.isNotEmpty() -> {
                        val oHandled = dispatchSubset(ev, overlayPointerIds, MotionEvent.ACTION_MOVE, null, overlayDownTime, gameOverlayView)
                        val cHandled = dispatchSubset(ev, canvasPointerIds, MotionEvent.ACTION_MOVE, null, canvasDownTime, inputView)
                        oHandled || cHandled
                    }
                    else -> inputView.dispatchTouchEvent(ev)
                }
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val idx = ev.actionIndex
                val pid = ev.getPointerId(idx)
                val handled = when (pid) {
                    in overlayPointerIds -> {
                        val res = if (canvasPointerIds.isEmpty()) {
                            gameOverlayView.dispatchTouchEvent(ev)
                        } else {
                            val act = if (overlayPointerIds.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
                            val r = dispatchSubset(ev, overlayPointerIds, act, pid, overlayDownTime, gameOverlayView)
                            dispatchSubset(ev, canvasPointerIds, MotionEvent.ACTION_MOVE, null, canvasDownTime, inputView)
                            r
                        }
                        overlayPointerIds.remove(pid)
                        res
                    }
                    in canvasPointerIds -> {
                        val res = if (overlayPointerIds.isEmpty()) {
                            inputView.dispatchTouchEvent(ev)
                        } else {
                            val act = if (canvasPointerIds.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
                            val r = dispatchSubset(ev, canvasPointerIds, act, pid, canvasDownTime, inputView)
                            dispatchSubset(ev, overlayPointerIds, MotionEvent.ACTION_MOVE, null, overlayDownTime, gameOverlayView)
                            r
                        }
                        canvasPointerIds.remove(pid)
                        res
                    }
                    else -> inputView.dispatchTouchEvent(ev)
                }
                if (action == MotionEvent.ACTION_UP) {
                    overlayPointerIds.clear()
                    canvasPointerIds.clear()
                }
                handled
            }
            MotionEvent.ACTION_CANCEL -> {
                if (overlayPointerIds.isNotEmpty()) {
                    if (canvasPointerIds.isEmpty()) {
                        gameOverlayView.dispatchTouchEvent(ev)
                    } else {
                        dispatchSubset(ev, overlayPointerIds, MotionEvent.ACTION_CANCEL, null, overlayDownTime, gameOverlayView)
                    }
                }
                if (canvasPointerIds.isNotEmpty() || overlayPointerIds.isEmpty()) {
                    if (overlayPointerIds.isEmpty()) {
                        inputView.dispatchTouchEvent(ev)
                    } else {
                        dispatchSubset(ev, canvasPointerIds, MotionEvent.ACTION_CANCEL, null, canvasDownTime, inputView)
                    }
                }
                overlayPointerIds.clear()
                canvasPointerIds.clear()
                true
            }
            else -> inputView.dispatchTouchEvent(ev)
        }
    }

    private fun dispatchSubset(
        source: MotionEvent,
        pointerIds: Set<Int>,
        actionMasked: Int,
        actionPointerId: Int?,
        downTime: Long,
        target: View,
    ): Boolean {
        val count = source.pointerCount
        val indices = ArrayList<Int>(count)
        for (i in 0 until count) {
            if (source.getPointerId(i) in pointerIds) {
                indices.add(i)
            }
        }
        if (indices.isEmpty()) return false
        val props = Array(indices.size) { MotionEvent.PointerProperties() }
        val coords = Array(indices.size) { MotionEvent.PointerCoords() }
        var targetSubIdx = 0
        for ((subIdx, origIdx) in indices.withIndex()) {
            source.getPointerProperties(origIdx, props[subIdx])
            source.getPointerCoords(origIdx, coords[subIdx])
            if (actionPointerId != null && props[subIdx].id == actionPointerId) {
                targetSubIdx = subIdx
            }
        }
        val finalAction = if (actionMasked == MotionEvent.ACTION_POINTER_DOWN ||
            actionMasked == MotionEvent.ACTION_POINTER_UP
        ) {
            actionMasked or (targetSubIdx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        } else {
            actionMasked
        }
        val filtered = MotionEvent.obtain(
            downTime,
            source.eventTime,
            finalAction,
            indices.size,
            props,
            coords,
            source.metaState,
            source.buttonState,
            source.xPrecision,
            source.yPrecision,
            source.deviceId,
            source.edgeFlags,
            source.source,
            source.flags,
        )
        return try {
            target.dispatchTouchEvent(filtered)
        } finally {
            filtered.recycle()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            manager.touchController.onViewportSizeChanged(w.toFloat(), h.toFloat())
            syncRenderState()
        }
    }

    fun syncRenderState() {
        val snap = manager.session.value
        val s = manager.settings.value
        val kbShift = manager.keyboardShiftPx.value
        surfaceView.applyViewportTransform(
            videoWidth = snap.videoWidth,
            videoHeight = snap.videoHeight,
            aspectMode = s.aspectMode,
            zoom = manager.touchController.zoom,
            panX = manager.touchController.panX,
            panY = manager.touchController.panY,
            keyboardShift = kbShift,
        )
        manager.updateCursorTransform()
        manager.touchController.attachPointerCaptureIfNeeded(inputView)
    }

    fun releaseCursorView() {
        gameOverlayView.releaseAllActiveTouches()
        manager.registerGameOverlayView(null)
        (manager.cursorView.parent as? ViewGroup)?.removeView(manager.cursorView)
    }
}

@Composable
fun StreamVideoCanvas(
    manager: StrataSessionManager,
    imeOpen: Boolean = false,
    modifier: Modifier = Modifier,
) {
    // Only observe exact geometry/viewport dimensions so telemetry / FPS / mic / tool updates
    // never recompose this AndroidView unnecessarily.
    val videoSize by remember(manager) {
        manager.session.map { it.videoWidth to it.videoHeight }.distinctUntilChanged()
    }.collectAsState(initial = manager.session.value.let { it.videoWidth to it.videoHeight })
    val aspectMode by remember(manager) {
        manager.settings.map { it.aspectMode }.distinctUntilChanged()
    }.collectAsState(initial = manager.settings.value.aspectMode)
    val zoomTransform by manager.videoTransform.collectAsState()
    val keyboardShift by manager.keyboardShiftPx.collectAsState()

    var containerRef by remember { mutableStateOf<StreamVideoContainer?>(null) }

    DisposableEffect(manager) {
        onDispose {
            manager.attachVideoSurfaceView(null)
            containerRef?.releaseCursorView()
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            StreamVideoContainer(ctx, manager).also {
                containerRef = it
            }
        },
        update = { container ->
            containerRef = container
            container.inputView.imeOpen = imeOpen
            container.surfaceView.applyViewportTransform(
                videoWidth = videoSize.first,
                videoHeight = videoSize.second,
                aspectMode = aspectMode,
                zoom = zoomTransform.first,
                panX = zoomTransform.second,
                panY = zoomTransform.third,
                keyboardShift = keyboardShift,
            )
            container.inputView.controller = manager.touchController
            manager.updateCursorTransform()
            manager.touchController.attachPointerCaptureIfNeeded(container.inputView)
        },
    )
}
