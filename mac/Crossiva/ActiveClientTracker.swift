import Foundation

/// Tracks which inbound TCP connections are *authenticated and still open*. This is the only
/// source of `CrossivaServer.hasActiveClient`.
///
/// - A raw socket accept registers a connection but never makes it active.
/// - Only `authenticated(_:)` (after the TCP v2 header MAC, timestamp, direction and replay
///   checks passed) makes a registered, still-open connection active.
/// - `closed(_:)` (disconnect, failure, cancellation, completion) removes it.
/// - `reset()` (server stop/restart, trust revocation) cancels every tracked connection and starts
///   a new generation, so callbacks from an older connection can never revive the flag.
nonisolated final class ActiveClientTracker: @unchecked Sendable {
    /// Identifies one accepted connection within one server generation.
    struct Token: Hashable, Sendable { let id: UInt64; let generation: UInt64 }

    private let lock = NSLock()
    private var generation: UInt64 = 0
    private var nextID: UInt64 = 0
    private var open: [UInt64: () -> Void] = [:]   // registered, not yet closed → cancel handler
    private var authenticatedIDs: Set<UInt64> = []
    /// Called (outside the lock) whenever `isActive` may have changed. Read `isActive` inside it;
    /// never trust a captured value, so out-of-order delivery cannot resurrect a stale state.
    var onChange: (() -> Void)?

    var isActive: Bool { lock.lock(); defer { lock.unlock() }; return !authenticatedIDs.isEmpty }
    var activeCount: Int { lock.lock(); defer { lock.unlock() }; return authenticatedIDs.count }
    var openCount: Int { lock.lock(); defer { lock.unlock() }; return open.count }

    /// A raw socket was accepted. It is tracked (so a reset can cancel it) but is not active.
    func accepted(cancel: @escaping () -> Void = {}) -> Token {
        lock.lock(); defer { lock.unlock() }
        nextID += 1
        open[nextID] = cancel
        return Token(id: nextID, generation: generation)
    }

    /// The connection's TCP v2 header authenticated. Ignored for closed or stale connections.
    @discardableResult
    func authenticated(_ token: Token) -> Bool {
        lock.lock()
        guard token.generation == generation, open[token.id] != nil else { lock.unlock(); return false }
        let changed = authenticatedIDs.insert(token.id).inserted
        lock.unlock()
        if changed { onChange?() }
        return true
    }

    /// The connection ended for any reason. Idempotent; stale tokens are ignored.
    func closed(_ token: Token) {
        lock.lock()
        guard token.generation == generation else { lock.unlock(); return }
        open[token.id] = nil
        let changed = authenticatedIDs.remove(token.id) != nil
        lock.unlock()
        if changed { onChange?() }
    }

    /// Server stop/restart or trust revocation: cancel every tracked connection, forget them all,
    /// and start a new generation.
    func reset() {
        lock.lock()
        generation += 1
        let cancels = Array(open.values)
        let wasActive = !authenticatedIDs.isEmpty
        open.removeAll()
        authenticatedIDs.removeAll()
        lock.unlock()
        cancels.forEach { $0() }
        if wasActive { onChange?() }
    }
}
