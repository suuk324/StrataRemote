package com.strata.remote.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.KeyboardHide
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.strata.remote.ImeStickyModifier
import com.strata.remote.NativeImeBridgeView
import com.strata.remote.TouchAndPeripheralController
import com.strata.remote.ui.theme.LocalStrataPalette
import kotlin.math.abs

enum class KeyboardInputBarMode(val label: String) {
    DIRECT("直打"),
    PREVIEW("预览发送"),
}

/**
 * Shared live IME composing/committed echo & preview-send state aligned with iOS
 * `KeyboardShortcutBar.swift:KeyboardInputPreviewState`.
 */
@Stable
class KeyboardInputPreviewState {
    var inputMode by mutableStateOf(KeyboardInputBarMode.DIRECT)
    var isCollapsed by mutableStateOf(false)
    var composingText by mutableStateOf("")
    var recentCommittedEcho by mutableStateOf("")
    var draftText by mutableStateOf("")
    var manualAvoidanceOffsetPx by mutableFloatStateOf(0f)

    fun appendCommittedEcho(text: String) {
        val normalized = text
            .replace("\r\n", " ")
            .replace("\n", "↵")
            .replace("\t", "⇥")
        if (normalized.isEmpty()) return
        val combined = recentCommittedEcho + normalized
        recentCommittedEcho = if (combined.length > 24) combined.takeLast(24) else combined
    }

    fun backspaceCommittedEcho() {
        if (recentCommittedEcho.isNotEmpty()) {
            recentCommittedEcho = recentCommittedEcho.dropLast(1)
        }
    }

    fun resetOnKeyboardDismiss() {
        composingText = ""
        manualAvoidanceOffsetPx = 0f
    }
}

/**
 * Collapsible 1-line Live Input Echo & Preview-Send Strip (`直打` <-> `预览发送`) +
 * manual vertical nudge (`↑` / `↓` / `归位`), 1:1 aligned with iOS `KeyboardLiveEchoBar`.
 */
