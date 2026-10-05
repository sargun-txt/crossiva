import Foundation
import CryptoKit

// Failure codes are `CrossivaError` (CrossivaError.swift, `protocol/crossiva-errors-v1.json`).
// Authoritative transfer lifecycle shared with Android (`protocol/transfer-lifecycle-v1.json`).
// Outbound transfers start `queued`; inbound records exist only after an authenticated TCP v2
// header and start `receiving`. Terminal states never change again: repeating the same terminal
// state is an idempotent no-op, anything else is rejected.

nonisolated enum TransferState: String, Codable, CaseIterable {
    case queued, validating, wakingPeer, connecting, authenticating, negotiating
    case sending, receiving, verifying, committing, completed, failed, cancelled

    var isTerminal: Bool { self == .completed || self == .failed || self == .cancelled }
}

nonisolated enum TransferDirection: String, Codable { case outbound, inbound }

/// User-visible content category. Large files are files whose size needs `largeFile`.
nonisolated enum TransferContentKind: String, Codable, CaseIterable { case text, otp, image, file }

/// Data-plane transport actually used. Only authenticated TCP v2 may carry payloads.
nonisolated enum DataTransport: String, Codable, CaseIterable { case none, tcpV2 }

nonisolated struct TransitionResult: Equatable {
    let from: TransferState
    let to: TransferState
    let legal: Bool
    var changed: Bool { legal && from != to }
}

nonisolated enum TransferLifecycle {
    static let edges: [TransferState: Set<TransferState>] = [
        .queued: [.validating, .failed, .cancelled],
        .validating: [.connecting, .failed, .cancelled],
        .wakingPeer: [.connecting, .failed, .cancelled],
        .connecting: [.wakingPeer, .authenticating, .negotiating, .failed, .cancelled],
        .authenticating: [.negotiating, .connecting, .failed, .cancelled],
        .negotiating: [.sending, .failed, .cancelled],
        .sending: [.verifying, .connecting, .failed, .cancelled],
        .receiving: [.verifying, .failed, .cancelled],
        .verifying: [.committing, .completed, .failed, .cancelled],
        // A commit is an atomic rename: it lands or fails, it cannot be half-cancelled.
        .committing: [.completed, .failed],
        .completed: [], .failed: [], .cancelled: []
    ]

    /// Edges that represent a bounded retry before any payload byte has been written.
    static let retryEdges: Set<[TransferState]> = [[.authenticating, .connecting], [.sending, .connecting]]

    static func isLegal(_ from: TransferState, _ to: TransferState) -> Bool { edges[from]?.contains(to) == true }

    static func transition(_ from: TransferState, _ to: TransferState) -> TransitionResult {
        from == to ? TransitionResult(from: from, to: to, legal: true) : TransitionResult(from: from, to: to, legal: isLegal(from, to))
    }
}

/// Metadata-only journal record. Never contains content, OTPs, keys, MACs or secrets.
nonisolated struct TransferRecord: Codable, Equatable {
    let transferId: String
    let peerRef: String
    let direction: TransferDirection
    let contentKind: TransferContentKind
    let declaredSize: Int64
    var transport: DataTransport
    var state: TransferState
    let createdAt: Int64
    var updatedAt: Int64
    var startedAt: Int64?
    var completedAt: Int64?
    var retryCount: Int = 0
    var failureCode: CrossivaError?
    var integrityVerified: Bool = false
    var resumeSupported: Bool = false
    var payloadStarted: Bool = false
    var bytesTransferred: Int64 = 0
}

// MARK: - Gates and policy

