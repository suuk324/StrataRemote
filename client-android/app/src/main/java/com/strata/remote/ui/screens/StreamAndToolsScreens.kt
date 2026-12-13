package com.strata.remote.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.view.WindowInsets
import android.view.WindowInsetsController
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets as ComposeWindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.strata.remote.ActiveConnectionTarget
import com.strata.remote.BinaryInputItem
import com.strata.remote.ConnectionPhase
import com.strata.remote.FilePathGuard
import com.strata.remote.KeyboardAvoidanceMath
import com.strata.remote.NativeImeBridge
import com.strata.remote.NativeImeBridgeView
import com.strata.remote.RenderedVideoViewport
import com.strata.remote.SessionUiSnapshot
import com.strata.remote.StrataSessionManager
import com.strata.remote.StreamVideoCanvas
import com.strata.remote.TerminalUiState
import com.strata.remote.TouchControlMode
import com.strata.remote.ui.components.FloatingMouseButtonsOverlay
import com.strata.remote.ui.components.KeyboardInputBarMode
import com.strata.remote.ui.components.KeyboardInputPreviewState
import com.strata.remote.ui.components.StrataBrandBadge
import com.strata.remote.ui.components.StreamNativeImeAccessoryBar
import com.strata.remote.ui.components.StreamPcKeyboardWithEchoBar
import com.strata.remote.ui.components.VirtualControlsOverlay
import com.strata.remote.ui.components.VirtualMouseSilhouette
import com.strata.remote.ui.theme.LocalStrataPalette
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private enum class ActiveKeyboardMode {
    HIDDEN,
    NATIVE_IME,
    PC_FULL,
}