@Composable
fun KeyboardLiveEchoBar(
    state: KeyboardInputPreviewState,
    onSendPreviewText: (String) -> Unit,
    onDismissKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalStrataPalette.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val nudgeStepPx = with(density) { 28.dp.toPx() }
    val nudgeLimitPx = with(density) { 220.dp.toPx() }
    val draftFocusRequester = remember { FocusRequester() }

    LaunchedEffect(state.inputMode, state.isCollapsed) {
        if (state.inputMode == KeyboardInputBarMode.PREVIEW && !state.isCollapsed) {
            runCatching { draftFocusRequester.requestFocus() }
        }
    }

    fun sendDraftIfNeeded() {
        val text = state.draftText
        if (text.isEmpty()) return
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        state.draftText = ""
        state.appendCommittedEcho(text)
        onSendPreviewText(text)
    }

    val controlHeight = if (state.isCollapsed) 24.dp else 28.dp

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Mode switch pill: 直打 / 预览发送
        Row(
            modifier = Modifier
                .height(controlHeight)
                .clip(CircleShape)
                .background(if (state.inputMode == KeyboardInputBarMode.DIRECT) Color.White.copy(alpha = 0.16f) else p.brand)
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    state.inputMode = if (state.inputMode == KeyboardInputBarMode.DIRECT) {
                        KeyboardInputBarMode.PREVIEW
                    } else {
                        KeyboardInputBarMode.DIRECT
                    }
                }
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(
                imageVector = if (state.inputMode == KeyboardInputBarMode.DIRECT) Icons.Rounded.Bolt else Icons.Rounded.ChatBubble,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(11.dp),
            )
            Text(
                text = state.inputMode.label,
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }

        if (state.isCollapsed) {
            Box(modifier = Modifier.weight(1f)) {
                if (state.composingText.isNotEmpty()) {
                    Text(
                        text = state.composingText,
                        color = p.cyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        text = "输入回显已收起",
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                        maxLines = 1,
                    )
                }
            }
        } else if (state.inputMode == KeyboardInputBarMode.DIRECT) {
            // Live direct-stream echo area (shows committed ~24 chars + active cyan underlined composing text)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(28.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (state.recentCommittedEcho.isEmpty() && state.composingText.isEmpty()) {
                    Text(
                        text = "直打实时回显 · 拼音与输入实时预览",
                        color = Color.White.copy(alpha = 0.48f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (state.recentCommittedEcho.isNotEmpty()) {
                            Text(
                                text = state.recentCommittedEcho,
                                color = Color.White.copy(alpha = 0.90f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                        }
                        if (state.composingText.isNotEmpty()) {
                            Text(
                                text = state.composingText,
                                color = p.cyan,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                textDecoration = TextDecoration.Underline,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (state.recentCommittedEcho.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清除回显",
                            tint = Color.White.copy(alpha = 0.50f),
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { state.recentCommittedEcho = "" },
                        )
                    }
                }
            }
        } else {
            // Visible Preview & Send draft editor
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(28.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White.copy(alpha = 0.11f))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (state.draftText.isEmpty()) {
                            Text(
                                text = "输入文本后点发送…",
                                color = Color.White.copy(alpha = 0.45f),
                                fontSize = 11.5.sp,
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = state.draftText,
                            onValueChange = { state.draftText = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Color.White, fontSize = 12.sp),
                            cursorBrush = SolidColor(p.cyan),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(onSend = { sendDraftIfNeeded() }),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(draftFocusRequester),
                        )
                    }
                    if (state.draftText.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清空",
                            tint = Color.White.copy(alpha = 0.50f),
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { state.draftText = "" },
                        )
                    }
                }

                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(CircleShape)
                        .background(if (state.draftText.isNotEmpty()) p.brand else Color.White.copy(alpha = 0.12f))
                        .clickable(enabled = state.draftText.isNotEmpty()) { sendDraftIfNeeded() }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "发送",
                        color = if (state.draftText.isNotEmpty()) Color.White else Color.White.copy(alpha = 0.45f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Manual screen vertical nudge controls (↑ / ↓ / 归位)
        Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(width = 24.dp, height = controlHeight)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        state.manualAvoidanceOffsetPx = (state.manualAvoidanceOffsetPx + nudgeStepPx).coerceAtMost(nudgeLimitPx)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowUpward, contentDescription = "画面上移", tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(13.dp))
            }
            Box(
                modifier = Modifier
                    .size(width = 24.dp, height = controlHeight)
                    .clip(RoundedCornerShape(7.dp))
                    .background(Color.White.copy(alpha = 0.12f))
                    .clickable {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        state.manualAvoidanceOffsetPx = (state.manualAvoidanceOffsetPx - nudgeStepPx).coerceAtLeast(-nudgeLimitPx)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowDownward, contentDescription = "画面下移", tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(13.dp))
            }
            AnimatedVisibility(visible = abs(state.manualAvoidanceOffsetPx) > 1f) {
                Box(
                    modifier = Modifier
                        .height(controlHeight)
                        .clip(RoundedCornerShape(7.dp))
                        .background(p.cyan.copy(alpha = 0.26f))
                        .clickable {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            state.manualAvoidanceOffsetPx = 0f
                        }
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("归位", color = p.cyan, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Collapse / Expand echo strip button
        Box(
            modifier = Modifier
                .size(width = 26.dp, height = controlHeight)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.14f))
                .clickable { state.isCollapsed = !state.isCollapsed },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (state.isCollapsed) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (state.isCollapsed) "展开回显条" else "收起回显条",
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(16.dp),
            )
        }

        // Dismiss keyboard button
        Box(
            modifier = Modifier
                .size(width = 26.dp, height = controlHeight)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.14f))
                .clickable {
                    state.resetOnKeyboardDismiss()
                    onDismissKeyboard()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardHide,
                contentDescription = "收起键盘",
                tint = Color.White.copy(alpha = 0.9f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
fun StreamNativeImeAccessoryBar(
    imeView: NativeImeBridgeView?,
    previewState: KeyboardInputPreviewState,
    onSendPreviewText: (String) -> Unit,
    onSendClipboard: () -> Unit,
    onSwitchToPcKeyboard: () -> Unit,
    onDismiss: () -> Unit,
    onBarHeightChangedPx: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = LocalStrataPalette.current
    var stickyVersion by remember { mutableIntStateOf(0) }
    val isCtrl = remember(stickyVersion, imeView) { imeView?.isStickyModifierActive(ImeStickyModifier.CTRL) == true }
    val isAlt = remember(stickyVersion, imeView) { imeView?.isStickyModifierActive(ImeStickyModifier.ALT) == true }
    val isShift = remember(stickyVersion, imeView) { imeView?.isStickyModifierActive(ImeStickyModifier.SHIFT) == true }
    val isWin = remember(stickyVersion, imeView) { imeView?.isStickyModifierActive(ImeStickyModifier.WIN) == true }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                onBarHeightChangedPx(coords.size.height.toFloat())
            }
            .padding(horizontal = 8.dp, vertical = 4.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xEA121622),
        border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
        shadowElevation = 10.dp,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            KeyboardLiveEchoBar(
                state = previewState,
                onSendPreviewText = onSendPreviewText,
                onDismissKeyboard = onDismiss,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StreamImeKeyPill("Esc", false) { imeView?.sendHardwareKeyTap(0x1B, 0x01) }
                    StreamImeKeyPill("Tab", false) { imeView?.sendHardwareKeyTap(0x09, 0x0F) }
                    StreamImeKeyPill("Ctrl", isCtrl) {
                        imeView?.toggleStickyModifier(ImeStickyModifier.CTRL)
                        stickyVersion++
                    }
                    StreamImeKeyPill("Alt", isAlt) {
                        imeView?.toggleStickyModifier(ImeStickyModifier.ALT)
                        stickyVersion++
                    }
                    StreamImeKeyPill("Shift", isShift) {
                        imeView?.toggleStickyModifier(ImeStickyModifier.SHIFT)
                        stickyVersion++
                    }
                    StreamImeKeyPill("Win", isWin) {
                        imeView?.toggleStickyModifier(ImeStickyModifier.WIN)
                        stickyVersion++
                    }
                    StreamImeKeyPill("Del", false) { imeView?.sendHardwareKeyTap(0x2E, 0x53, true) }
                    StreamImeKeyPill("←", false) { imeView?.sendHardwareKeyTap(0x25, 0x4B, true) }
                    StreamImeKeyPill("↑", false) { imeView?.sendHardwareKeyTap(0x26, 0x48, true) }
                    StreamImeKeyPill("↓", false) { imeView?.sendHardwareKeyTap(0x28, 0x50, true) }
                    StreamImeKeyPill("→", false) { imeView?.sendHardwareKeyTap(0x27, 0x4D, true) }
                    StreamImeKeyPill("粘贴剪贴板", false, onSendClipboard)
                }

                Text(
                    text = "PC 65%",
                    color = p.cyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(p.brand.copy(alpha = 0.24f))
                        .clickable(onClick = onSwitchToPcKeyboard)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                )
            }
        }
    }
}