nonisolated enum TransferGates {
    /// Byte size above which a file additionally needs the negotiated `largeFile` capability.
    static let inMemoryTotalLimit: Int64 = 128 * 1024 * 1024

    static func preflight(phase: TrustPhase, keyAvailable: Bool, policyAllowed: Bool) -> CrossivaError? {
        if phase == .revoked { return .peerRevoked }
        if !phase.isTrusted { return .peerUntrusted }
        if !keyAvailable { return .keyUnavailable }
        if !policyAllowed { return .policyBlocked }
        return nil
    }

    /// OTP travels as an authenticated text frame, so it needs both `otp` and `text`.
    static func requiredCapabilities(_ kind: TransferContentKind, size: Int64) -> Set<String> {
        switch kind {
        case .text: ["text"]
        case .otp: ["otp", "text"]
        case .image: ["image"]
        case .file: size > inMemoryTotalLimit ? ["largeFile"] : ["file"]
        }
    }

    static func capabilityGate(_ caps: NegotiatedCapabilities?, kind: TransferContentKind, size: Int64) -> CrossivaError? {
        guard let caps else { return .notNegotiated }
        guard caps.transports.contains("tcpV2") else { return .protocolIncompatible }
        guard requiredCapabilities(kind, size: size).allSatisfy(caps.supports) else { return .capabilityUnsupported }
        let limit = kind == .file ? caps.maxFileSize : caps.maxFrameSize
        guard size >= 0, size <= limit else { return .payloadTooLarge }
        return nil
    }

    static func evaluate(phase: TrustPhase, caps: NegotiatedCapabilities?, kind: TransferContentKind, size: Int64,
                         keyAvailable: Bool, policyAllowed: Bool) -> CrossivaError? {
        preflight(phase: phase, keyAvailable: keyAvailable, policyAllowed: policyAllowed)
            ?? capabilityGate(caps, kind: kind, size: size)
    }

    /// Cloud wake only for a `backgroundReady` peer in hybrid mode; a wake never carries content.
    static func wakePermitted(phase: TrustPhase, hybrid: Bool, caps: NegotiatedCapabilities?) -> Bool {
        phase == .backgroundReady && hybrid && (caps == nil || (caps!.supports("cloudWake") && caps!.supports("backgroundWake")))
    }
}

/// Automatic chunk selection; every chunk size uses the same authenticated encrypted frame.
nonisolated enum ChunkPolicy {
    static let standard = 1_048_576
    static let fast = 4 * 1_048_576
    static let largeTransferThreshold: Int64 = 50 * 1024 * 1024

    static func select(kind: TransferContentKind, size: Int64, negotiatedMaxChunk: Int, preferFast: Bool) -> Int {
        let fastEligible = kind == .file && (preferFast || size >= largeTransferThreshold)
        return fastEligible && negotiatedMaxChunk >= fast ? fast : min(standard, negotiatedMaxChunk)
    }
}

/// Bounded exponential backoff; deterministic (no jitter) so simulations are reproducible.
nonisolated struct RetryPolicy {
    var maxAttempts = 3
    var baseBackoffMs: Int64 = 500
    var multiplier: Int64 = 2
    var maxBackoffMs: Int64 = 4_000
    var wakeWaitMs: Int64 = 15_000
    var endpointPollMs: Int64 = 750
    var dedupeWindowMs: Int64 = 1_500

    func backoffMs(_ attempt: Int) -> Int64 {
        var delay = baseBackoffMs
        if attempt > 1 { for _ in 1..<attempt { delay = min(delay * multiplier, maxBackoffMs) } }
        return min(delay, maxBackoffMs)
    }

    /// Automatic retry only before payload bytes were written and within budget.
    func shouldRetry(_ failure: CrossivaError, attemptsMade: Int, payloadStarted: Bool) -> Bool {
        failure.retryable && !payloadStarted && attemptsMade < maxAttempts
    }
}