@Composable
fun StreamWorkspaceScreen(
    manager: StrataSessionManager,
    onExitToHome: () -> Unit,
    onEnterPip: () -> Boolean = { false },
) {
    val context = LocalContext.current
    val p = LocalStrataPalette.current
    val snap by manager.session.collectAsState()
    val settings by manager.settings.collectAsState()
    val videoTransform by manager.videoTransform.collectAsState()
    val zoomScale = videoTransform.first

    val isHeadless = snap.target?.let {
        (it as? ActiveConnectionTarget.GroupDevice)?.headless == true ||
            (it as? ActiveConnectionTarget.ManualHost)?.headless == true
    } == true

    fun disconnectGracefully() {
        manager.releaseAllInputs()
        manager.disconnectSession { outcome ->
            outcome.warningNotice?.let { manager.showToast(it) }
            onExitToHome()
        }
    }

    BackHandler {
        disconnectGracefully()
    }

    if (isHeadless) {
        HeadlessWorkspaceScreen(
            manager = manager,
            snap = snap,
            onExit = { disconnectGracefully() },
        )
        return
    }

    // Immersive fullscreen while in visual stream
    DisposableEffect(Unit) {
        val act = context as? Activity
        if (act != null) {
            val ctrl = WindowCompat.getInsetsController(act.window, act.window.decorView)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (act != null) {
                val ctrl = WindowCompat.getInsetsController(act.window, act.window.decorView)
                ctrl.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    val vProfiles by manager.virtualProfileStore.profilesFlow.collectAsState()
    val vSelectedIdx by manager.virtualProfileStore.selectedIndexFlow.collectAsState()
    val virtualProfile = vProfiles.getOrElse(
        vSelectedIdx.coerceIn(0, (vProfiles.size - 1).coerceAtLeast(0)),
    ) { manager.virtualProfileStore.currentProfile }
    var showVirtualControls by remember { mutableStateOf(false) }
    var editVirtualControls by remember { mutableStateOf(false) }
    val showVirtualMouseSilhouette = settings.showVirtualMouseSilhouette
    val showFloatingMouse = settings.showFloatingMouseButtons
    var activeKeyboardMode by remember { mutableStateOf(ActiveKeyboardMode.HIDDEN) }
    var imeViewRef by remember { mutableStateOf<NativeImeBridgeView?>(null) }

    val density = LocalDensity.current
    val keyboardPreviewState = remember { KeyboardInputPreviewState() }
    var nativeImeInsetPx by remember { mutableIntStateOf(0) }
    var shortcutBarHeightPx by remember { mutableFloatStateOf(0f) }
    var touchAnchorNormY by remember { mutableStateOf(manager.touchController.lastTouchAnchorNormY) }
    var cursorNormY by remember { mutableFloatStateOf(manager.touchController.lastCursorNormY) }
    var cursorMovedAtMs by remember { mutableLongStateOf(manager.touchController.lastCursorMoveMs) }

    DisposableEffect(manager) {
        manager.touchController.onTouchAnchorUpdated = { ny -> touchAnchorNormY = ny }
        manager.touchController.onCursorMovedForAvoidance = { ny ->
            cursorNormY = ny
            cursorMovedAtMs = System.currentTimeMillis()
        }
        onDispose {
            manager.touchController.onTouchAnchorUpdated = null
            manager.touchController.onCursorMovedForAvoidance = null
            manager.updateKeyboardShiftPx(0f)
        }
    }

    LaunchedEffect(activeKeyboardMode) {
        if (activeKeyboardMode == ActiveKeyboardMode.HIDDEN) {
            keyboardPreviewState.resetOnKeyboardDismiss()
            shortcutBarHeightPx = 0f
            nativeImeInsetPx = 0
        }
    }

    val realImeBottomPx = ComposeWindowInsets.ime.getBottom(density).toFloat()
    val effectiveImePx = if (activeKeyboardMode == ActiveKeyboardMode.NATIVE_IME) {
        maxOf(realImeBottomPx, nativeImeInsetPx.toFloat())
    } else {
        0f
    }
    val extraAvoidPaddingPx = with(density) { 48.dp.toPx() }
    val targetKeyboardShiftPx = if (activeKeyboardMode != ActiveKeyboardMode.HIDDEN && snap.canControl) {
        val vw = manager.touchController.viewWidth
        val vh = manager.touchController.viewHeight
        val unshiftedRect = RenderedVideoViewport.computeRenderedRect(
            viewW = vw,
            viewH = vh,
            videoW = snap.videoWidth,
            videoH = snap.videoHeight,
            mode = settings.aspectMode,
            zoom = videoTransform.first,
            panX = videoTransform.second,
            panY = videoTransform.third,
            keyboardShiftPx = 0f,
        )
        val cursorMovedRecently = (System.currentTimeMillis() - cursorMovedAtMs) <= 4500L
        val anchorNormY = KeyboardAvoidanceMath.selectAnchorNormY(
            touchMode = settings.touchMode,
            lastTouchAnchorNormY = touchAnchorNormY,
            cursorNormY = cursorNormY,
            cursorMovedRecently = cursorMovedRecently,
        )
        val totalObstructionPx = KeyboardAvoidanceMath.computeTotalObstructionPx(
            imeHeightPx = effectiveImePx,
            shortcutAndPreviewBarHeightPx = shortcutBarHeightPx,
            extraPaddingPx = extraAvoidPaddingPx,
        )
        KeyboardAvoidanceMath.computeShiftPx(
            viewHeight = vh,
            renderedRectPx = unshiftedRect,
            currentShiftPx = 0f,
            anchorNormY = anchorNormY,
            totalObstructionPx = totalObstructionPx,
            manualOffsetPx = keyboardPreviewState.manualAvoidanceOffsetPx,
        )
    } else {
        0f
    }
    val animatedKeyboardShiftPx by animateFloatAsState(
        targetValue = targetKeyboardShiftPx,
        animationSpec = tween(durationMillis = 190),
        label = "keyboardAvoidShift",
    )
    LaunchedEffect(animatedKeyboardShiftPx) {
        manager.updateKeyboardShiftPx(animatedKeyboardShiftPx)
    }

    var showControlCenter by remember { mutableStateOf(false) }
    var controlCenterSubpage by remember { mutableStateOf<ControlSubpage?>(null) }
    var showModeQuickPicker by remember { mutableStateOf(false) }
    var showQuickActionsPicker by remember { mutableStateOf(false) }
    val showStatsOverlay = settings.showStatsOverlay
    val autoCollapseRail = settings.autoCollapseRightRail
    var localMuted by remember { mutableStateOf(false) }

    var showFileTransferModal by remember { mutableStateOf(false) }
    var showTerminalModal by remember { mutableStateOf(false) }

    val anyOverlayOpen = showControlCenter ||
        showFileTransferModal ||
        showTerminalModal ||
        editVirtualControls ||
        showModeQuickPicker ||
        showQuickActionsPicker

    LaunchedEffect(anyOverlayOpen) {
        manager.setOverlaysOpen(anyOverlayOpen)
    }

    DisposableEffect(Unit) {
        onDispose {
            manager.setOverlaysOpen(false)
        }
    }

    var connectedStartMs by remember { mutableLongStateOf(0L) }
    var railExpanded by remember { mutableStateOf(true) }
    var lastRailTouchMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    fun bumpRailActivity() {
        railExpanded = true
        lastRailTouchMs = System.currentTimeMillis()
    }

    LaunchedEffect(snap.phase) {
        if (snap.phase == ConnectionPhase.CONNECTED) {
            if (connectedStartMs == 0L) connectedStartMs = System.currentTimeMillis()
        } else if (snap.phase != ConnectionPhase.RECONNECTING) {
            connectedStartMs = 0L
            activeKeyboardMode = ActiveKeyboardMode.HIDDEN
            editVirtualControls = false
            showModeQuickPicker = false
            showQuickActionsPicker = false
            manager.releaseAllInputs()
        }
    }

    LaunchedEffect(railExpanded, lastRailTouchMs, showControlCenter, autoCollapseRail, showModeQuickPicker, showQuickActionsPicker) {
        if (railExpanded && autoCollapseRail && !showControlCenter && !showModeQuickPicker && !showQuickActionsPicker) {
            delay(3500L)
            if (System.currentTimeMillis() - lastRailTouchMs >= 3400L) {
                railExpanded = false
            }
        }
    }

    LaunchedEffect(manager) {
        manager.onKeyboardToggleRequested = {
            if (snap.canControl) {
                activeKeyboardMode = if (activeKeyboardMode == ActiveKeyboardMode.HIDDEN) {
                    ActiveKeyboardMode.NATIVE_IME
                } else {
                    ActiveKeyboardMode.HIDDEN
                }
            }
            bumpRailActivity()
        }
        manager.onControlCenterToggleRequested = {
            showControlCenter = !showControlCenter
            if (!showControlCenter) controlCenterSubpage = null
            showModeQuickPicker = false
            bumpRailActivity()
        }
    }

    LaunchedEffect(showControlCenter, snap.canControl, snap.inPipMode) {
        if (showControlCenter || !snap.canControl || snap.inPipMode) {
            manager.releaseAllInputs()
            if (!snap.canControl || snap.inPipMode) {
                activeKeyboardMode = ActiveKeyboardMode.HIDDEN
                editVirtualControls = false
                showModeQuickPicker = false
            }
            if (snap.inPipMode) {
                showControlCenter = false
                controlCenterSubpage = null
                showFileTransferModal = false
                showTerminalModal = false
            }
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        val isPortrait = maxHeight > maxWidth
        val isPhoneLandscape = LocalConfiguration.current.smallestScreenWidthDp < 600 && !isPortrait

        // 1. Hardware-accelerated TextureView Video Canvas + 240Hz Cursor + Touch/Peripheral Engine
        StreamVideoCanvas(
            manager = manager,
            imeOpen = activeKeyboardMode == ActiveKeyboardMode.NATIVE_IME,
            modifier = Modifier.fillMaxSize(),
        )

        // If PiP is active, render ONLY the pure video canvas with zero overlays
        if (snap.inPipMode) {
            return@BoxWithConstraints
        }

        // 2. Far-Left Minimal Translucent Vertical HUD (non-clickable, matches iOS StreamView.swift)
        if (showStatsOverlay && (snap.phase == ConnectionPhase.CONNECTED || snap.phase == ConnectionPhase.RECONNECTING)) {
            MinimalVerticalHud(
                manager = manager,
                snap = snap,
                connectedStartMs = connectedStartMs,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(start = 10.dp, top = 10.dp),
            )
        }

        // 3. Virtual Gamepad / Keymap Overlay (forces full key-up release on hide / !canControl / ControlCenter)
        if (editVirtualControls || (showVirtualControls && snap.canControl && !showControlCenter)) {
            VirtualControlsOverlay(
                manager = manager,
                store = manager.virtualProfileStore,
                editMode = editVirtualControls,
                showControls = showVirtualControls && snap.canControl && !showControlCenter,
                isPhoneLandscape = isPhoneLandscape,
                canControl = snap.canControl && !showControlCenter,
                onExitEdit = { editVirtualControls = false },
            )
        }

        // 4. Mode-linked Mouse Helpers (Silhouette strictly in DIRECT_TOUCH; Floating Circular Buttons strictly in TRACKPAD)
        val allowMouseHelpers = snap.canControl &&
            !showControlCenter &&
            !editVirtualControls &&
            !showVirtualControls &&
            activeKeyboardMode == ActiveKeyboardMode.HIDDEN

        if (allowMouseHelpers && showVirtualMouseSilhouette && settings.touchMode == TouchControlMode.DIRECT_TOUCH) {
            VirtualMouseSilhouette(
                manager = manager,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (allowMouseHelpers && showFloatingMouse && settings.touchMode == TouchControlMode.TRACKPAD) {
            FloatingMouseButtonsOverlay(
                manager = manager,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // 5. Floating Transient Notice Banner
        snap.noticeBanner?.let { msg ->
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                shape = CircleShape,
                color = Color(0xD9121622),
                border = BorderStroke(1.dp, Color(0x3838BDF8)),
            ) {
                Row(
                    modifier = Modifier
                        .clickable { manager.clearNoticeBanner() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(msg, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Icon(Icons.Rounded.Close, contentDescription = null, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(14.dp))
                }
            }
        }

        // 6. Received Host Image Clipboard Preview Banner
        snap.receivedClipboardImage?.let { img ->
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = if (activeKeyboardMode != ActiveKeyboardMode.HIDDEN) 220.dp else 78.dp),
                shape = RoundedCornerShape(16.dp),
                color = Color(0xEB121622),
                border = BorderStroke(1.dp, Color(0x4438BDF8)),
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Image(
                        bitmap = img.asImageBitmap(),
                        contentDescription = "电脑剪贴板图片",
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Column {
                        Text("收到电脑剪贴板图片", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text("${img.width}×${img.height} PNG", color = Color(0xFF94A3B8), fontSize = 11.sp)
                    }
                    IconButton(onClick = { manager.dismissReceivedClipboardImage() }) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = Color.White)
                    }
                }
            }
        }

        // 7. Native System IME Bridge + Live Echo Accessory Bar OR PC 65% Keyboard
        if (activeKeyboardMode == ActiveKeyboardMode.NATIVE_IME && snap.canControl) {
            NativeImeBridge(
                active = keyboardPreviewState.inputMode == KeyboardInputBarMode.DIRECT,
                manager = manager,
                onKeyboardInsetChanged = { inset -> nativeImeInsetPx = inset },
                onDismissed = {
                    if (keyboardPreviewState.inputMode == KeyboardInputBarMode.DIRECT) {
                        activeKeyboardMode = ActiveKeyboardMode.HIDDEN
                    }
                },
                onComposingChanged = { composing -> keyboardPreviewState.composingText = composing },
                onCommittedEcho = { committed -> keyboardPreviewState.appendCommittedEcho(committed) },
                onBackspaceEcho = { keyboardPreviewState.backspaceCommittedEcho() },
                onViewReady = { imeViewRef = it },
                modifier = Modifier.size(1.dp),
            )
            StreamNativeImeAccessoryBar(
                imeView = imeViewRef,
                previewState = keyboardPreviewState,
                onSendPreviewText = { text ->
                    manager.sendReliableInput(listOf(BinaryInputItem.UnicodeText(text)))
                },
                onSendClipboard = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    val txt = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                    if (txt.isNotEmpty()) {
                        manager.pushClipboardTextToHost(txt)
                    } else {
                        manager.showToast("本机剪贴板暂无文本")
                    }
                },
                onSwitchToPcKeyboard = {
                    keyboardPreviewState.manualAvoidanceOffsetPx = 0f
                    activeKeyboardMode = ActiveKeyboardMode.PC_FULL
                },
                onDismiss = { activeKeyboardMode = ActiveKeyboardMode.HIDDEN },
                onBarHeightChangedPx = { h -> shortcutBarHeightPx = h },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .imePadding()
                    .navigationBarsPadding(),
            )
        }

        if (activeKeyboardMode == ActiveKeyboardMode.PC_FULL && snap.canControl) {
            StreamPcKeyboardWithEchoBar(
                controller = manager.touchController,
                previewState = keyboardPreviewState,
                onSendPreviewText = { text ->
                    manager.sendReliableInput(listOf(BinaryInputItem.UnicodeText(text)))
                },
                onClose = { activeKeyboardMode = ActiveKeyboardMode.HIDDEN },
                onSwitchToNativeIme = {
                    keyboardPreviewState.manualAvoidanceOffsetPx = 0f
                    activeKeyboardMode = ActiveKeyboardMode.NATIVE_IME
                },
                onSendClipboard = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    val txt = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                    if (txt.isNotEmpty()) {
                        manager.pushClipboardTextToHost(txt)
                    } else {
                        manager.showToast("本机剪贴板暂无文本")
                    }
                },
                onSendCtrlAltDel = { manager.sendCtrlAltDel() },
                onBarHeightChangedPx = { h -> shortcutBarHeightPx = h },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .displayCutoutPadding(),
            )
        }

        // 8. Non-Passthrough Scrim when Control Center or Quick Popover is open
        if (showControlCenter || showModeQuickPicker || showQuickActionsPicker) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(if (showControlCenter) Color.Black.copy(alpha = 0.34f) else Color.Black.copy(alpha = 0.16f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                ev.changes.forEach { it.consume() }
                            }
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        showControlCenter = false
                        controlCenterSubpage = null
                        showModeQuickPicker = false
                        showQuickActionsPicker = false
                    },
            )
        }

        // 9. Quick Control Mode Picker Popover (triggered by 3rd button "触控")
        if (showModeQuickPicker && snap.phase == ConnectionPhase.CONNECTED && !showControlCenter) {
            ControlModeQuickPopover(
                currentMode = settings.touchMode,
                onSelectMode = { mode ->
                    manager.updateSettings({ it.copy(touchMode = mode) })
                    val label = when (mode) {
                        TouchControlMode.TRACKPAD -> "鼠标指针"
                        TouchControlMode.DIRECT_TOUCH -> "屏幕触控"
                        TouchControlMode.TABLET_MULTI -> "平板触控"
                        TouchControlMode.GAME_MOUSE -> "游戏视角"
                    }
                    manager.showToast("已切换触控模式：$label")
                    showModeQuickPicker = false
                },
                modifier = Modifier
                    .align(if (isPortrait) Alignment.BottomCenter else Alignment.CenterEnd)
                    .then(
                        if (isPortrait) {
                            Modifier
                                .navigationBarsPadding()
                                .padding(bottom = 80.dp, start = 16.dp, end = 16.dp)
                        } else {
                            Modifier
                                .displayCutoutPadding()
                                .padding(end = 82.dp)
                        },
                    ),
            )
        }

        // 9b. Quick Actions Popover (triggered by 4th button "快捷")
        if (showQuickActionsPicker && snap.phase == ConnectionPhase.CONNECTED && !showControlCenter) {
            QuickActionsPopover(
                canControl = snap.canControl,
                onShowDesktop = {
                    manager.sendReliableInput(
                        listOf(
                            BinaryInputItem.Key(0x5B, 0x5B, down = true, extended = true),
                            BinaryInputItem.Key(0x44, 0x20, down = true, extended = false),
                            BinaryInputItem.Key(0x44, 0x20, down = false, extended = false),
                            BinaryInputItem.Key(0x5B, 0x5B, down = false, extended = true),
                        ),
                    )
                    showQuickActionsPicker = false
                },
                onAllWindows = {
                    manager.sendReliableInput(
                        listOf(
                            BinaryInputItem.Key(0x5B, 0x5B, down = true, extended = true),
                            BinaryInputItem.Key(0x09, 0x0F, down = true, extended = false),
                            BinaryInputItem.Key(0x09, 0x0F, down = false, extended = false),
                            BinaryInputItem.Key(0x5B, 0x5B, down = false, extended = true),
                        ),
                    )
                    showQuickActionsPicker = false
                },
                onTaskManager = {
                    manager.sendReliableInput(
                        listOf(
                            BinaryInputItem.Key(0xA2, 0x1D, down = true, extended = false),
                            BinaryInputItem.Key(0xA0, 0x2A, down = true, extended = false),
                            BinaryInputItem.Key(0x1B, 0x01, down = true, extended = false),
                            BinaryInputItem.Key(0x1B, 0x01, down = false, extended = false),
                            BinaryInputItem.Key(0xA0, 0x2A, down = false, extended = false),
                            BinaryInputItem.Key(0xA2, 0x1D, down = false, extended = false),
                        ),
                    )
                    showQuickActionsPicker = false
                },
                onScreenshot = {
                    manager.captureLosslessScreenshot { }
                    showQuickActionsPicker = false
                },
                onEnterPip = {
                    if (!onEnterPip()) {
                        manager.showToast("当前设备暂不支持画中画小窗")
                    }
                    showQuickActionsPicker = false
                },
                onRequestKeyframe = {
                    manager.requestKeyframe(true)
                    manager.showToast("已请求立即恢复高清关键帧")
                    showQuickActionsPicker = false
                },
                onLockPc = {
                    manager.lockRemotePc()
                    showQuickActionsPicker = false
                },
                modifier = Modifier
                    .align(if (isPortrait) Alignment.BottomCenter else Alignment.CenterEnd)
                    .then(
                        if (isPortrait) {
                            Modifier
                                .navigationBarsPadding()
                                .padding(bottom = 80.dp, start = 16.dp, end = 16.dp)
                        } else {
                            Modifier
                                .displayCutoutPadding()
                                .padding(end = 82.dp)
                        },
                    ),
            )
        }

        // 10. Unified 4-Button Floating Rail (Landscape Right) / Bottom Dock (Portrait) matching iOS W2:
        // 操作 · 键盘 · 触控 · 快捷
        if (snap.phase == ConnectionPhase.CONNECTED && !editVirtualControls) {
            if (isPortrait && activeKeyboardMode == ActiveKeyboardMode.HIDDEN && !showControlCenter) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    shape = CircleShape,
                    color = Color(0xCC121622),
                    border = BorderStroke(1.dp, Color(0x28FFFFFF)),
                    shadowElevation = 14.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DockActionButton(Icons.Rounded.Tune, "操作", active = showControlCenter, modifier = Modifier.weight(1f)) {
                            showModeQuickPicker = false
                            showQuickActionsPicker = false
                            showControlCenter = !showControlCenter
                        }
                        DockActionButton(
                            Icons.Rounded.Keyboard,
                            "键盘",
                            active = activeKeyboardMode != ActiveKeyboardMode.HIDDEN,
                            modifier = Modifier.weight(1f),
                        ) {
                            showControlCenter = false
                            showModeQuickPicker = false
                            showQuickActionsPicker = false
                            if (!snap.canControl) {
                                manager.showToast("当前为仅观看模式，无法输入键盘")
                            } else {
                                activeKeyboardMode = if (activeKeyboardMode == ActiveKeyboardMode.HIDDEN) {
                                    ActiveKeyboardMode.NATIVE_IME
                                } else {
                                    ActiveKeyboardMode.HIDDEN
                                }
                            }
                        }
                        DockActionButton(Icons.Rounded.TouchApp, "触控", active = showModeQuickPicker, modifier = Modifier.weight(1f)) {
                            showControlCenter = false
                            showQuickActionsPicker = false
                            showModeQuickPicker = !showModeQuickPicker
                        }
                        DockActionButton(Icons.Rounded.Bolt, "快捷", active = showQuickActionsPicker, modifier = Modifier.weight(1f)) {
                            showControlCenter = false
                            showModeQuickPicker = false
                            showQuickActionsPicker = !showQuickActionsPicker
                        }
                    }
                }
            } else if (!isPortrait) {
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .displayCutoutPadding()
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AnimatedVisibility(
                        visible = showControlCenter,
                        enter = slideInHorizontally { it / 2 } + fadeIn(),
                        exit = slideOutHorizontally { it / 2 } + fadeOut(),
                    ) {
                        ControlCenterDrawer(
                            manager = manager,
                            snap = snap,
                            activeSubpage = controlCenterSubpage,
                            onSelectSubpage = { controlCenterSubpage = it },
                            isPortraitSheet = false,
                            zoomScale = zoomScale,
                            showStatsOverlay = showStatsOverlay,
                            onToggleStatsOverlay = { enabled ->
                                manager.updateSettings({ it.copy(showStatsOverlay = enabled) })
                            },
                            autoCollapseRail = autoCollapseRail,
                            onToggleAutoCollapseRail = { enabled ->
                                manager.updateSettings({ it.copy(autoCollapseRightRail = enabled) })
                            },
                            showVirtualControls = showVirtualControls,
                            onToggleVirtualControls = { showVirtualControls = it },
                            virtualProfileName = virtualProfile.name,
                            onSelectVirtualProfile = { },
                            onOpenVirtualEditor = {
                                showControlCenter = false
                                showVirtualControls = true
                                editVirtualControls = true
                            },
                            showVirtualMouseSilhouette = showVirtualMouseSilhouette,
                            onToggleVirtualMouseSilhouette = { enabled ->
                                manager.updateSettings({ it.copy(showVirtualMouseSilhouette = enabled) })
                            },
                            showFloatingMouse = showFloatingMouse,
                            onToggleFloatingMouse = { enabled ->
                                manager.updateSettings({ it.copy(showFloatingMouseButtons = enabled) })
                            },
                            localMuted = localMuted,
                            onToggleLocalMute = {
                                localMuted = it
                                manager.toggleLocalAudioMute(it)
                            },
                            onEnterPip = onEnterPip,
                            onOpenFiles = {
                                showControlCenter = false
                                manager.browseRemotePath("")
                                showFileTransferModal = true
                            },
                            onOpenTerminal = {
                                showControlCenter = false
                                if (snap.terminalState == TerminalUiState.IDLE) {
                                    manager.openTerminal()
                                }
                                showTerminalModal = true
                            },
                            onDisconnect = {
                                showControlCenter = false
                                disconnectGracefully()
                            },
                            onClose = {
                                showControlCenter = false
                                controlCenterSubpage = null
                            },
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                    }

                    // Strictly 4 buttons on Right Rail (NO 5th collapse button, swipe right to collapse)
                    if (!railExpanded && !showControlCenter) {
                        Box(
                            modifier = Modifier
                                .padding(vertical = 20.dp, horizontal = 4.dp)
                                .clickable { bumpRailActivity() },
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(5.dp)
                                    .height(54.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.65f)),
                            )
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = Color(0xCC121622),
                            border = BorderStroke(1.dp, Color(0x28FFFFFF)),
                            shadowElevation = 14.dp,
                            modifier = Modifier
                                .width(62.dp)
                                .pointerInput(showControlCenter) {
                                    var dragSum = 0f
                                    detectHorizontalDragGestures(
                                        onDragStart = { dragSum = 0f },
                                        onHorizontalDrag = { _, delta -> dragSum += delta },
                                        onDragEnd = {
                                            if (dragSum > 26f && !showControlCenter) {
                                                railExpanded = false
                                            }
                                        },
                                    )
                                },
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                RailActionButton(Icons.Rounded.Tune, "操作", active = showControlCenter) {
                                    bumpRailActivity()
                                    showModeQuickPicker = false
                                    showQuickActionsPicker = false
                                    showControlCenter = !showControlCenter
                                    if (!showControlCenter) controlCenterSubpage = null
                                }
                                RailActionButton(
                                    Icons.Rounded.Keyboard,
                                    "键盘",
                                    active = activeKeyboardMode != ActiveKeyboardMode.HIDDEN,
                                ) {
                                    bumpRailActivity()
                                    showControlCenter = false
                                    controlCenterSubpage = null
                                    showModeQuickPicker = false
                                    showQuickActionsPicker = false
                                    if (!snap.canControl) {
                                        manager.showToast("当前为仅观看模式，无法输入键盘")
                                    } else {
                                        activeKeyboardMode = if (activeKeyboardMode == ActiveKeyboardMode.HIDDEN) {
                                            ActiveKeyboardMode.NATIVE_IME
                                        } else {
                                            ActiveKeyboardMode.HIDDEN
                                        }
                                    }
                                }
                                RailActionButton(Icons.Rounded.TouchApp, "触控", active = showModeQuickPicker) {
                                    bumpRailActivity()
                                    showControlCenter = false
                                    controlCenterSubpage = null
                                    showQuickActionsPicker = false
                                    showModeQuickPicker = !showModeQuickPicker
                                }
                                RailActionButton(Icons.Rounded.Bolt, "快捷", active = showQuickActionsPicker) {
                                    bumpRailActivity()
                                    showControlCenter = false
                                    controlCenterSubpage = null
                                    showModeQuickPicker = false
                                    showQuickActionsPicker = !showQuickActionsPicker
                                }
                            }
                        }
                    }
                }
            }

            // Portrait Operation Drawer Sheet
            if (isPortrait) {
                AnimatedVisibility(
                    visible = showControlCenter,
                    enter = slideInVertically { it / 2 } + fadeIn(),
                    exit = slideOutVertically { it / 2 } + fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                ) {
                    ControlCenterDrawer(
                        manager = manager,
                        snap = snap,
                        activeSubpage = controlCenterSubpage,
                        onSelectSubpage = { controlCenterSubpage = it },
                        isPortraitSheet = true,
                        zoomScale = zoomScale,
                        showStatsOverlay = showStatsOverlay,
                        onToggleStatsOverlay = { enabled ->
                            manager.updateSettings({ it.copy(showStatsOverlay = enabled) })
                        },
                        autoCollapseRail = autoCollapseRail,
                        onToggleAutoCollapseRail = { enabled ->
                            manager.updateSettings({ it.copy(autoCollapseRightRail = enabled) })
                        },
                        showVirtualControls = showVirtualControls,
                        onToggleVirtualControls = { showVirtualControls = it },
                        virtualProfileName = virtualProfile.name,
                        onSelectVirtualProfile = { },
                        onOpenVirtualEditor = {
                            showControlCenter = false
                            showVirtualControls = true
                            editVirtualControls = true
                        },
                        showVirtualMouseSilhouette = showVirtualMouseSilhouette,
                        onToggleVirtualMouseSilhouette = { enabled ->
                            manager.updateSettings({ it.copy(showVirtualMouseSilhouette = enabled) })
                        },
                        showFloatingMouse = showFloatingMouse,
                        onToggleFloatingMouse = { enabled ->
                            manager.updateSettings({ it.copy(showFloatingMouseButtons = enabled) })
                        },
                        localMuted = localMuted,
                        onToggleLocalMute = {
                            localMuted = it
                            manager.toggleLocalAudioMute(it)
                        },
                        onEnterPip = onEnterPip,
                        onOpenFiles = {
                            showControlCenter = false
                            manager.browseRemotePath("")
                            showFileTransferModal = true
                        },
                        onOpenTerminal = {
                            showControlCenter = false
                            if (snap.terminalState == TerminalUiState.IDLE) {
                                manager.openTerminal()
                            }
                            showTerminalModal = true
                        },
                        onDisconnect = {
                            showControlCenter = false
                            disconnectGracefully()
                        },
                        onClose = {
                            showControlCenter = false
                            controlCenterSubpage = null
                        },
                    )
                }
            }
        }

        // 11. Reconnecting Pill (keeps last rendered frame visible - NEVER black screen!)
        if (snap.phase == ConnectionPhase.RECONNECTING) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 14.dp),
                shape = CircleShape,
                color = p.brand.copy(alpha = 0.86f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f)),
                shadowElevation = 10.dp,
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), color = Color.White, strokeWidth = 2.dp)
                    Text(
                        snap.phaseDetail.ifBlank { "网络切换波动，正在保持画面重连…" },
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "退出",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.25f))
                            .clickable { disconnectGracefully() }
                            .padding(horizontal = 9.dp, vertical = 3.dp),
                    )
                }
            }
        } else if (snap.phase == ConnectionPhase.DISCONNECTING) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                awaitPointerEvent().changes.forEach { it.consume() }
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = Color(0xEC121622),
                    border = BorderStroke(1.dp, Color(0x28FFFFFF)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), color = p.cyan, strokeWidth = 2.4.dp)
                        Text("正在等待电脑端确认退出…", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        } else if (snap.phase != ConnectionPhase.CONNECTED) {
            ConnectingOrErrorOverlay(
                snap = snap,
                onRetry = { manager.retryActiveConnection() },
                onRetryWithPin = { pin -> manager.retryWithPin(pin) },
                onCancel = { disconnectGracefully() },
            )
        }
    }

    if (showFileTransferModal) {
        FileTransferModal(
            manager = manager,
            snap = snap,
            onDismiss = { showFileTransferModal = false },
        )
    }

    if (showTerminalModal) {
        RemoteTerminalModal(
            manager = manager,
            snap = snap,
            onDismiss = { showTerminalModal = false },
        )
    }
}

