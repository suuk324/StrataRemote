import SwiftUI
import UIKit

private enum KeymapEditorSheet: Identifiable {
    case addWidget
    case rebindPcKey(itemId: String)
    case rebindGamepadButton(itemId: String)
    case comboBuilder(itemId: String)
    case macroEditor(itemId: String)
    case jsonTransfer

    var id: String {
        switch self {
        case .addWidget: return "addWidget"
        case .rebindPcKey(let id): return "rebindPc_\(id)"
        case .rebindGamepadButton(let id): return "rebindGp_\(id)"
        case .comboBuilder(let id): return "combo_\(id)"
        case .macroEditor(let id): return "macro_\(id)"
        case .jsonTransfer: return "json"
        }
    }
}

/// Hosts the 10-finger UIKit `MultiTouchGameOverlayRepresentable` plus the Schema v2
/// Visual Keymap Editor (Full Visual PC Key & Xbox Picker, Combo Builder, Macro Editor,
/// 2.5% Snap-to-Grid, 1-Tap Duplicate, Shape/Opacity/Trigger/DragToAim Inspector, JSON Import/Export).
struct VirtualGamepadOverlayView: View {
    @ObservedObject var store: VirtualProfileStore
    @Binding var editMode: Bool
    var sensitivity: Double = 1.65
    let isPhoneLandscape: Bool
    var renderedDesktopRect: () -> CGRect = { CGRect(x: 0, y: 0, width: 1, height: 1) }
    let sendInput: ([InputEvent]) -> Void
    let onProfileNameChanged: (String, String?) -> Void

    @State private var selectedItemId: String?
    @State private var snapToGrid = true
    @State private var activeSheet: KeymapEditorSheet?
    @State private var jsonDraft = ""
    @State private var jsonStatus: String?
    @State private var showRename = false
    @State private var showDelete = false
    @State private var showInvalidName = false
    @State private var profileName = ""

    var body: some View {
        ZStack {
            MultiTouchGameOverlayRepresentable(
                store: store,
                editMode: $editMode,
                selectedItemId: $selectedItemId,
                snapToGrid: snapToGrid,
                sensitivity: sensitivity,
                isPhoneLandscape: isPhoneLandscape,
                renderedDesktopRect: renderedDesktopRect,
                sendInput: sendInput
            )
            .ignoresSafeArea()

            if editMode {
                VStack {
                    topEditorToolbar
                    Spacer()
                    if let selId = selectedItemId,
                       let item = store.currentProfile.activeItems(isCompactPhone: isPhoneLandscape).first(where: { $0.id == selId }) {
                        itemInspectorBar(item: item, selId: selId)
                    }
                }
            }
        }
        .alert("重命名方案", isPresented: $showRename) {
            TextField("方案名称", text: $profileName)
            Button("保存") {
                let oldName = store.currentProfile.name
                if store.renameCurrentProfile(profileName) {
                    onProfileNameChanged(oldName, store.currentProfile.name)
                } else {
                    showInvalidName = true
                }
            }
            Button("取消", role: .cancel) {}
        }
        .alert("请输入 1–64 个字符且不重复的方案名称", isPresented: $showInvalidName) {
            Button("确定") {}
        }
        .confirmationDialog("删除当前方案？", isPresented: $showDelete, titleVisibility: .visible) {
            Button("删除方案", role: .destructive) {
                let oldName = store.currentProfile.name
                selectedItemId = nil
                store.deleteCurrentProfile()
                onProfileNameChanged(oldName, nil)
            }
        }
        .sheet(item: $activeSheet) { sheet in
            switch sheet {
            case .addWidget:
                VisualKeyPickerSheet(
                    mode: .addWidget,
                    onAddWidget: { newItem in
                        store.updateItems(forPhoneLandscape: isPhoneLandscape) { $0.append(newItem) }
                        selectedItemId = newItem.id
                        if newItem.kind == .comboKeys {
                            activeSheet = .comboBuilder(itemId: newItem.id)
                        } else if newItem.kind == .macroSequence {
                            activeSheet = .macroEditor(itemId: newItem.id)
                        } else {
                            activeSheet = nil
                        }
                    },
                    onPickPcKey: { _ in },
                    onPickGamepadButton: { _ in },
                    onClose: { activeSheet = nil }
                )
                .presentationDetents([.medium, .large])

            case .rebindPcKey(let itemId):
                VisualKeyPickerSheet(
                    mode: .pcKeyOnly,
                    onAddWidget: { _ in },
                    onPickPcKey: { entry in
                        updateItem(itemId) { item in
                            item.scancode = entry.scancode
                            item.extended = entry.extended
                            item.label = entry.label
                        }
                        activeSheet = nil
                    },
                    onPickGamepadButton: { _ in },
                    onClose: { activeSheet = nil }
                )
                .presentationDetents([.medium, .large])

            case .rebindGamepadButton(let itemId):
                VisualKeyPickerSheet(
                    mode: .gamepadOnly,
                    onAddWidget: { _ in },
                    onPickPcKey: { _ in },
                    onPickGamepadButton: { btn in
                        updateItem(itemId) { item in
                            item.gamepadButton = btn
                            item.label = btn.shortLabel
                        }
                        activeSheet = nil
                    },
                    onClose: { activeSheet = nil }
                )
                .presentationDetents([.medium, .large])

            case .comboBuilder(let itemId):
                if let binding = itemBinding(itemId) {
                    ComboKeyBuilderSheet(item: binding) {
                        activeSheet = nil
                    }
                    .presentationDetents([.medium, .large])
                } else {
                    Text("控件已删除")
                }

            case .macroEditor(let itemId):
                if let binding = itemBinding(itemId) {
                    MacroStepEditorSheet(item: binding) {
                        activeSheet = nil
                    }
                    .presentationDetents([.large])
                } else {
                    Text("控件已删除")
                }

            case .jsonTransfer:
                jsonTransferSheet
            }
        }
    }

