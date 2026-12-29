import Foundation

/// One lease per Metal view. A replacement view may use the same session and
/// connection generation, so a late drawable completion also needs this check.
final class VideoSurfaceLease: @unchecked Sendable {
    private let lock = NSLock()
    private var current = true

    var isCurrent: Bool {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    /// Only the first caller owns the release of input and shared callbacks.
    func invalidate() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard current else { return false }
        current = false
        return true
    }
}
