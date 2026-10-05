import Foundation
import CryptoKit

/// Stable peer reference. Only a one-way digest of the identity is journaled.
nonisolated struct PeerRef: Equatable, Sendable {
    let peerID: String
    var journalRef: String {
        SHA256.hash(data: Data(peerID.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }
}

/// Authenticated local data-plane endpoint (the phone's per-transfer TCP v2 listener).
nonisolated struct PeerEndpoint: Equatable, Sendable { let host: String; let port: Int }

/// Something to send. Content lives only in memory for the lifetime of the transfer.
nonisolated enum OutgoingItem: Sendable {
    case text(String)
    case otp(String)
    /// Clipboard image in the existing in-band `[IMAGE_PAYLOAD]:` text-frame format (no wire change).
    case clipboardImage(String)
    /// A file streamed from disk. `identity` names the source (path), never its bytes.
    case file(url: URL, name: String, size: Int64)

    var kind: TransferContentKind {
        switch self {
        case .text: .text
        case .otp: .otp
        case .clipboardImage: .image
        case .file: .file
        }
    }

    var declaredSize: Int64 {
        switch self {
        case .text(let s), .otp(let s), .clipboardImage(let s): Int64(s.utf8.count)
        case .file(_, _, let size): size
        }
    }

    /// Bytes identifying an accidental re-trigger; hashed under a process key, never stored.
    var dedupeIdentity: Data {
        switch self {
        case .text(let s), .otp(let s): Data(s.utf8)
        case .clipboardImage(let s): Data(SHA256.hash(data: Data(s.utf8)))
        case .file(let url, let name, let size): Data("\(url.path)|\(size)|\(name)".utf8)
        }
    }
}

nonisolated enum WakeReason: String, Sendable { case transfer }

/// The only information a cloud wake may carry. There is deliberately no content field.
nonisolated struct WakeRequest: Equatable, Sendable { let peerRef: String; let reason: WakeReason }

nonisolated enum AuthOutcome: Sendable { case verified, unreachable, unverified, incompatible }

nonisolated protocol TrustPort: AnyObject {
    func phase() -> TrustPhase
    func keyAvailable() -> Bool
    func hybridMode() -> Bool
}

nonisolated protocol CapabilityPort: AnyObject { func negotiated(_ peer: PeerRef) -> NegotiatedCapabilities? }

nonisolated protocol PayloadListener: AnyObject, Sendable {
    /// Called immediately before the first authenticated payload byte is written. May throw
    /// (for example when trust was revoked) to abort before anything is sent.
    func payloadStarted() throws
    func progress(_ bytesSent: Int64)
}

/// Local link: BLE may assist endpoint discovery/control, but `send` must use authenticated TCP
/// v2 only. Implementations throw `CrossivaError` (or `CancellationError`); anything else is mapped
/// through `CrossivaErrors.from`.
nonisolated protocol PeerLinkPort: AnyObject {
    func resolveEndpoint(_ peer: PeerRef, item: OutgoingItem) async throws -> PeerEndpoint?
    /// Obtains fresh authenticated negotiation (setup_probe/setup_ack). On macOS only the phone
    /// can initiate setup, so this asks the phone over authenticated BLE control and waits.
    func authenticate(_ peer: PeerRef, endpoint: PeerEndpoint) async throws -> AuthOutcome
    func send(_ peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int,
              listener: PayloadListener) async throws
}

/// Payload-free cloud wake (control plane only).
nonisolated protocol WakePort: AnyObject { func requestWake(_ request: WakeRequest) async -> Bool }

nonisolated protocol TransferPolicyPort: AnyObject {
    func allows(_ item: OutgoingItem) -> Bool
    func preferFast() -> Bool
}

nonisolated struct SendTicket: Equatable { let transferId: String; let duplicate: Bool }

/// Runs `body`, returning nil if it does not finish within `ms` (the body is cancelled).
nonisolated func withStepTimeout<T: Sendable>(_ ms: Int64, _ body: @escaping @Sendable () async throws -> T?) async throws -> T? {
    try await withThrowingTaskGroup(of: T?.self) { group in
        group.addTask { try await body() }
        group.addTask { try await Task.sleep(nanoseconds: UInt64(ms) * 1_000_000); return nil }
        defer { group.cancelAll() }
        return try await group.next() ?? nil
    }
}

/// The single entry point for sending. Validates trust and negotiated capabilities, uses the
/// only permitted data plane (authenticated TCP v2), uses BLE/cloud wake purely for control,
/// bounds retries, classifies failures and journals every step. Events go through the journal's
/// structured `CrossivaLog` lines. It never falls back to
/// plaintext, unauthenticated TCP, BLE payloads or cloud payload transport.
nonisolated final class PeerTransportCoordinator: @unchecked Sendable {
    let journal: TransferJournal
    private let trust: TrustPort
    private let capabilities: CapabilityPort
    private let link: PeerLinkPort
    private let wake: WakePort
    private let policy: TransferPolicyPort
    private let retry: RetryPolicy
    private let now: () -> Int64
    private let sleeper: (Int64) async throws -> Void
    private let stepTimeoutMs: Int64
    private let dedupe: DedupeGuard

    private struct Job { let id: String; let item: OutgoingItem; let peer: PeerRef }
    private let lock = NSLock()
    private var queue: [Job] = []
    private var current: (id: String, task: Task<Void, Never>)?
    private var workerRunning = false
    private var dedupeKeys: [String: String] = [:]
    private var revokedIDs: Set<String> = []

    init(journal: TransferJournal, trust: TrustPort, capabilities: CapabilityPort, link: PeerLinkPort,
         wake: WakePort, policy: TransferPolicyPort, retry: RetryPolicy = RetryPolicy(),
         now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
         sleeper: @escaping (Int64) async throws -> Void = { try await Task.sleep(nanoseconds: UInt64($0) * 1_000_000) },
         stepTimeoutMs: Int64 = 20_000) {
        self.journal = journal; self.trust = trust; self.capabilities = capabilities; self.link = link
        self.wake = wake; self.policy = policy; self.retry = retry; self.now = now; self.sleeper = sleeper
        self.stepTimeoutMs = stepTimeoutMs
        self.dedupe = DedupeGuard(windowMs: retry.dedupeWindowMs, now: now)
    }

    /// Queues `item` for `peer`. Accidental re-triggers inside the dedupe window return the
    /// existing transfer. Transfers run one at a time (negotiated maxConcurrentTransfers is 1).
    @discardableResult
    func send(_ item: OutgoingItem, to peer: PeerRef) -> SendTicket {
        let key = dedupe.key(kind: item.kind, identity: item.dedupeIdentity)
        lock.lock()
        if let existing = dedupe.existing(key) {
            lock.unlock()
            journal.event(.transferDuplicateSuppressed, ("id", .id(existing)), ("code", .of(CrossivaError.duplicateSuppressed)),
                          ("kind", .of(item.kind)))
            return SendTicket(transferId: existing, duplicate: true)
        }
        let record = journal.createOutbound(peerRef: peer.journalRef, kind: item.kind, declaredSize: item.declaredSize)
        dedupe.bind(key, id: record.transferId)
        dedupeKeys[record.transferId] = key
        queue.append(Job(id: record.transferId, item: item, peer: peer))
        let startWorker = !workerRunning
        workerRunning = true
        lock.unlock()
        if startWorker { Task.detached { [self] in await self.drain() } }
        return SendTicket(transferId: record.transferId, duplicate: false)
    }

    /// Cancels a transfer in any non-terminal state; terminal transfers are unaffected.
    func cancel(_ id: String) {
        lock.lock()
        if let current, current.id == id {
            let task = current.task
            lock.unlock()
            task.cancel()
            return
        }
        let wasQueued = queue.contains { $0.id == id }
        queue.removeAll { $0.id == id }
        lock.unlock()
        if wasQueued || journal.get(id)?.state.isTerminal == false {
            journal.transition(id, to: .cancelled, reason: "user_cancel")
            releaseDedupe(id)
        }
    }

    /// Trust wins over transfers: losing trust fails every active transfer deterministically.
    func onTrustChanged(_ phase: TrustPhase) {
        guard !phase.isTrusted else { return }
        let code: CrossivaError = phase == .revoked ? .peerRevoked : .peerUntrusted
        dedupe.clear()
        lock.lock()
        let queued = queue.map(\.id)
        queue.removeAll()
        let running = current
        for record in journal.active() { revokedIDs.insert(record.transferId) }
        lock.unlock()
        for record in journal.active() {
            journal.transition(record.transferId, to: .failed, reason: "trust_\(phase.rawValue)", failure: code)
        }
        _ = queued
        running?.task.cancel()
    }

    func isActive(_ id: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return current?.id == id || queue.contains { $0.id == id }
    }

    /// Suspends until `id` is terminal.
    func awaitTerminal(_ id: String) async -> TransferRecord? {
        while true {
            if let record = journal.get(id), record.state.isTerminal { return record }
            if journal.get(id) == nil { return nil }
            try? await Task.sleep(nanoseconds: 2_000_000)
        }
    }

    // MARK: - Worker

    private func drain() async {
        while let task = startNextJob() {
            await task.value
            clearCurrent()
        }
    }

    /// Dequeues the next job and starts it, or marks the worker idle when the queue is empty.
    private func startNextJob() -> Task<Void, Never>? {
        lock.lock(); defer { lock.unlock() }
        guard !queue.isEmpty else { workerRunning = false; current = nil; return nil }
        let job = queue.removeFirst()
        let task = Task.detached { [self] in await self.run(job) }
        current = (job.id, task)
        return task
    }

    private func clearCurrent() { lock.lock(); current = nil; lock.unlock() }

    private func run(_ job: Job) async {
        do {
            try await execute(job)
        } catch {
            // Anything surfacing after cancellation (closed connection, aborted stream) is a
            // cancellation, never a transfer failure.
            if error is CancellationError || Task.isCancelled {
                if journal.get(job.id)?.state.isTerminal == false { journal.transition(job.id, to: .cancelled, reason: "cancelled") }
                releaseDedupe(job.id)
            } else {
                // Ports should throw CrossivaError; anything else is still mapped, never surfaced raw.
                let failure = CrossivaErrors.from(error)
                fail(job.id, failure, reason: CrossivaErrors.detail(error))
            }
        }
    }

    private func fail(_ id: String, _ failure: CrossivaError, reason: String) {
        if journal.get(id)?.state.isTerminal == false { journal.transition(id, to: .failed, reason: reason, failure: failure) }
        releaseDedupe(id)
    }

    /// A failed or cancelled send may be retried by the user immediately as a new transfer.
    private func releaseDedupe(_ id: String) {
        lock.lock(); let key = dedupeKeys.removeValue(forKey: id); lock.unlock()
        if let key { dedupe.release(key, id: id) }
    }

    private func step(_ id: String, _ to: TransferState, _ reason: String, transport: DataTransport? = nil) throws {
        lock.lock(); let revoked = revokedIDs.contains(id); lock.unlock()
        if revoked || Task.isCancelled { throw CancellationError() }
        guard journal.transition(id, to: to, reason: reason, transport: transport) != nil else { throw CrossivaError.unknown }
    }

    private func ensureTrusted() throws {
        let phase = trust.phase()
        if phase == .revoked { throw CrossivaError.peerRevoked }
        if !phase.isTrusted { throw CrossivaError.peerUntrusted }
    }

    private final class Listener: PayloadListener, @unchecked Sendable {
        let started: () throws -> Void; let bytes: (Int64) -> Void
        init(started: @escaping () throws -> Void, bytes: @escaping (Int64) -> Void) { self.started = started; self.bytes = bytes }
        func payloadStarted() throws { try started() }
        func progress(_ bytesSent: Int64) { bytes(bytesSent) }
    }

    private func execute(_ job: Job) async throws {
        let id = job.id, item = job.item, peer = job.peer
        try step(id, .validating, "start")
        if let failure = TransferGates.preflight(phase: trust.phase(), keyAvailable: trust.keyAvailable(),
                                                 policyAllowed: policy.allows(item)) { throw failure }
        // Fail fast on known-unsupported items before waking or contacting the peer.
        if let known = capabilities.negotiated(peer),
           let failure = TransferGates.capabilityGate(known, kind: item.kind, size: item.declaredSize) { throw failure }

        var attempt = 1
        var woke = false
        while true {
            try ensureTrusted()
            try step(id, .connecting, attempt == 1 ? "resolve_endpoint" : "retry_\(attempt)")
            do {
                let (endpoint, didWake) = try await resolve(id, item: item, peer: peer, wokeAlready: woke)
                woke = didWake
                try ensureTrusted()

                var negotiated = capabilities.negotiated(peer)
                if negotiated == nil {
                    try step(id, .authenticating, "authenticated_setup")
                    let link = self.link
                    guard let outcome = try await withStepTimeout(stepTimeoutMs, { try await link.authenticate(peer, endpoint: endpoint) })
                    else { throw CrossivaError.connectionTimeout }
                    if let failure = CrossivaErrors.setup(outcome) { throw failure }
                    guard let fresh = capabilities.negotiated(peer) else { throw CrossivaError.notNegotiated }
                    negotiated = fresh
                }

                try step(id, .negotiating, "capability_gate")
                try ensureTrusted()
                if let failure = TransferGates.capabilityGate(negotiated, kind: item.kind, size: item.declaredSize) { throw failure }
                let chunk = ChunkPolicy.select(kind: item.kind, size: item.declaredSize,
                                               negotiatedMaxChunk: negotiated!.maxChunkSize, preferFast: policy.preferFast())

                try step(id, .sending, "payload", transport: .tcpV2)
                journal.event(.transportSelected, ("id", .id(id)), ("data", .of(DataTransport.tcpV2)), ("chunk", .of(chunk)),
                              ("woke", .of(woke)), ("kind", .of(item.kind)))
                let listener = Listener(started: { [self] in
                    try ensureTrusted()
                    journal.markPayloadStarted(id)
                }, bytes: { [journal] in journal.recordProgress(id, bytes: $0) })
                try await link.send(peer, endpoint: endpoint, item: item, chunkSize: chunk, listener: listener)
                try step(id, .verifying, "payload_flushed")
                // Without negotiated receipts the receiver alone verifies integrity (GCM per chunk).
                try step(id, .completed, "transmitted")
                return
            } catch is CancellationError {
                throw CancellationError()
            } catch let raw {
                // Ports should throw CrossivaError; any other platform error is mapped here so retry
                // policy and UI only ever see domain codes.
                if Task.isCancelled { throw CancellationError() }
                let error = CrossivaErrors.from(raw)
                let started = journal.get(id)?.payloadStarted == true
                // Once payload bytes left, a transient fault is an interruption: never auto-resent.
                let failure: CrossivaError = started && error.retryable ? .interrupted : error
                if failure == .cancelled { throw CancellationError() }
                guard retry.shouldRetry(failure, attemptsMade: attempt, payloadStarted: started) else { throw failure }
                journal.recordRetry(id, failure: failure)
                try await sleeper(retry.backoffMs(attempt))
                attempt += 1
            }
        }
    }

    /// Resolves a local endpoint, requesting at most one payload-free wake per attempt.
    private func resolve(_ id: String, item: OutgoingItem, peer: PeerRef, wokeAlready: Bool) async throws -> (PeerEndpoint, Bool) {
        let link = self.link
        if let direct = try await withStepTimeout(stepTimeoutMs, { try await link.resolveEndpoint(peer, item: item) }) {
            return (direct, wokeAlready)
        }
        guard !wokeAlready, TransferGates.wakePermitted(phase: trust.phase(), hybrid: trust.hybridMode(),
                                                        caps: capabilities.negotiated(peer)) else {
            throw CrossivaError.peerUnreachable
        }
        try step(id, .wakingPeer, "cloud_wake")
        let requested = await wake.requestWake(WakeRequest(peerRef: peer.journalRef, reason: .transfer))
        journal.event(.wakeRequested, ("id", .id(id)), ("reason", .of(WakeReason.transfer)), ("accepted", .of(requested)))
        try Task.checkCancellation()
        guard requested else { throw CrossivaError.wakeFailed }

        let deadline = now() + retry.wakeWaitMs
        while now() < deadline {
            try ensureTrusted()
            if let endpoint = try await withStepTimeout(stepTimeoutMs, { try await link.resolveEndpoint(peer, item: item) }) {
                try step(id, .connecting, "woken")
                return (endpoint, true)
            }
            try await sleeper(retry.endpointPollMs)
        }
        throw CrossivaError.peerUnreachable
    }
}

/// Builds the payload-free `wakeRequests/{requestId}` control document (firestore.rules and the
/// `notifyPeerWake` Function enforce the same shape): pairing, caller, the other member of the
/// same active pairing, logical region, one-time nonce and protocol version. The writer adds the
/// server timestamp. No parameter exists through which content, names, URIs, IPs or keys can enter.
nonisolated enum WakeRequestPolicy {
    static let version = 1
    static let reason = "transfer"
    static let fields: Set<String> = ["requestId", "pairingId", "sourceUid", "targetUid", "region", "reason", "version", "timestamp"]

    /// A fresh 128-bit request nonce (32 lowercase hex characters); also the document ID.
    static func newRequestID() -> String {
        var bytes = [UInt8](repeating: 0, count: 16)
        for i in bytes.indices { bytes[i] = UInt8.random(in: 0...255) }
        return bytes.map { String(format: "%02x", $0) }.joined()
    }

    /// The other member of an active two-member pairing containing `sourceUid`, else nil (no wake).
    static func target(pairing: [String: Any]?, pairingID: String, sourceUid: String) -> String? {
        guard let pairing, pairing["pairingId"] as? String == pairingID, pairing["status"] as? String == "active",
              let members = pairing["members"] as? [String], members.count == 2, Set(members).count == 2,
              members.contains(sourceUid) else { return nil }
        return members.first { $0 != sourceUid }
    }

    /// Document fields without the server timestamp, or nil if anything is invalid (no wake).
    static func fields(requestID: String, pairingID: String, sourceUid: String, pairing: [String: Any]?,
                       region: String) -> [String: Any]? {
        guard requestID.count == 32, requestID.allSatisfy({ "0123456789abcdef".contains($0) }),
              ["CA", "US", "IN"].contains(region),
              (1...128).contains(pairingID.count), (1...128).contains(sourceUid.count),
              let target = target(pairing: pairing, pairingID: pairingID, sourceUid: sourceUid) else { return nil }
        return ["requestId": requestID, "pairingId": pairingID, "sourceUid": sourceUid, "targetUid": target,
                "region": region, "reason": reason, "version": version]
    }
}