/// In-memory duplicate suppression under a per-process random key; never persisted.
nonisolated final class DedupeGuard: @unchecked Sendable {
    private let windowMs: Int64
    private let now: () -> Int64
    private let key = SymmetricKey(size: .bits256)
    private var recent: [String: (id: String, at: Int64)] = [:]
    private let lock = NSLock()

    init(windowMs: Int64, now: @escaping () -> Int64) { self.windowMs = windowMs; self.now = now }

    func key(kind: TransferContentKind, identity: Data) -> String {
        var data = Data(kind.rawValue.utf8); data.append(0); data.append(identity)
        return HMAC<SHA256>.authenticationCode(for: data, using: key).map { String(format: "%02x", $0) }.joined()
    }

    func existing(_ key: String) -> String? {
        lock.lock(); defer { lock.unlock() }
        let t = now()
        recent = recent.filter { t - $0.value.at <= windowMs }
        return recent[key]?.id
    }

    func bind(_ key: String, id: String) { lock.lock(); recent[key] = (id, now()); lock.unlock() }

    func release(_ key: String, id: String) {
        lock.lock(); if recent[key]?.id == id { recent[key] = nil }; lock.unlock()
    }

    func clear() { lock.lock(); recent.removeAll(); lock.unlock() }
}

// MARK: - Journal

/// Durable storage for metadata-only journal snapshots.
nonisolated protocol TransferJournalStore: AnyObject {
    func load() -> Data?
    func save(_ data: Data)
}

nonisolated final class InMemoryJournalStore: TransferJournalStore, @unchecked Sendable {
    var saved: Data?
    init(_ initial: Data? = nil) { saved = initial }
    func load() -> Data? { saved }
    func save(_ data: Data) { saved = data }
}

nonisolated final class UserDefaultsJournalStore: TransferJournalStore, @unchecked Sendable {
    private let key = "crossiva_transfer_journal_v1"
    func load() -> Data? { UserDefaults.standard.data(forKey: key) }
    func save(_ data: Data) { UserDefaults.standard.set(data, forKey: key) }
}