    // MARK: - Top Editor Toolbar

    private var topEditorToolbar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 9) {
                Text("键位编辑 · \(isPhoneLandscape ? "手机布局" : "平板布局")")
                    .font(.caption.bold())
                    .foregroundStyle(.white)

                Menu {
                    Picker("键位方案", selection: $store.selectedIndex) {
                        ForEach(store.profiles.indices, id: \.self) { index in
                            Text(store.profiles[index].name).tag(index)
                        }
                    }
                    Button("新建方案") { store.createProfile(copyCurrent: false) }
                    Button("复制当前方案") { store.createProfile(copyCurrent: true) }
                    if !store.currentProfileIsBuiltIn {
                        Button("重命名当前方案") {
                            profileName = store.currentProfile.name
                            showRename = true
                        }
                        Button("删除当前方案", role: .destructive) { showDelete = true }
                    }
                    Button("重置全部内置方案", role: .destructive) {
                        selectedItemId = nil
                        store.resetToBuiltInDefaults()
                    }
                } label: {
                    Label(store.currentProfile.name, systemImage: "slider.horizontal.3")
                        .font(.caption.bold())
                }
                .onChange(of: store.selectedIndex) { _ in selectedItemId = nil }

                HStack(spacing: 4) {
                    Image(systemName: "circle.lefthalf.filled")
                        .font(.caption2)
                        .foregroundStyle(.white.opacity(0.75))
                    Slider(
                        value: Binding(
                            get: { store.currentProfile.opacity },
                            set: {
                                var p = store.currentProfile
                                p.opacity = $0
                                store.currentProfile = p
                            }
                        ),
                        in: 0.2...1.0
                    )
                    .frame(width: 76, height: 34)
                    .tint(LumaTheme.brandCyan)
                }

                Button {
                    StrataHaptics.selection()
                    snapToGrid.toggle()
                } label: {
                    Label("吸附", systemImage: "grid")
                        .font(.caption.bold())
                }
                .buttonStyle(.borderedProminent)
                .tint(snapToGrid ? LumaTheme.brandBlue : Color.white.opacity(0.22))
                .frame(minHeight: 34)

                Button("添加控件") {
                    activeSheet = .addWidget
                }
                .buttonStyle(.borderedProminent)
                .tint(LumaTheme.brandBlue)
                .font(.caption.bold())
                .frame(minHeight: 34)

                Button("导入/导出") {
                    jsonDraft = store.exportCurrentProfileJSON()
                    jsonStatus = nil
                    activeSheet = .jsonTransfer
                }
                .buttonStyle(.bordered)
                .tint(.white)
                .font(.caption.bold())
                .frame(minHeight: 34)

                Button("完成") {
                    store.save()
                    selectedItemId = nil
                    editMode = false
                }
                .buttonStyle(.borderedProminent)
                .tint(LumaTheme.onlineGreen)
                .font(.caption.bold())
                .frame(minHeight: 34)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 8)
        .strataCapsuleGlass(tint: Color.black.opacity(0.35), dark: true, shadowRadius: 12)
        .environment(\.colorScheme, .dark)
        .padding(.horizontal, 10)
        .padding(.top, 12)
    }

    // MARK: - Bottom Per-Item Inspector Bar

    private func itemInspectorBar(item: VirtualControlItem, selId: String) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                TextField(
                    "标签",
                    text: Binding(
                        get: { item.label },
                        set: { value in updateItem(selId) { $0.label = value } }
                    )
                )
                .textFieldStyle(.roundedBorder)
                .frame(width: 76)

                if supportsShapePicker(item.kind) {
                    Picker(
                        "形状",
                        selection: Binding(
                            get: { item.shape },
                            set: { value in updateItem(selId) { $0.shape = value } }
                        )
                    ) {
                        ForEach(VirtualControlShape.allCases, id: \.self) { shape in
                            Text(shape.displayName).tag(shape)
                        }
                    }
                    .pickerStyle(.segmented)
                    .frame(width: 126)
                }

                HStack(spacing: 5) {
                    Text("大小 \(Int(item.size))")
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.white.opacity(0.85))
                    Slider(
                        value: Binding(
                            get: { item.size },
                            set: { value in updateItem(selId) { $0.size = value } }
                        ),
                        in: 32...180,
                        step: 2
                    )
                    .frame(width: 86)
                    .tint(LumaTheme.brandCyan)
                }

                HStack(spacing: 5) {
                    let effectiveOp = item.itemOpacity ?? store.currentProfile.opacity
                    Text("透明 \(Int(effectiveOp * 100))%")
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.white.opacity(0.85))
                    Slider(
                        value: Binding(
                            get: { item.itemOpacity ?? store.currentProfile.opacity },
                            set: { value in updateItem(selId) { $0.itemOpacity = value } }
                        ),
                        in: 0.2...1.0,
                        step: 0.05
                    )
                    .frame(width: 76)
                    .tint(LumaTheme.brandCyan)
                    if item.itemOpacity != nil {
                        Button("全局") {
                            updateItem(selId) { $0.itemOpacity = nil }
                        }
                        .font(.caption2.bold())
                        .buttonStyle(.bordered)
                        .tint(.white)
                    }
                }

                if supportsTriggerMode(item.kind) {
                    Picker(
                        "触发",
                        selection: Binding(
                            get: { item.triggerMode },
                            set: { value in updateItem(selId) { $0.triggerMode = value } }
                        )
                    ) {
                        Text("按住").tag(KeyTriggerMode.hold)
                        Text("切换").tag(KeyTriggerMode.toggle)
                        Text("连发").tag(KeyTriggerMode.turbo)
                    }
                    .pickerStyle(.segmented)
                    .frame(width: 132)

                    if item.triggerMode == .turbo {
                        HStack(spacing: 4) {
                            Text("\(Int(item.turboHz))Hz")
                                .font(.caption2.monospacedDigit())
                                .foregroundStyle(LumaTheme.brandCyan)
                            Slider(
                                value: Binding(
                                    get: { item.turboHz },
                                    set: { value in updateItem(selId) { $0.turboHz = value } }
                                ),
                                in: 2...30,
                                step: 1
                            )
                            .frame(width: 72)
                            .tint(LumaTheme.brandCyan)
                        }
                    }
                }

                if item.kind == .keyButton || item.kind == .mouseButton {
                    Toggle(
                        "拖动控视角",
                        isOn: Binding(
                            get: { item.dragToAim },
                            set: { value in updateItem(selId) { $0.dragToAim = value } }
                        )
                    )
                    .toggleStyle(.button)
                    .tint(item.dragToAim ? LumaTheme.brandBlue : .white.opacity(0.25))
                    .font(.caption.bold())
                }

                if item.kind == .wasdJoystick {
                    Toggle(
                        "外圈冲刺",
                        isOn: Binding(
                            get: { item.outerSprintShift },
                            set: { value in updateItem(selId) { $0.outerSprintShift = value } }
                        )
                    )
                    .toggleStyle(.button)
                    .tint(item.outerSprintShift ? LumaTheme.brandBlue : .white.opacity(0.25))
                    .font(.caption.bold())

                    Toggle(
                        "浮动中心",
                        isOn: Binding(
                            get: { item.floatingOrigin },
                            set: { value in updateItem(selId) { $0.floatingOrigin = value } }
                        )
                    )
                    .toggleStyle(.button)
                    .tint(item.floatingOrigin ? LumaTheme.brandBlue : .white.opacity(0.25))
                    .font(.caption.bold())
                }

                if item.kind == .keyButton || item.kind == .mobaSkillWheel {
                    Button("改键") {
                        activeSheet = .rebindPcKey(itemId: selId)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(LumaTheme.brandBlue)
                    .font(.caption.bold())
                } else if item.kind == .gamepadButton {
                    Button("改键位") {
                        activeSheet = .rebindGamepadButton(itemId: selId)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(LumaTheme.brandBlue)
                    .font(.caption.bold())
                } else if item.kind == .comboKeys {
                    Button("编辑组合") {
                        activeSheet = .comboBuilder(itemId: selId)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.purple)
                    .font(.caption.bold())
                } else if item.kind == .macroSequence {
                    Button("编辑宏") {
                        activeSheet = .macroEditor(itemId: selId)
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.orange)
                    .font(.caption.bold())
                } else if item.kind == .screenTap {
                    Text("拖动◎选点")
                        .font(.caption2.bold())
                        .foregroundStyle(LumaTheme.brandCyan)
                }

                Button {
                    StrataHaptics.light()
                    if let copyId = store.duplicateItem(id: selId, forPhoneLandscape: isPhoneLandscape) {
                        selectedItemId = copyId
                    }
                } label: {
                    Label("复制", systemImage: "doc.on.doc.fill")
                        .font(.caption.bold())
                }
                .buttonStyle(.borderedProminent)
                .tint(.indigo)

                Button(role: .destructive) {
                    store.updateItems(forPhoneLandscape: isPhoneLandscape) { $0.removeAll { $0.id == selId } }
                    selectedItemId = nil
                } label: {
                    Image(systemName: "trash.fill")
                        .font(.caption.bold())
                }
                .buttonStyle(.borderedProminent)
                .tint(LumaTheme.dangerRed)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
        .strataLiquidGlass(cornerRadius: 16, tint: Color.black.opacity(0.42), dark: true, shadowRadius: 14)
        .environment(\.colorScheme, .dark)
        .padding(.horizontal, 10)
        .padding(.bottom, 14)
    }

    private var jsonTransferSheet: some View {
        NavigationStack {
            VStack(spacing: 12) {
                Text("支持 v2 跨端标准 JSON（与 Android 端 100% 互通，同时兼容旧版 v1 配置导入）。")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                TextEditor(text: $jsonDraft)
                    .font(.system(size: 11, design: .monospaced))
                    .overlay(RoundedRectangle(cornerRadius: 10).stroke(Color.gray.opacity(0.3)))
                if let st = jsonStatus {
                    Text(st).font(.caption.bold()).foregroundStyle(LumaTheme.brandBlue)
                }
                HStack(spacing: 12) {
                    Button("复制 JSON") {
                        UIPasteboard.general.string = jsonDraft
                        jsonStatus = "已复制到剪贴板"
                    }
                    .buttonStyle(.bordered)
                    Button("从内容导入新方案") {
                        if store.importProfileJSON(jsonDraft) {
                            selectedItemId = nil
                            jsonStatus = "导入成功，已切换到新方案！"
                        } else {
                            jsonStatus = "JSON 格式无效，请检查内容"
                        }
                    }
                    .buttonStyle(.borderedProminent)
                }
            }
            .padding()
            .navigationTitle("键位配置导入 / 导出")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("完成") { activeSheet = nil }
                }
            }
        }
    }

    private func supportsShapePicker(_ kind: VirtualControlKind) -> Bool {
        switch kind {
        case .keyButton, .mouseButton, .mobaSkillWheel, .comboKeys, .macroSequence, .mouseWheel, .gamepadButton, .screenTap:
            return true
        case .wasdJoystick, .lookPad, .crosshair, .gamepadStick:
            return false
        }
    }

    private func supportsTriggerMode(_ kind: VirtualControlKind) -> Bool {
        switch kind {
        case .keyButton, .mouseButton, .gamepadButton, .screenTap:
            return true
        default:
            return false
        }
    }

    private func updateItem(_ id: String, _ update: (inout VirtualControlItem) -> Void) {
        store.updateItems(forPhoneLandscape: isPhoneLandscape) { items in
            guard let index = items.firstIndex(where: { $0.id == id }) else { return }
            update(&items[index])
        }
    }

    private func itemBinding(_ id: String) -> Binding<VirtualControlItem>? {
        guard store.currentProfile.activeItems(isCompactPhone: isPhoneLandscape).contains(where: { $0.id == id }) else {
            return nil
        }
        return Binding(
            get: {
                store.currentProfile.activeItems(isCompactPhone: isPhoneLandscape).first(where: { $0.id == id })
                    ?? VirtualControlItem.key("", scancode: 0, x: 0.5, y: 0.5)
            },
            set: { updated in
                updateItem(id) { $0 = updated }
            }
        )
    }
}