@Composable
fun StreamPcKeyboardWithEchoBar(
    controller: TouchAndPeripheralController,
    previewState: KeyboardInputPreviewState,
    onSendPreviewText: (String) -> Unit,
    onClose: () -> Unit,
    onSwitchToNativeIme: () -> Unit,
    onSendClipboard: () -> Unit,
    onSendCtrlAltDel: () -> Unit,
    onBarHeightChangedPx: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { coords ->
                onBarHeightChangedPx(coords.size.height.toFloat())
            },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xEA121622),
            border = BorderStroke(1.dp, Color(0x2EFFFFFF)),
            shadowElevation = 8.dp,
        ) {
            KeyboardLiveEchoBar(
                state = previewState,
                onSendPreviewText = onSendPreviewText,
                onDismissKeyboard = onClose,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }
        KeyboardShortcutBar(
            controller = controller,
            onClose = onClose,
            onSwitchToNativeIme = onSwitchToNativeIme,
            onSendClipboard = onSendClipboard,
            onSendCtrlAltDel = onSendCtrlAltDel,
        )
    }
}

@Composable
private fun StreamImeKeyPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val p = LocalStrataPalette.current
    Box(
        modifier = Modifier
            .height(29.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) p.brand else Color(0x24FFFFFF))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium)
    }
}