/// Authoritative local transfer journal. Every state change goes through `transition`, which
/// enforces `TransferLifecycle`; terminal states are idempotent and can never be left.
nonisolated final class TransferJournal: @unchecked Sendable {
    static let schemaVersion = 1
    private struct Snapshot: Codable { let version: Int; let records: [TransferRecord] }

    private let store: TransferJournalStore
    private let now: () -> Int64
    private let log: (String) -> Void
    private let maxRecords: Int
    private let newId: () -> String
    private let lock = NSRecursiveLock()
    private var order: [String] = []
    private var records: [String: TransferRecord] = [:]
    /// Called after every change, outside any persistence; never receives content.
    var onChange: (([TransferRecord]) -> Void)?

    init(store: TransferJournalStore, now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
         log: @escaping (String) -> Void = { _ in }, maxRecords: Int = 200,
         newId: @escaping () -> String = { UUID().uuidString.lowercased() }) {
        self.store = store; self.now = now; self.log = log; self.maxRecords = maxRecords; self.newId = newId
        if let data = store.load(), let snapshot = try? JSONDecoder().decode(Snapshot.self, from: data),
           snapshot.version == Self.schemaVersion {
            for record in snapshot.records { records[record.transferId] = record; order.append(record.transferId) }
        }
    }

    static func shortId(_ id: String) -> String { String(id.prefix(8)) }

    /// Structured, safe event line (see `CrossivaLog`); only `SafeValue`s can be attached.
    func event(_ name: CrossivaEvent, _ fields: (String, SafeValue)...) { log(CrossivaLog.line(name, fields)) }

    func get(_ id: String) -> TransferRecord? { lock.lock(); defer { lock.unlock() }; return records[id] }
    func all() -> [TransferRecord] { lock.lock(); defer { lock.unlock() }; return order.compactMap { records[$0] } }
    func active() -> [TransferRecord] { all().filter { !$0.state.isTerminal } }

    func createOutbound(peerRef: String, kind: TransferContentKind, declaredSize: Int64) -> TransferRecord {
        create(peerRef: peerRef, direction: .outbound, kind: kind, size: declaredSize, state: .queued, transport: .none)
    }

    /// Inbound records exist only after an authenticated TCP v2 header was verified.
    func createInbound(peerRef: String, kind: TransferContentKind, declaredSize: Int64) -> TransferRecord {
        create(peerRef: peerRef, direction: .inbound, kind: kind, size: declaredSize, state: .receiving, transport: .tcpV2)
    }

    private func create(peerRef: String, direction: TransferDirection, kind: TransferContentKind, size: Int64,
                        state: TransferState, transport: DataTransport) -> TransferRecord {
        lock.lock()
        let t = now()
        let record = TransferRecord(transferId: newId(), peerRef: peerRef, direction: direction, contentKind: kind,
                                    declaredSize: size, transport: transport, state: state, createdAt: t, updatedAt: t,
                                    startedAt: direction == .inbound ? t : nil)
        records[record.transferId] = record; order.append(record.transferId)
        event(.transferState, ("id", .id(record.transferId)), ("old", .reason("none")), ("new", .of(state)),
              ("reason", .reason("created")), ("direction", .of(direction)), ("kind", .of(kind)))
        prune()
        persist()
        lock.unlock()
        notify()
        return record
    }

    /// Applies a lifecycle transition; returns the stored record, or nil if unknown/illegal.
    @discardableResult
    func transition(_ id: String, to: TransferState, reason: String, failure: CrossivaError? = nil,
                    integrityVerified: Bool? = nil, transport: DataTransport? = nil) -> TransferRecord? {
        lock.lock()
        guard var record = records[id] else { lock.unlock(); return nil }
        let result = TransferLifecycle.transition(record.state, to)
        guard result.legal else {
            event(.transferStateRejected, ("id", .id(id)), ("old", .of(record.state)), ("new", .of(to)), ("reason", .reason(reason)))
            lock.unlock(); return nil
        }
        guard result.changed else { lock.unlock(); return record }
        let t = now()
        let old = record.state
        record.state = to
        record.updatedAt = t
        if record.startedAt == nil, to == .sending || to == .receiving { record.startedAt = t }
        if to.isTerminal { record.completedAt = t }
        if to == .failed { record.failureCode = failure ?? .unknown }
        if to == .cancelled { record.failureCode = .cancelled }
        if let integrityVerified { record.integrityVerified = integrityVerified }
        if let transport { record.transport = transport }
        records[id] = record
        event(.transferState, ("id", .id(id)), ("old", .of(old)), ("new", .of(to)), ("reason", .reason(reason)))
        if to == .failed, let code = record.failureCode {
            event(.transferFailed, ("id", .id(id)), ("code", .of(code)), ("retryable", .of(code.retryable)),
                  ("severity", .of(code.severity)), ("direction", .of(record.direction)), ("kind", .of(record.contentKind)))
        }
        if to == .completed {
            event(.transferCompleted, ("id", .id(id)), ("direction", .of(record.direction)), ("kind", .of(record.contentKind)),
                  ("bytes", .of(record.declaredSize)), ("verified", .of(record.integrityVerified)), ("retries", .of(record.retryCount)))
        }
        persist()
        lock.unlock()
        notify()
        return record
    }

    @discardableResult
    func recordRetry(_ id: String, failure: CrossivaError) -> TransferRecord? {
        mutate(id) { r in
            self.event(.transferRetry, ("id", .id(id)), ("attempt", .of(r.retryCount + 1)), ("code", .of(failure)))
            r.retryCount += 1
        }
    }

    @discardableResult
    func markPayloadStarted(_ id: String) -> TransferRecord? { mutate(id) { $0.payloadStarted = true } }

    /// Progress is kept in memory; only state changes are persisted.
    @discardableResult
    func recordProgress(_ id: String, bytes: Int64) -> TransferRecord? {
        mutate(id, persistChange: false) { $0.bytesTransferred = max($0.bytesTransferred, bytes) }
    }

    private func mutate(_ id: String, persistChange: Bool = true, _ block: (inout TransferRecord) -> Void) -> TransferRecord? {
        lock.lock()
        guard var record = records[id] else { lock.unlock(); return nil }
        guard !record.state.isTerminal else { lock.unlock(); return record }
        block(&record)
        record.updatedAt = now()
        records[id] = record
        if persistChange { persist() }
        lock.unlock()
        notify()
        return record
    }

    /// At process start: nothing survives in flight. Without negotiated resumable transfer
    /// (never assumed) every non-terminal record becomes `failed(interrupted)`.
    @discardableResult
    func reconcileAfterRestart() -> [TransferRecord] {
        lock.lock()
        var changed: [TransferRecord] = []
        for id in order {
            guard var record = records[id], !record.state.isTerminal else { continue }
            let old = record.state
            let t = now()
            record.state = .failed; record.failureCode = .interrupted; record.updatedAt = t; record.completedAt = t
            records[id] = record
            changed.append(record)
            event(.transferState, ("id", .id(id)), ("old", .of(old)), ("new", .of(TransferState.failed)),
                  ("reason", .reason("restart_reconciliation")))
            event(.transferFailed, ("id", .id(id)), ("code", .of(CrossivaError.interrupted)), ("retryable", .of(false)),
                  ("severity", .of(CrossivaError.interrupted.severity)), ("direction", .of(record.direction)),
                  ("kind", .of(record.contentKind)))
        }
        if !changed.isEmpty { persist() }
        lock.unlock()
        if !changed.isEmpty { notify() }
        return changed
    }

    func encodedSnapshot() -> Data? {
        lock.lock(); defer { lock.unlock() }
        return try? JSONEncoder().encode(Snapshot(version: Self.schemaVersion, records: order.compactMap { records[$0] }))
    }

    private func prune() {
        guard order.count > maxRecords else { return }
        let removable = order.compactMap { records[$0] }.filter { $0.state.isTerminal }.sorted { $0.updatedAt < $1.updatedAt }
        for record in removable where order.count > maxRecords {
            records[record.transferId] = nil
            order.removeAll { $0 == record.transferId }
        }
    }

    private func persist() {
        if let data = try? JSONEncoder().encode(Snapshot(version: Self.schemaVersion, records: order.compactMap { records[$0] })) {
            store.save(data)
        }
    }

    private func notify() { onChange?(all()) }
}

