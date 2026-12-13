import Combine
import Foundation

final class VirtualProfileStore: ObservableObject {
    @Published var profiles: [VirtualControlProfile]
    @Published var selectedIndex: Int = 0 {
        didSet { UserDefaults.standard.set(selectedIndex, forKey: selectionKey) }
    }

    private let key = "lumadesk.virtual_profiles.v2"
    private let selectionKey = "lumadesk.virtual_profiles.selection"
    private var scheduledSave: DispatchWorkItem?

    init() {
        if let data = UserDefaults.standard.data(forKey: key),
           let decoded = try? JSONDecoder().decode([VirtualControlProfile].self, from: data),
           !decoded.isEmpty {
            let names = Set(decoded.map(\.name))
            self.profiles = decoded + VirtualControlProfile.allBuiltInPresets.filter { !names.contains($0.name) }
        } else {
            self.profiles = VirtualControlProfile.allBuiltInPresets
        }
        selectedIndex = min(max(0, UserDefaults.standard.integer(forKey: selectionKey)), profiles.count - 1)
    }

    var currentProfile: VirtualControlProfile {
        get { profiles[min(selectedIndex, profiles.count - 1)] }
        set {
            guard selectedIndex < profiles.count else { return }
            profiles[selectedIndex] = newValue
            scheduleSave()
        }
    }

    var currentProfileIsBuiltIn: Bool {
        VirtualControlProfile.allBuiltInPresets.contains { $0.name == currentProfile.name }
    }

    func createProfile(copyCurrent: Bool) {
        let name = nextName(copyCurrent ? "\(currentProfile.name) 副本" : "新建方案")
        var profile = copyCurrent
            ? currentProfile
            : VirtualControlProfile(name: name, opacity: 0.72, items: [], phoneItems: [])
        profile.schemaVersion = 2
        profile.id = UUID().uuidString
        profile.name = name
        profiles.append(profile)
        selectedIndex = profiles.count - 1
        save()
    }

    func renameCurrentProfile(_ name: String) -> Bool {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !currentProfileIsBuiltIn, !trimmed.isEmpty, trimmed.count <= 64,
              !profiles.enumerated().contains(where: { $0.offset != selectedIndex && $0.element.name == trimmed })
        else { return false }
        profiles[selectedIndex].name = trimmed
        save()
        return true
    }

    func deleteCurrentProfile() {
        guard !currentProfileIsBuiltIn else { return }
        let index = selectedIndex
        if index == profiles.count - 1 { selectedIndex = max(0, index - 1) }
        profiles.remove(at: index)
        save()
    }

    private func nextName(_ base: String) -> String {
        let reserved = Set(profiles.map(\.name))
        let title = String(base.prefix(56))
        if !reserved.contains(title) { return title }
        var index = 2
        while reserved.contains("\(title) \(index)") { index += 1 }
        return "\(title) \(index)"
    }

    func updateItems(forPhoneLandscape: Bool, _ update: (inout [VirtualControlItem]) -> Void) {
        var profile = currentProfile
        if forPhoneLandscape, var phone = profile.phoneItems {
            update(&phone)
            profile.phoneItems = phone
        } else {
            update(&profile.items)
        }
        currentProfile = profile
    }

    @discardableResult
    func duplicateItem(id: String, forPhoneLandscape: Bool) -> String? {
        var newId: String?
        updateItems(forPhoneLandscape: forPhoneLandscape) { items in
            guard let source = items.first(where: { $0.id == id }) else { return }
            var copy = source
            copy.id = UUID().uuidString
            copy.x = min(0.95, source.x + 0.05)
            copy.y = min(0.92, source.y + 0.05)
            if copy.kind == .screenTap {
                copy.targetXNorm = min(0.95, source.targetXNorm + 0.04)
                copy.targetYNorm = min(0.92, source.targetYNorm + 0.04)
            }
            items.append(copy)
            newId = copy.id
        }
        return newId
    }

    private func scheduleSave() {
        guard scheduledSave == nil else { return }
        let work = DispatchWorkItem { [weak self] in self?.save() }
        scheduledSave = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.20, execute: work)
    }

    func save() {
        scheduledSave?.cancel()
        scheduledSave = nil
        if let data = try? JSONEncoder().encode(profiles) {
            UserDefaults.standard.set(data, forKey: key)
        }
    }

    func exportCurrentProfileJSON() -> String {
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let data = try? enc.encode(currentProfile),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    func importProfileJSON(_ json: String) -> Bool {
        guard let data = json.data(using: .utf8),
              var decoded = try? JSONDecoder().decode(VirtualControlProfile.self, from: data) else {
            return false
        }
        decoded.schemaVersion = 2
        decoded.id = UUID().uuidString
        decoded.name = nextName(decoded.name.isEmpty ? "导入方案" : decoded.name)
        profiles.insert(decoded, at: 0)
        selectedIndex = 0
        save()
        return true
    }

    func resetToBuiltInDefaults() {
        let builtIns = VirtualControlProfile.allBuiltInPresets
        let names = Set(builtIns.map(\.name))
        let custom = profiles.filter { !names.contains($0.name) }
        selectedIndex = 0
        profiles = builtIns + custom
        save()
    }
}