@Composable
private fun RailActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Column(
        modifier = Modifier
            .size(width = 54.dp, height = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) p.brand else Color.Transparent)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (active) Color.White else Color.White.copy(alpha = 0.88f),
            modifier = Modifier.size(19.dp),
        )
        Spacer(Modifier.height(3.dp))
        Text(
            text = label,
            color = if (active) Color.White else Color.White.copy(alpha = 0.84f),
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun DockActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Column(
        modifier = modifier
            .height(44.dp)
            .clip(CircleShape)
            .background(if (active) p.brand else Color.Transparent)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(17.dp))
        Text(label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun ControlModeQuickPopover(
    currentMode: TouchControlMode,
    onSelectMode: (TouchControlMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalStrataPalette.current
    val items = listOf(
        Triple(TouchControlMode.DIRECT_TOUCH, "屏幕触控", "指哪点哪 · 隐藏指针"),
        Triple(TouchControlMode.TRACKPAD, "鼠标指针", "精准指针 · 悬浮左右键"),
        Triple(TouchControlMode.TABLET_MULTI, "平板触控", "多指手势 · 触屏游戏"),
        Triple(TouchControlMode.GAME_MOUSE, "游戏视角", "FPS 3D 相对鼠标锁定"),
    )
    Surface(
        modifier = modifier.width(214.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xEB121622),
        border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        shadowElevation = 16.dp,
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "触控模式",
                color = Color.White.copy(alpha = 0.62f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
            items.forEach { (mode, title, desc) ->
                val selected = currentMode == mode
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(11.dp))
                        .background(if (selected) p.brand.copy(alpha = 0.30f) else Color.Transparent)
                        .clickable { onSelectMode(mode) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text(desc, color = Color.White.copy(alpha = 0.58f), fontSize = 10.5.sp)
                    }
                    if (selected) {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = p.cyan, modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickActionsPopover(
    canControl: Boolean,
    onShowDesktop: () -> Unit,
    onAllWindows: () -> Unit,
    onTaskManager: () -> Unit,
    onScreenshot: () -> Unit,
    onEnterPip: () -> Unit,
    onRequestKeyframe: () -> Unit,
    onLockPc: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalStrataPalette.current
    Surface(
        modifier = modifier.width(226.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xEB121622),
        border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        shadowElevation = 16.dp,
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                "快捷操作",
                color = Color.White.copy(alpha = 0.62f),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
            QuickPopoverRow(Icons.Rounded.DesktopWindows, "显示桌面 (Win+D)", p.cyan, enabled = canControl, onClick = onShowDesktop)
            QuickPopoverRow(Icons.Rounded.ViewCarousel, "所有窗口 (Win+Tab)", p.cyan, enabled = canControl, onClick = onAllWindows)
            QuickPopoverRow(Icons.Rounded.Bolt, "任务管理器 (Ctrl+Shift+Esc)", p.warn, enabled = canControl, onClick = onTaskManager)
            QuickPopoverRow(Icons.Rounded.CameraAlt, "无损截图", p.online, enabled = true, onClick = onScreenshot)
            QuickPopoverRow(Icons.Rounded.PictureInPictureAlt, "小窗模式 (PiP)", p.brand, enabled = true, onClick = onEnterPip)
            QuickPopoverRow(Icons.Rounded.Refresh, "恢复关键帧", p.cyan, enabled = true, onClick = onRequestKeyframe)
            QuickPopoverRow(Icons.Rounded.Lock, "锁定电脑 (Win+L)", p.danger, enabled = canControl, onClick = onLockPc)
        }
    }
}

@Composable
private fun QuickPopoverRow(
    icon: ImageVector,
    label: String,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (enabled) tint else Color.White.copy(alpha = 0.35f),
            modifier = Modifier.size(16.dp),
        )
        Text(
            label,
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.38f),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun MinimalVerticalHud(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
    connectedStartMs: Long,
    modifier: Modifier = Modifier,
) {
    val stats by manager.streamStats.collectAsState()
    var elapsedSec by remember(connectedStartMs) { mutableLongStateOf(0L) }
    LaunchedEffect(connectedStartMs) {
        if (connectedStartMs > 0L) {
            while (true) {
                elapsedSec = ((System.currentTimeMillis() - connectedStartMs) / 1000L).coerceAtLeast(0L)
                delay(1000L)
            }
        }
    }

    val tel = stats.telemetry
    val routeText = tel.route.ifBlank { snap.routeLabel.ifBlank { "直连" } }
    val fpsVal = if (tel.fps > 0.1) tel.fps else stats.decodedFps
    val bitrateMbps = tel.bitrateKbps / 1000.0
    val bitrateStr = if (bitrateMbps >= 1.0) {
        String.format("%.1f Mbps", bitrateMbps)
    } else {
        "${tel.bitrateKbps} Kbps"
    }
    val codecText = buildString {
        append(if (snap.videoIsHevc) "HEVC" else "H.264")
        if (snap.videoHdr10) append(" HDR10")
        if (snap.yuv444) append(" 4:4:4")
    }
    val clockStr = String.format("%02d:%02d:%02d", elapsedSec / 3600, (elapsedSec / 60) % 60, elapsedSec % 60)

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(Color.Black.copy(alpha = 0.28f))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(1.5.dp),
    ) {
        HudLine(clockStr)
        HudLine(if (tel.upgrading) "$routeText ↗直连探测" else routeText)
        HudLine("${fpsVal.roundToInt()} fps")
        HudLine(bitrateStr)
        HudLine("RTT ${tel.rttMs}ms · 抖动 ${String.format("%.1f", tel.jitterMs)}ms")
        HudLine("${String.format("%.1f", stats.decodeLatencyMs)} ms dec")
        HudLine("丢包 ${String.format("%.1f", tel.lossPct)}% · FEC ${tel.fecRecovered}")
        HudLine("${snap.videoWidth}×${snap.videoHeight}")
        HudLine(codecText)
    }
}

@Composable
private fun HudLine(text: String) {
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.78f),
        fontSize = 9.5.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun ConnectingOrErrorOverlay(
    snap: SessionUiSnapshot,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onRetryWithPin: ((String) -> Unit)? = null,
) {
    val p = LocalStrataPalette.current
    val isFailure = snap.phase == ConnectionPhase.ERROR || snap.phase == ConnectionPhase.CLOSED
    val stage = snap.phase.stageIndex
    val steps = listOf(
        "探测局域网 / IPv6 / 外网最佳线路",
        "建立端到端加密安全通道",
        "校验电脑身份指纹与授权",
        "已授权，等待电脑启动串流",
        "等待首帧画面",
    )
    var pinInput by remember(snap.requiresPin, snap.errorDetail) { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xC80A0D16))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent().changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xF0151A28),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
            shadowElevation = 20.dp,
        ) {
            Column(
                modifier = Modifier.padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (isFailure) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = p.warn, modifier = Modifier.size(42.dp))
                    Text("未能连接到 ${snap.peerName}", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = Color.White)
                    Text(
                        snap.errorDetail?.ifBlank { snap.phaseDetail }
                            ?: "请确认电脑端保持唤醒与联网状态，或在设置页运行一次一键网络诊断。",
                        color = Color(0xFFCBD5E1),
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center,
                    )

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0x14FFFFFF),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("快速排查建议：", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text("• 确认电脑端「Strata Remote」已运行且处于在线状态", color = Color(0xFF94A3B8), fontSize = 11.sp)
                            Text("• 确认手机与电脑同网或设备空间信令状态正常", color = Color(0xFF94A3B8), fontSize = 11.sp)
                            Text("• 严苛内网受限时，可在设置页配置自定义 TURN 中继", color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }

                    if (snap.requiresPin && onRetryWithPin != null) {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { pinInput = it },
                            label = { Text("被控端 6 位 PIN 或固定密码") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) { Text("返回列表", color = Color.White) }
                        Button(
                            onClick = {
                                if (snap.requiresPin && onRetryWithPin != null && pinInput.isNotBlank()) {
                                    onRetryWithPin(pinInput.trim())
                                } else {
                                    onRetry()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(if (snap.requiresPin && onRetryWithPin != null && pinInput.isNotBlank()) "验证并重连" else "重试连接")
                        }
                    }
                } else {
                    StrataBrandBadge(size = 54.dp, cornerRadius = 14.dp)
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("正在连接 ${snap.peerName}", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Color.White)
                        Text(
                            snap.phaseDetail.ifBlank { snap.phase.displayTitle },
                            color = p.cyan,
                            fontSize = 12.5.sp,
                            textAlign = TextAlign.Center,
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0x14FFFFFF),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            steps.forEachIndexed { idx, title ->
                                val stepIdx = idx + 1
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    when {
                                        stage > stepIdx -> Icon(
                                            Icons.Rounded.CheckCircle,
                                            contentDescription = null,
                                            tint = p.online,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        stage == stepIdx -> CircularProgressIndicator(
                                            modifier = Modifier.size(15.dp),
                                            color = p.cyan,
                                            strokeWidth = 2.dp,
                                        )
                                        else -> Box(
                                            modifier = Modifier
                                                .size(14.dp)
                                                .border(1.5.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                                        )
                                    }
                                    Text(
                                        title,
                                        color = if (stage >= stepIdx) Color.White else Color.White.copy(alpha = 0.45f),
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                    }

                    TextButton(onClick = onCancel) {
                        Text("取消连接", color = Color.White.copy(alpha = 0.78f), fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeadlessWorkspaceScreen(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
    onExit: () -> Unit,
) {
    val p = LocalStrataPalette.current
    var tabIndex by remember { mutableStateOf(0) }

    LaunchedEffect(snap.phase) {
        if (snap.phase == ConnectionPhase.CONNECTED) {
            manager.browseRemotePath("")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(p.canvas)
            .windowInsetsPadding(ComposeWindowInsets.safeDrawing),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = onExit) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "断开返回", tint = p.textPrimary)
                }
                Column {
                    Text("${snap.peerName} · 无画面管理", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = p.textPrimary)
                    Text(
                        "${snap.phase.displayTitle} ${if (snap.routeLabel.isNotBlank()) "· ${snap.routeLabel}" else ""}",
                        fontSize = 12.sp,
                        color = p.textSecondary,
                    )
                }
            }
        }

        if (snap.phase != ConnectionPhase.CONNECTED) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                ConnectingOrErrorOverlay(
                    snap = snap,
                    onRetry = { manager.retryActiveConnection() },
                    onRetryWithPin = { pin -> manager.retryWithPin(pin) },
                    onCancel = onExit,
                )
            }
        } else {
            TabRow(selectedTabIndex = tabIndex, containerColor = p.card) {
                Tab(selected = tabIndex == 0, onClick = { tabIndex = 0 }, text = { Text("远程文件传输") })
                Tab(
                    selected = tabIndex == 1,
                    onClick = {
                        tabIndex = 1
                        if (snap.terminalState == TerminalUiState.IDLE) manager.openTerminal()
                    },
                    text = { Text("远程终端 PTY") },
                )
            }
            Box(modifier = Modifier.weight(1f)) {
                if (tabIndex == 0) {
                    FileTransferContent(manager = manager, snap = snap)
                } else {
                    RemoteTerminalContent(manager = manager, snap = snap)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileTransferModal(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = p.card,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(540.dp),
        ) {
            FileTransferContent(manager = manager, snap = snap)
        }
    }
}

@Composable
private fun FileTransferContent(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
) {
    val p = LocalStrataPalette.current
    var subTab by remember { mutableIntStateOf(0) } // 0 = Browse, 1 = History
    var selectedPaths by remember(snap.remotePath) { mutableStateOf(setOf<String>()) }
    val uploadPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) manager.uploadUriToRemote(uri)
    }

    val selectableFiles = snap.remoteFiles.filter { !it.isDir }
    val selectedEntries = selectableFiles.filter { it.path in selectedPaths }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TabRow(selectedTabIndex = subTab, containerColor = p.surface2, modifier = Modifier.clip(RoundedCornerShape(12.dp))) {
            Tab(
                selected = subTab == 0,
                onClick = { subTab = 0 },
                text = { Text("电脑文件浏览", fontSize = 12.5.sp) },
            )
            Tab(
                selected = subTab == 1,
                onClick = { subTab = 1 },
                text = { Text("传输记录 (${snap.transferHistory.size})", fontSize = 12.5.sp) },
            )
        }

        // .part Resumable Transfer Card (visible across both tabs when active)
        snap.activeTransfer?.let { tx ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, if (tx.error != null) p.danger else p.brand.copy(alpha = 0.4f)),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "${if (tx.isUpload) "上传" else "下载"}：${tx.name}",
                                fontSize = 12.5.sp,
                                color = p.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                buildString {
                                    append(if (tx.isUpload) "支持分块断点续传" else "支持 .part 断点续传与 SHA-256 校验")
                                    if (snap.downloadQueueCount > 0) append(" · 队列待传输 ${snap.downloadQueueCount} 项")
                                },
                                fontSize = 10.5.sp,
                                color = p.textSecondary,
                            )
                        }
                        Text(
                            when {
                                tx.error != null -> tx.error
                                tx.completed -> "校验通过 · 已完成"
                                tx.paused -> "已暂停"
                                else -> "${FilePathGuard.formatBytes(tx.doneBytes)} / ${FilePathGuard.formatBytes(tx.totalBytes)}"
                            },
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (tx.error != null) p.danger else if (tx.completed) p.online else p.cyan,
                        )
                    }
                    if (!tx.completed && tx.error == null && tx.totalBytes > 0) {
                        LinearProgressIndicator(
                            progress = { (tx.doneBytes.toFloat() / tx.totalBytes.toFloat()).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape),
                        )
                    }
                    if (!tx.completed && tx.error == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (tx.isUpload) {
                                OutlinedButton(
                                    onClick = {
                                        if (tx.paused) manager.resumeActiveUpload() else manager.pauseActiveUpload()
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    shape = RoundedCornerShape(9.dp),
                                ) {
                                    Icon(
                                        if (tx.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (tx.paused) "继续" else "暂停", fontSize = 11.5.sp)
                                }
                            }
                            TextButton(
                                onClick = { manager.cancelActiveTransfer() },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Icon(Icons.Rounded.Cancel, contentDescription = null, tint = p.danger, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("取消传输", color = p.danger, fontSize = 11.5.sp)
                            }
                        }
                    }
                    tx.savedLocalPath?.takeIf { tx.completed }?.let { localPath ->
                        Text("已保存：$localPath", fontSize = 10.5.sp, color = p.textSecondary)
                    }
                }
            }
        }

        if (subTab == 0) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(
                    onClick = {
                        val norm = snap.remotePath.replace('\\', '/').trimEnd('/')
                        val parent = norm.substringBeforeLast('/', "")
                        manager.browseRemotePath(parent)
                    },
                ) {
                    Icon(Icons.Rounded.ArrowUpward, contentDescription = "上级目录", tint = p.textPrimary)
                }
                Text(
                    snap.remotePath.ifBlank { "此电脑 / 主目录" },
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = p.textPrimary,
                )
                if (selectableFiles.isNotEmpty()) {
                    val allSelected = selectedPaths.size == selectableFiles.size
                    TextButton(
                        onClick = {
                            selectedPaths = if (allSelected) emptySet() else selectableFiles.map { it.path }.toSet()
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Text(if (allSelected) "取消全选" else "全选", fontSize = 12.sp, color = p.brand)
                    }
                }
                IconButton(onClick = { manager.browseRemotePath(snap.remotePath) }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "刷新", tint = p.brand)
                }
                Button(
                    onClick = { uploadPicker.launch(arrayOf("*/*")) },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("上传", fontSize = 12.sp)
                }
            }

            Surface(
                shape = RoundedCornerShape(10.dp),
                color = p.surface2,
                border = BorderStroke(1.dp, p.border),
            ) {
                val saveDirText = snap.hostFileSaveDir.ifBlank { "主机默认接收目录" }
                Text(
                    "上传文件将自动保存至电脑默认接收目录：$saveDirText",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    fontSize = 11.5.sp,
                    color = p.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (snap.fileListLoading) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            snap.fileError?.let { err ->
                Text(err, color = p.danger, fontSize = 12.sp)
            }

            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(snap.remoteFiles) { entry ->
                    val checked = entry.path in selectedPaths
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (checked) p.brand.copy(alpha = 0.14f) else p.surface2,
                        border = if (checked) BorderStroke(1.dp, p.brand.copy(alpha = 0.45f)) else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (entry.isDir) {
                                    manager.browseRemotePath(entry.path)
                                } else {
                                    selectedPaths = if (checked) {
                                        selectedPaths - entry.path
                                    } else {
                                        selectedPaths + entry.path
                                    }
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (!entry.isDir) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { next ->
                                        selectedPaths = if (next) {
                                            selectedPaths + entry.path
                                        } else {
                                            selectedPaths - entry.path
                                        }
                                    },
                                )
                            } else {
                                Icon(
                                    Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = p.warn,
                                    modifier = Modifier.padding(horizontal = 6.dp),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(entry.name, fontSize = 13.sp, color = p.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (entry.isDir) "文件夹 · 点击进入" else FilePathGuard.formatBytes(entry.sizeBytes),
                                    fontSize = 11.sp,
                                    color = p.textSecondary,
                                )
                            }
                            if (!entry.isDir) {
                                IconButton(
                                    onClick = { manager.downloadRemoteFile(entry) },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(Icons.Rounded.Download, contentDescription = "单个下载", tint = p.brand, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }

            if (selectedEntries.isNotEmpty()) {
                val totalSelectedBytes = selectedEntries.sumOf { it.sizeBytes.coerceAtLeast(0L) }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = p.brand.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, p.brand.copy(alpha = 0.4f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "已选 ${selectedEntries.size} 项 (${FilePathGuard.formatBytes(totalSelectedBytes)})",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = p.textPrimary,
                        )
                        Button(
                            onClick = {
                                manager.enqueueRemoteDownloads(selectedEntries)
                                selectedPaths = emptySet()
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("立即下载 (${selectedEntries.size})", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        } else {
            if (snap.transferHistory.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Rounded.History, contentDescription = null, tint = p.textSecondary.copy(alpha = 0.6f), modifier = Modifier.size(34.dp))
                        Text("暂无本次会话的文件传输记录", color = p.textSecondary, fontSize = 13.sp)
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(snap.transferHistory, key = { it.id }) { item ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = p.surface2,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    if (item.isUpload) Icons.Rounded.Upload else Icons.Rounded.Download,
                                    contentDescription = null,
                                    tint = if (item.completed) p.online else p.danger,
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(item.name, fontSize = 13.sp, color = p.textPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${if (item.isUpload) "上传" else "下载"} · ${FilePathGuard.formatBytes(item.totalBytes)}" +
                                            if (item.error != null) " · ${item.error}" else " · 已完成",
                                        fontSize = 11.sp,
                                        color = if (item.completed) p.textSecondary else p.danger,
                                    )
                                    item.savedLocalPath?.let { path ->
                                        Text(path, fontSize = 10.sp, color = p.textSecondary.copy(alpha = 0.72f), maxLines = 1, overflow = TextOverflow.Ellipsis)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteTerminalModal(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
    onDismiss: () -> Unit,
) {
    val p = LocalStrataPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = p.card,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(540.dp),
        ) {
            RemoteTerminalContent(manager = manager, snap = snap)
        }
    }
}

@Composable
private fun RemoteTerminalContent(
    manager: StrataSessionManager,
    snap: SessionUiSnapshot,
) {
    val p = LocalStrataPalette.current
    val listState = rememberLazyListState()
    var cmdText by remember { mutableStateOf("") }

    LaunchedEffect(snap.terminalLines.size) {
        if (snap.terminalLines.isNotEmpty()) {
            listState.animateScrollToItem(snap.terminalLines.lastIndex)
        }
    }

    fun submitCommand() {
        val payload = if (cmdText.isEmpty()) "\r" else "$cmdText\r"
        manager.sendTerminalInput(payload)
        cmdText = ""
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = snap.terminalShell == "cmd",
                    onClick = { manager.openTerminal("cmd") },
                    label = { Text("CMD", fontSize = 11.sp) },
                )
                FilterChip(
                    selected = snap.terminalShell == "powershell",
                    onClick = { manager.openTerminal("powershell") },
                    label = { Text("PowerShell", fontSize = 11.sp) },
                )
            }
            TextButton(onClick = { manager.clearTerminalOutput() }) {
                Text("清屏", fontSize = 11.5.sp)
            }
        }

        // Quick PTY control keys: Empty Enter (\r), Ctrl+C, Tab, Arrow keys
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TerminalKeyChip("↵ 回车刷新") { manager.sendTerminalInput("\r") }
            TerminalKeyChip("Ctrl+C", tint = p.warn) { manager.sendTerminalInput("\u0003") }
            TerminalKeyChip("Tab") { manager.sendTerminalInput("\t") }
            TerminalKeyChip("↑") { manager.sendTerminalInput("\u001B[A") }
            TerminalKeyChip("↓") { manager.sendTerminalInput("\u001B[B") }
            TerminalKeyChip("←") { manager.sendTerminalInput("\u001B[D") }
            TerminalKeyChip("→") { manager.sendTerminalInput("\u001B[C") }
        }

        if (snap.terminalState == TerminalUiState.UNAVAILABLE) {
            Text(snap.terminalError ?: "远程终端启动失败", color = p.danger, fontSize = 12.sp)
        }

        Surface(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF0A0E17),
            border = BorderStroke(1.dp, Color(0x22FFFFFF)),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(10.dp),
            ) {
                items(snap.terminalLines) { line ->
                    Text(
                        text = line,
                        color = Color(0xFFE2E8F0),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = cmdText,
                onValueChange = { cmdText = it },
                placeholder = { Text("输入命令回车执行，留空直接发送 \\r…") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { submitCommand() }),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp),
            )
            IconButton(onClick = { submitCommand() }) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "执行命令", tint = p.cyan)
            }
        }
    }
}

@Composable
private fun TerminalKeyChip(
    label: String,
    tint: Color? = null,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = p.surface2,
        border = BorderStroke(1.dp, p.border),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            color = tint ?: p.textPrimary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}