/// Receive-side journal helper: records exist only after the header MAC/timestamp/direction/
/// replay checks, and complete only after all chunks authenticated and the destination commit.
nonisolated final class InboundTransfers: @unchecked Sendable {
    let journal: TransferJournal
    init(journal: TransferJournal) { self.journal = journal }

    func begin(peerRef: String, kind: TransferContentKind, declaredSize: Int64) -> String {
        journal.createInbound(peerRef: peerRef, kind: kind, declaredSize: declaredSize).transferId
    }
    func progress(_ id: String, bytes: Int64) { journal.recordProgress(id, bytes: bytes) }

    @discardableResult
    func verified(_ id: String, received: Int64, declared: Int64) -> Bool {
        guard received == declared else { failed(id, .interrupted, reason: "short_read"); return false }
        return journal.transition(id, to: .verifying, reason: "chunks_authenticated") != nil
    }
    @discardableResult
    func committing(_ id: String) -> Bool { journal.transition(id, to: .committing, reason: "atomic_commit") != nil }
    @discardableResult
    func completed(_ id: String) -> Bool { journal.transition(id, to: .completed, reason: "delivered", integrityVerified: true) != nil }
    func failed(_ id: String, _ failure: CrossivaError, reason: String? = nil) {
        if journal.get(id)?.state.isTerminal == false { journal.transition(id, to: .failed, reason: reason ?? failure.rawValue, failure: failure) }
    }
    func cancelled(_ id: String) {
        if journal.get(id)?.state.isTerminal == false { journal.transition(id, to: .cancelled, reason: "receiver_cancel") }
    }

    static func kind(forType type: UInt8, isOtp: Bool = false) -> TransferContentKind {
        switch type {
        case TransferTypeCode.image: .image
        case TransferTypeCode.file: .file
        default: isOtp ? .otp : .text
        }
    }

    /// Receiver-side TCP v2 codec failures (shared fixture `mappings.frame`).
    static func failure(for error: TcpFrameError) -> CrossivaError { CrossivaErrors.frame(error) }
}