// MARK: - Full Visual PC Keyboard, Mouse & Xbox Gamepad Picker Sheet

private enum KeyPickerTab: String, CaseIterable, Identifiable {
    case pcKeyboard = "PC 全键盘"
    case mouseAndPro = "鼠标与高级组件"
    case xboxGamepad = "Xbox 手柄"
    var id: String { rawValue }
}

private enum KeyPickerMode {
    case addWidget
    case pcKeyOnly
    case gamepadOnly
}

private struct VisualKeyPickerSheet: View {
    let mode: KeyPickerMode
    let onAddWidget: (VirtualControlItem) -> Void
    let onPickPcKey: (PcKeySpecEntry) -> Void
    let onPickGamepadButton: (VirtualGamepadButton) -> Void
    let onClose: () -> Void

    @State private var activeTab: KeyPickerTab = .pcKeyboard

    var body: some View {
        NavigationStack {
            VStack(spacing: 10) {
                if case .addWidget = mode {
                    Picker("类别", selection: $activeTab) {
                        ForEach(KeyPickerTab.allCases) { tab in
                            Text(tab.rawValue).tag(tab)
                        }
                    }
                    .pickerStyle(.segmented)
                    .padding(.horizontal)
                }

                ScrollView {
                    VStack(alignment: .leading, spacing: 14) {
                        switch effectiveTab {
                        case .pcKeyboard:
                            pcKeyboardRowsSection
                        case .mouseAndPro:
                            mouseAndProSection
                        case .xboxGamepad:
                            xboxGamepadSection
                        }
                    }
                    .padding()
                }
            }
            .navigationTitle(navigationTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { onClose() }
                }
            }
        }
        .onAppear {
            if case .gamepadOnly = mode {
                activeTab = .xboxGamepad
            }
        }
    }

    private var effectiveTab: KeyPickerTab {
        switch mode {
        case .addWidget: return activeTab
        case .pcKeyOnly: return .pcKeyboard
        case .gamepadOnly: return .xboxGamepad
        }
    }

    private var navigationTitle: String {
        switch mode {
        case .addWidget: return "添加虚拟控件"
        case .pcKeyOnly: return "选择 PC 按键"
        case .gamepadOnly: return "选择 Xbox 手柄按键"
        }
    }

    private var pcKeyboardRowsSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("主键盘区（点击直接选取）")
                .font(.caption.bold())
                .foregroundStyle(.secondary)

            visualKeyRow(PcKeyCatalog.functionRow)
            visualKeyRow(PcKeyCatalog.numberRow)
            visualKeyRow(PcKeyCatalog.qwertyRow)
            visualKeyRow(PcKeyCatalog.asdfRow)
            visualKeyRow(PcKeyCatalog.zxcvRow)
            visualKeyRow(PcKeyCatalog.bottomModifierRow)

            Text("方向与编辑导航键")
                .font(.caption.bold())
                .foregroundStyle(.secondary)
                .padding(.top, 6)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 54), spacing: 6)], spacing: 6) {
                ForEach(PcKeyCatalog.navigationAndArrows) { entry in
                    keyCapButton(entry)
                }
            }

            Text("小键盘 Numpad")
                .font(.caption.bold())
                .foregroundStyle(.secondary)
                .padding(.top, 6)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 54), spacing: 6)], spacing: 6) {
                ForEach(PcKeyCatalog.numpadKeys) { entry in
                    keyCapButton(entry)
                }
            }
        }
    }

    private var mouseAndProSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("鼠标按键与滚轮")
                .font(.caption.bold())
                .foregroundStyle(.secondary)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 112), spacing: 8)], spacing: 8) {
                widgetTile("鼠标左键 (LMB)", icon: "computermouse.fill") {
                    .mouse("左键", button: 1, x: 0.5, y: 0.5, dragToAim: true)
                }
                widgetTile("鼠标右键 (RMB)", icon: "computermouse") {
                    .mouse("右键", button: 2, x: 0.5, y: 0.5)
                }
                widgetTile("鼠标中键 (MMB)", icon: "capsule.portrait.fill") {
                    .mouse("中键", button: 3, x: 0.5, y: 0.5)
                }
                widgetTile("侧键 X1 (后退)", icon: "chevron.backward.circle") {
                    .mouse("侧键X1", button: 4, x: 0.5, y: 0.5, shape: .capsule)
                }
                widgetTile("侧键 X2 (前进)", icon: "chevron.forward.circle") {
                    .mouse("侧键X2", button: 5, x: 0.5, y: 0.5, shape: .capsule)
                }
                widgetTile("滚轮向上", icon: "arrow.up.circle") {
                    .wheel("滚轮↑", delta: 120, x: 0.5, y: 0.4)
                }
                widgetTile("滚轮向下", icon: "arrow.down.circle") {
                    .wheel("滚轮↓", delta: -120, x: 0.5, y: 0.6)
                }
            }

            Text("高级交互组件")
                .font(.caption.bold())
                .foregroundStyle(.secondary)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 126), spacing: 8)], spacing: 8) {
                widgetTile("WASD 摇杆", icon: "circle.circle.fill") {
                    .joystick(x: 0.2, y: 0.65, outerSprint: true)
                }
                widgetTile("透明 3D 视角区", icon: "viewfinder") {
                    .lookPad(x: 0.65, y: 0.45)
                }
                widgetTile("MOBA 技能轮盘", icon: "scope") {
                    .skillWheel("Q", scancode: 0x10, x: 0.72, y: 0.72)
                }
                widgetTile("屏幕定点点击", icon: "target") {
                    .screenTap("定点", x: 0.5, y: 0.72, targetX: 0.5, targetY: 0.5)
                }
                widgetTile("组合热键 (Combo)", icon: "command.square.fill") {
                    .combo("切窗", scancodes: [0x38, 0x0F], x: 0.5, y: 0.5)
                }
                widgetTile("一键宏序列 (Macro)", icon: "bolt.horizontal.circle.fill") {
                    .macro(
                        "宏连招",
                        steps: [
                            MacroStep(label: "左键", scancode: 0, extended: false, mouseButton: 1, holdMs: 45, delayAfterMs: 120),
                            MacroStep(label: "右键", scancode: 0, extended: false, mouseButton: 2, holdMs: 50, delayAfterMs: 60)
                        ],
                        x: 0.55,
                        y: 0.55
                    )
                }
                widgetTile("屏幕中心准星", icon: "plus.viewfinder") {
                    .crosshair()
                }
            }
        }
    }

    private var xboxGamepadSection: some View {
        VStack(alignment: .leading, spacing: 14) {
            if case .addWidget = mode {
                Text("模拟摇杆")
                    .font(.caption.bold())
                    .foregroundStyle(.secondary)
                HStack(spacing: 10) {
                    widgetTile("左摇杆 (LS)", icon: "l.joystick.fill") {
                        .gamepadStick(side: .left, x: 0.16, y: 0.65)
                    }
                    widgetTile("右摇杆 (RS)", icon: "r.joystick.fill") {
                        .gamepadStick(side: .right, x: 0.70, y: 0.72)
                    }
                }
            }

            Text("Xbox 手柄按键（XInput 原生映射）")
                .font(.caption.bold())
                .foregroundStyle(.secondary)
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 92), spacing: 8)], spacing: 8) {
                ForEach(VirtualGamepadButton.allCases, id: \.self) { btn in
                    Button {
                        StrataHaptics.light()
                        if case .addWidget = mode {
                            let shape: VirtualControlShape = (btn == .lb || btn == .rb || btn == .lt || btn == .rt || btn == .start || btn == .back) ? .capsule : .circle
                            onAddWidget(.gamepadBtn(btn, x: 0.5, y: 0.5, size: 54, shape: shape))
                        } else {
                            onPickGamepadButton(btn)
                        }
                    } label: {
                        Text(btn.displayName)
                            .font(.caption.bold())
                            .frame(maxWidth: .infinity)
                            .frame(height: 38)
                            .background(Color.accentColor.opacity(0.16), in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }

    private func visualKeyRow(_ entries: [PcKeySpecEntry]) -> some View {
        GeometryReader { geo in
            let spacing: CGFloat = 4
            let totalW = entries.reduce(CGFloat(0)) { $0 + $1.widthWeight }
            let availW = max(1, geo.size.width - spacing * CGFloat(max(0, entries.count - 1)))
            HStack(spacing: spacing) {
                ForEach(entries) { entry in
                    keyCapButton(entry)
                        .frame(width: availW * (entry.widthWeight / max(totalW, 0.01)))
                }
            }
        }
        .frame(height: 36)
    }

    private func keyCapButton(_ entry: PcKeySpecEntry) -> some View {
        Button {
            StrataHaptics.light()
            if case .addWidget = mode {
                let shape: VirtualControlShape = entry.widthWeight >= 1.4 ? .capsule : .circle
                onAddWidget(.key(entry.label, scancode: entry.scancode, extended: entry.extended, x: 0.5, y: 0.5, shape: shape))
            } else {
                onPickPcKey(entry)
            }
        } label: {
            Text(entry.label)
                .font(.system(size: entry.label.count > 3 ? 10 : 12, weight: .semibold, design: .rounded))
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .frame(maxWidth: .infinity)
                .frame(height: 36)
                .background(Color.primary.opacity(0.09), in: RoundedRectangle(cornerRadius: 7, style: .continuous))
        }
        .buttonStyle(.plain)
    }

    private func widgetTile(_ title: String, icon: String, builder: @escaping () -> VirtualControlItem) -> some View {
        Button {
            StrataHaptics.light()
            onAddWidget(builder())
        } label: {
            HStack(spacing: 6) {
                Image(systemName: icon)
                    .font(.subheadline)
                Text(title)
                    .font(.caption.bold())
                    .lineLimit(1)
                    .minimumScaleFactor(0.8)
            }
            .frame(maxWidth: .infinity)
            .frame(height: 40)
            .padding(.horizontal, 8)
            .background(LumaTheme.brandBlue.opacity(0.16), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
            .foregroundStyle(LumaTheme.brandBlue)
        }
        .buttonStyle(.plain)
    }
}

// MARK: - Visual Combo Key Builder Sheet

private struct ComboKeyBuilderSheet: View {
    @Binding var item: VirtualControlItem
    let onDone: () -> Void

    var body: some View {
        NavigationStack {
            VStack(spacing: 12) {
                HStack {
                    Text("按键名称")
                        .font(.caption.bold())
                        .foregroundStyle(.secondary)
                    TextField("组合键标签", text: $item.label)
                        .textFieldStyle(.roundedBorder)
                }
                .padding(.horizontal)

                VStack(alignment: .leading, spacing: 6) {
                    HStack {
                        Text("当前组合键序列（点击移除）：")
                            .font(.caption.bold())
                            .foregroundStyle(.secondary)
                        Spacer()
                        if !item.comboScancodes.isEmpty {
                            Button("清空") {
                                item.comboScancodes.removeAll()
                            }
                            .font(.caption.bold())
                        }
                    }

                    if item.comboScancodes.isEmpty {
                        Text("请在下方键盘点选需要同时按下的按键（例如 Ctrl + Alt + Tab）")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .padding(.vertical, 8)
                    } else {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 6) {
                                ForEach(Array(item.comboScancodes.enumerated()), id: \.offset) { idx, sc in
                                    Button {
                                        item.comboScancodes.remove(at: idx)
                                        syncLabelIfAuto()
                                    } label: {
                                        HStack(spacing: 4) {
                                            Text(PcKeyCatalog.displayLabel(for: sc, extended: PcKeyCatalog.defaultExtended(for: sc)))
                                                .font(.caption.bold())
                                            Image(systemName: "xmark.circle.fill")
                                                .font(.caption2)
                                        }
                                        .padding(.horizontal, 10)
                                        .padding(.vertical, 6)
                                        .background(LumaTheme.brandBlue, in: Capsule())
                                        .foregroundStyle(.white)
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal)

                Divider()

                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        comboRow(PcKeyCatalog.functionRow)
                        comboRow(PcKeyCatalog.numberRow)
                        comboRow(PcKeyCatalog.qwertyRow)
                        comboRow(PcKeyCatalog.asdfRow)
                        comboRow(PcKeyCatalog.zxcvRow)
                        comboRow(PcKeyCatalog.bottomModifierRow)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 54), spacing: 6)], spacing: 6) {
                            ForEach(PcKeyCatalog.navigationAndArrows) { entry in
                                comboKeyButton(entry)
                            }
                        }
                    }
                    .padding()
                }
            }
            .navigationTitle("可视化组合键编辑")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { onDone() }
                }
            }
        }
    }

    private func comboRow(_ entries: [PcKeySpecEntry]) -> some View {
        GeometryReader { geo in
            let spacing: CGFloat = 4
            let totalW = entries.reduce(CGFloat(0)) { $0 + $1.widthWeight }
            let availW = max(1, geo.size.width - spacing * CGFloat(max(0, entries.count - 1)))
            HStack(spacing: spacing) {
                ForEach(entries) { entry in
                    comboKeyButton(entry)
                        .frame(width: availW * (entry.widthWeight / max(totalW, 0.01)))
                }
            }
        }
        .frame(height: 34)
    }

    private func comboKeyButton(_ entry: PcKeySpecEntry) -> some View {
        let selected = item.comboScancodes.contains(entry.scancode)
        return Button {
            StrataHaptics.selection()
            if let existing = item.comboScancodes.firstIndex(of: entry.scancode) {
                item.comboScancodes.remove(at: existing)
            } else if item.comboScancodes.count < 6 {
                item.comboScancodes.append(entry.scancode)
            }
            syncLabelIfAuto()
        } label: {
            Text(entry.label)
                .font(.system(size: entry.label.count > 3 ? 9.5 : 11.5, weight: .semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .frame(maxWidth: .infinity)
                .frame(height: 34)
                .background(selected ? LumaTheme.brandBlue : Color.primary.opacity(0.09), in: RoundedRectangle(cornerRadius: 6, style: .continuous))
                .foregroundStyle(selected ? .white : .primary)
        }
        .buttonStyle(.plain)
    }

    private func syncLabelIfAuto() {
        let joined = item.comboScancodes.map {
            PcKeyCatalog.displayLabel(for: $0, extended: PcKeyCatalog.defaultExtended(for: $0))
        }.joined(separator: "+")
        if !joined.isEmpty {
            item.label = joined
        }
    }
}

// MARK: - Visual Macro Step Editor Sheet

private struct MacroStepEditorSheet: View {
    @Binding var item: VirtualControlItem
    let onDone: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("宏按键名称")
                            .font(.caption.bold())
                            .foregroundStyle(.secondary)
                        TextField("例如：轻重连招 / 一键买装", text: $item.label)
                            .textFieldStyle(.roundedBorder)
                    }

                    VStack(alignment: .leading, spacing: 8) {
                        Text("执行步骤序列（按顺序触发）")
                            .font(.caption.bold())
                            .foregroundStyle(.secondary)

                        if item.macroSteps.isEmpty {
                            Text("暂无步骤，请在下方点击按键或鼠标动作添加步骤")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                                .padding()
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                        } else {
                            ForEach(Array(item.macroSteps.enumerated()), id: \.element.id) { idx, _ in
                                macroStepRow(index: idx)
                                    .padding(12)
                                    .background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                            }
                        }
                    }

                    VStack(alignment: .leading, spacing: 8) {
                        Text("添加鼠标动作")
                            .font(.caption.bold())
                            .foregroundStyle(.secondary)
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 8) {
                                addMouseStepButton("鼠标左键", button: 1)
                                addMouseStepButton("鼠标右键", button: 2)
                                addMouseStepButton("鼠标中键", button: 3)
                                addMouseStepButton("侧键 X1", button: 4)
                                addMouseStepButton("侧键 X2", button: 5)
                            }
                            .padding(.vertical, 2)
                        }
                    }

                    VStack(alignment: .leading, spacing: 8) {
                        Text("添加 PC 按键动作")
                            .font(.caption.bold())
                            .foregroundStyle(.secondary)
                        macroKeyRow(PcKeyCatalog.functionRow)
                        macroKeyRow(PcKeyCatalog.numberRow)
                        macroKeyRow(PcKeyCatalog.qwertyRow)
                        macroKeyRow(PcKeyCatalog.asdfRow)
                        macroKeyRow(PcKeyCatalog.zxcvRow)
                        macroKeyRow(PcKeyCatalog.bottomModifierRow)
                        LazyVGrid(columns: [GridItem(.adaptive(minimum: 52), spacing: 5)], spacing: 5) {
                            ForEach(PcKeyCatalog.navigationAndArrows) { entry in
                                macroKeyButton(entry)
                            }
                        }
                    }
                }
                .padding()
            }
            .navigationTitle("可视化宏步骤编辑")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { onDone() }
                }
            }
        }
    }

    private func macroStepRow(index idx: Int) -> some View {
        let step = item.macroSteps[idx]
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text("#\(idx + 1)")
                    .font(.caption.bold().monospacedDigit())
                    .padding(.horizontal, 6)
                    .padding(.vertical, 2)
                    .background(LumaTheme.brandBlue.opacity(0.16), in: Capsule())
                    .foregroundStyle(LumaTheme.brandBlue)

                Text(step.label.isEmpty ? "动作" : step.label)
                    .font(.subheadline.bold())
                Text(step.mouseButton > 0 ? "鼠标" : "键盘")
                    .font(.caption2)
                    .foregroundStyle(.secondary)

                Spacer()

                if idx > 0 {
                    Button {
                        item.macroSteps.swapAt(idx, idx - 1)
                    } label: {
                        Image(systemName: "arrow.up")
                    }
                    .buttonStyle(.bordered)
                }
                if idx + 1 < item.macroSteps.count {
                    Button {
                        item.macroSteps.swapAt(idx, idx + 1)
                    } label: {
                        Image(systemName: "arrow.down")
                    }
                    .buttonStyle(.bordered)
                }
                Button(role: .destructive) {
                    item.macroSteps.remove(at: idx)
                } label: {
                    Image(systemName: "trash")
                }
                .buttonStyle(.bordered)
            }

            HStack {
                Text("按住时长 \(step.holdMs) ms")
                    .font(.caption.monospacedDigit())
                    .frame(width: 112, alignment: .leading)
                Slider(
                    value: Binding(
                        get: { idx < item.macroSteps.count ? Double(item.macroSteps[idx].holdMs) : 45 },
                        set: { if idx < item.macroSteps.count { item.macroSteps[idx].holdMs = Int($0.rounded()) } }
                    ),
                    in: 20...500,
                    step: 5
                )
            }

            HStack {
                Text("步后间隔 \(step.delayAfterMs) ms")
                    .font(.caption.monospacedDigit())
                    .frame(width: 112, alignment: .leading)
                Slider(
                    value: Binding(
                        get: { idx < item.macroSteps.count ? Double(item.macroSteps[idx].delayAfterMs) : 60 },
                        set: { if idx < item.macroSteps.count { item.macroSteps[idx].delayAfterMs = Int($0.rounded()) } }
                    ),
                    in: 0...1000,
                    step: 10
                )
            }
        }
        .padding(.vertical, 4)
    }

    private func addMouseStepButton(_ label: String, button: UInt8) -> some View {
        Button("+ \(label)") {
            StrataHaptics.light()
            item.macroSteps.append(
                MacroStep(label: label, scancode: 0, extended: false, mouseButton: button, holdMs: 45, delayAfterMs: 80)
            )
        }
        .buttonStyle(.bordered)
        .font(.caption.bold())
    }

    private func macroKeyRow(_ entries: [PcKeySpecEntry]) -> some View {
        GeometryReader { geo in
            let spacing: CGFloat = 3
            let totalW = entries.reduce(CGFloat(0)) { $0 + $1.widthWeight }
            let availW = max(1, geo.size.width - spacing * CGFloat(max(0, entries.count - 1)))
            HStack(spacing: spacing) {
                ForEach(entries) { entry in
                    macroKeyButton(entry)
                        .frame(width: availW * (entry.widthWeight / max(totalW, 0.01)))
                }
            }
        }
        .frame(height: 32)
    }

    private func macroKeyButton(_ entry: PcKeySpecEntry) -> some View {
        Button {
            StrataHaptics.light()
            item.macroSteps.append(
                MacroStep(label: entry.label, scancode: entry.scancode, extended: entry.extended, mouseButton: 0, holdMs: 45, delayAfterMs: 80)
            )
        } label: {
            Text(entry.label)
                .font(.system(size: entry.label.count > 3 ? 9 : 11, weight: .semibold))
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .frame(maxWidth: .infinity)
                .frame(height: 32)
                .background(Color.primary.opacity(0.08), in: RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
        .buttonStyle(.plain)
    }
}
