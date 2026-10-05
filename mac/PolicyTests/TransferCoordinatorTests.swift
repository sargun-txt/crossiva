import Foundation

// Transfer lifecycle, journal, gates and coordinator tests. Asserted against the shared
// cross-platform fixture protocol/transfer-lifecycle-v1.json (also used by the Kotlin tests).

nonisolated final class Box<T>: @unchecked Sendable { var value: T; init(_ v: T) { value = v } }

/// Runs async work off the main actor and waits (bounded) for it.
func runAsync<T>(timeout: Double = 15, _ body: @escaping @Sendable () async -> T) -> T? {
    let semaphore = DispatchSemaphore(value: 0)
    let box = Box<T?>(nil)
    Task.detached { box.value = await body(); semaphore.signal() }
    return semaphore.wait(timeout: .now() + timeout) == .timedOut ? nil : box.value
}

private func transferFixture() -> [String: Any] {
    let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().appendingPathComponent("protocol/transfer-lifecycle-v1.json")
    return try! JSONSerialization.jsonObject(with: Data(contentsOf: path)) as! [String: Any]
}

private func fixtureCaps(_ fx: [String: Any], _ name: Any?) -> NegotiatedCapabilities? {
    guard let name = name as? String else { return nil }
    let sets = fx["capabilitySets"] as! [String: Any]
    let raw = sets[name]!
    let o = (raw as? String).map { fx[$0] as! [String: Any] } ?? raw as! [String: Any]
    func set(_ k: String) -> Set<String> { Set(o[k] as! [String]) }
    return NegotiatedCapabilities(transports: set("transports"), contentTypes: set("contentTypes"), features: set("features"),
        maxFrameSize: (o["maxFrameSize"] as! NSNumber).int64Value, maxChunkSize: (o["maxChunkSize"] as! NSNumber).intValue,
        maxFileSize: (o["maxFileSize"] as! NSNumber).int64Value, maxConcurrentTransfers: (o["maxConcurrentTransfers"] as! NSNumber).intValue)
}

private func baselineCaps() -> NegotiatedCapabilities { fixtureCaps(transferFixture(), "baseline")! }
private func textOnlyCaps() -> NegotiatedCapabilities { fixtureCaps(transferFixture(), "textOnly")! }

// MARK: - Simulation harness

/// Deterministic fake ports. No sockets, BLE or Firebase; every fault is scripted and every
/// observable side effect lands in `events` so tests can assert ordering invariants.
nonisolated final class TransferSim: TrustPort, CapabilityPort, PeerLinkPort, WakePort, TransferPolicyPort, @unchecked Sendable {
    static let peer = PeerRef(peerID: "android-peer-1")
    static let endpoint = PeerEndpoint(host: "192.0.2.20", port: 8766)

    private let lock = NSLock()
    private var _events: [String] = []
    private var _logs: [String] = []
    var events: [String] { lock.lock(); defer { lock.unlock() }; return _events }
    var logs: [String] { lock.lock(); defer { lock.unlock() }; return _logs }
    func event(_ e: String) { lock.lock(); _events.append(e); lock.unlock() }
    func logLine(_ e: String) { lock.lock(); _logs.append(e); lock.unlock() }

    let clock = Box<Int64>(1_700_000_000_000)
    var trustPhase: TrustPhase
    var hybrid: Bool
    var key = true
    var policyAllowed = true
    var fast = false
    var caps: [String: NegotiatedCapabilities] = [:]
    var capsOnAuth: NegotiatedCapabilities? = baselineCaps()
    var resolveScript: [@Sendable () async throws -> PeerEndpoint?] = []
    var defaultResolve: @Sendable () async throws -> PeerEndpoint? = { TransferSim.endpoint }
    var authScript: [@Sendable () async throws -> AuthOutcome] = []
    var sendScript: [@Sendable (PayloadListener) async throws -> Void] = []
    var wakeResult: @Sendable () async -> Bool = { true }
    var wakeReachableAfterMs: Int64?
    private var reachableAt: Int64?
    var wakes: [WakeRequest] = []
    let store = InMemoryJournalStore()
    let retry = RetryPolicy()
    lazy var journal = TransferJournal(store: store, now: { [clock] in clock.value }, log: { [weak self] in self?.logLine($0) })
    lazy var coordinator = PeerTransportCoordinator(
        journal: journal, trust: self, capabilities: self, link: self, wake: self, policy: self, retry: retry,
        now: { [clock] in clock.value }, sleeper: { [clock] ms in clock.value += ms; await Task.yield() },
        stepTimeoutMs: stepTimeoutMs)
    let stepTimeoutMs: Int64

    init(phase: TrustPhase = .localReady, hybrid: Bool = false, caps initial: NegotiatedCapabilities? = baselineCaps(),
         stepTimeoutMs: Int64 = 5_000) {
        trustPhase = phase; self.hybrid = hybrid; self.stepTimeoutMs = stepTimeoutMs
        if let initial { caps[Self.peer.peerID] = initial }
        // Build eagerly: lazy initialization is not thread-safe and races would create
        // several coordinators (each with its own dedupe guard).
        _ = coordinator
    }

    func pop<T>(_ list: inout [T]) -> T? { lock.lock(); defer { lock.unlock() }; return list.isEmpty ? nil : list.removeFirst() }

    // TrustPort / CapabilityPort / TransferPolicyPort
    func phase() -> TrustPhase { lock.lock(); defer { lock.unlock() }; return trustPhase }
    func setPhase(_ p: TrustPhase) { lock.lock(); trustPhase = p; lock.unlock() }
    func keyAvailable() -> Bool { key }
    func hybridMode() -> Bool { hybrid }
    func negotiated(_ peer: PeerRef) -> NegotiatedCapabilities? { lock.lock(); defer { lock.unlock() }; return caps[peer.peerID] }
    func allows(_ item: OutgoingItem) -> Bool { policyAllowed }
    func preferFast() -> Bool { fast }

    // PeerLinkPort
    func resolveEndpoint(_ peer: PeerRef, item: OutgoingItem) async throws -> PeerEndpoint? {
        event("resolve")
        if let at = reachableAt, clock.value >= at { return Self.endpoint }
        return try await (pop(&resolveScript) ?? defaultResolve)()
    }
    func authenticate(_ peer: PeerRef, endpoint: PeerEndpoint) async throws -> AuthOutcome {
        event("authenticate")
        let outcome = try await (pop(&authScript) ?? { .verified })()
        if outcome == .verified, let granted = capsOnAuth { lock.lock(); caps[peer.peerID] = granted; lock.unlock(); event("negotiated") }
        return outcome
    }
    func send(_ peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener) async throws {
        event("send kind=\(item.kind.rawValue) chunk=\(chunkSize) negotiated=\(negotiated(peer) != nil) trusted=\(phase().isTrusted)")
        if let step = pop(&sendScript) {
            try await step(listener)
        } else {
            try listener.payloadStarted(); event("payload_started"); listener.progress(1)
        }
        event("payload_flushed")
    }
    // WakePort
    func requestWake(_ request: WakeRequest) async -> Bool {
        lock.lock(); wakes.append(request); lock.unlock(); event("wake")
        let ok = await wakeResult()
        if ok, let after = wakeReachableAfterMs { reachableAt = clock.value + after }
        return ok
    }

    func send(_ item: OutgoingItem) -> SendTicket { coordinator.send(item, to: Self.peer) }
    func finish(_ id: String) -> TransferRecord? { runAsync { [coordinator] in await coordinator.awaitTerminal(id) } ?? nil }
    var sendCount: Int { events.filter { $0.hasPrefix("send ") }.count }
    func states(_ id: String) -> [String] {
        logs.filter { $0.hasPrefix("TRANSFER_STATE id=\(id.prefix(8)) ") }
            .map { String($0.components(separatedBy: " new=")[1].split(separator: " ")[0]) }
    }
    func waitUntil(_ condition: @escaping () -> Bool) {
        let deadline = Date().addingTimeInterval(5)
        while !condition() && Date() < deadline { usleep(2_000) }
    }
}

/// Listener-driving helper for scripted sends.
nonisolated private func startPayload(_ sim: TransferSim, _ listener: PayloadListener) throws {
    try listener.payloadStarted(); sim.event("payload_started")
}

private func file(_ size: Int64, _ path: String = "/tmp/report.pdf") -> OutgoingItem {
    .file(url: URL(fileURLWithPath: path), name: (path as NSString).lastPathComponent, size: size)
}

// MARK: - Tests

func runTransferCoordinatorTests() {
    let fx = transferFixture()

    // ── Fixture parity ──
    check(fx["version"] as? Int == 1, "transfer fixture loads")
    check((fx["states"] as! [String]) == TransferState.allCases.map(\.rawValue), "states match shared fixture")
    check(Set(fx["terminal"] as! [String]) == Set(TransferState.allCases.filter(\.isTerminal).map(\.rawValue)), "terminal set matches")
    let transitions = fx["transitions"] as! [String: [String]]
    var legalCount = 0
    for from in TransferState.allCases {
        for to in TransferState.allCases where from != to {
            let expected = transitions[from.rawValue]!.contains(to.rawValue)
            check(TransferLifecycle.isLegal(from, to) == expected, "transition \(from.rawValue)->\(to.rawValue) matches fixture")
            if expected { legalCount += 1 }
        }
    }
    check(legalCount > 20, "fixture has legal edges")
    for terminal in TransferState.allCases where terminal.isTerminal {
        let same = TransferLifecycle.transition(terminal, terminal)
        check(same.legal && !same.changed, "\(terminal.rawValue) repeat is idempotent no-op")
        check(TransferState.allCases.filter { $0 != terminal }.allSatisfy { !TransferLifecycle.isLegal(terminal, $0) }, "\(terminal.rawValue) never left")
    }
    for pair in fx["illegalExamples"] as! [[String]] {
        check(!TransferLifecycle.isLegal(TransferState(rawValue: pair[0])!, TransferState(rawValue: pair[1])!), "illegal \(pair[0])->\(pair[1])")
    }
    check(Set((fx["retryEdges"] as! [[String]])) == Set(TransferLifecycle.retryEdges.map { $0.map(\.rawValue) }), "retry edges match")
    check(fx["errorModel"] as? String == "crossiva-errors-v1.json", "taxonomy lives in the error model fixture")
    let rp = fx["retryPolicy"] as! [String: Any]; let policy = RetryPolicy()
    check((rp["maxAttempts"] as! Int) == policy.maxAttempts && Int64(rp["baseBackoffMs"] as! Int) == policy.baseBackoffMs &&
          Int64(rp["maxBackoffMs"] as! Int) == policy.maxBackoffMs && Int64(rp["wakeWaitMs"] as! Int) == policy.wakeWaitMs &&
          Int64(rp["endpointPollMs"] as! Int) == policy.endpointPollMs && Int64(rp["dedupeWindowMs"] as! Int) == policy.dedupeWindowMs,
          "retry policy constants match")
    for (i, ms) in (rp["backoffScheduleMs"] as! [Int]).enumerated() { check(policy.backoffMs(i + 1) == Int64(ms), "backoff \(i + 1)") }
    check((1...20).allSatisfy { policy.backoffMs($0) <= policy.maxBackoffMs }, "backoff bounded")
    check(!policy.shouldRetry(.peerUnreachable, attemptsMade: 1, payloadStarted: true), "never auto-retry after payload")
    check(!policy.shouldRetry(.peerUnreachable, attemptsMade: policy.maxAttempts, payloadStarted: false), "retry budget bounded")
    check(!policy.shouldRetry(.authenticationFailed, attemptsMade: 1, payloadStarted: false), "auth failure not retried")

    func phase(_ s: String) -> TrustPhase { TrustPhase(rawValue: s)! }
    for c in fx["gateCases"] as! [[String: Any]] {
        let result = TransferGates.evaluate(phase: phase(c["phase"] as! String), caps: fixtureCaps(fx, c["caps"]),
            kind: TransferContentKind(rawValue: c["kind"] as! String)!, size: (c["size"] as! NSNumber).int64Value,
            keyAvailable: c["key"] as! Bool, policyAllowed: c["policy"] as! Bool)
        check((result?.rawValue ?? "ok") == c["expect"] as! String, "gate: \(c["name"]!)")
    }
    check((fx["inMemoryTotalLimit"] as! NSNumber).int64Value == TransferGates.inMemoryTotalLimit, "in-memory limit matches")
    let kinds = fx["kinds"] as! [String: [String: Any]]
    for kind in TransferContentKind.allCases {
        check(Set(kinds[kind.rawValue]!["capabilities"] as! [String]) == TransferGates.requiredCapabilities(kind, size: 1), "kind caps \(kind.rawValue)")
        if let large = kinds[kind.rawValue]!["largeCapabilities"] as? [String] {
            check(Set(large) == TransferGates.requiredCapabilities(kind, size: TransferGates.inMemoryTotalLimit + 1), "large caps \(kind.rawValue)")
        }
    }
    for c in fx["wakeCases"] as! [[String: Any]] {
        check(TransferGates.wakePermitted(phase: phase(c["phase"] as! String), hybrid: c["hybrid"] as! Bool, caps: fixtureCaps(fx, c["caps"]))
              == c["expect"] as! Bool, "wake: \(c["name"]!)")
    }
    check(fx["standardChunkSize"] as! Int == ChunkPolicy.standard && fx["fastChunkSize"] as! Int == ChunkPolicy.fast &&
          (fx["largeTransferThreshold"] as! NSNumber).int64Value == ChunkPolicy.largeTransferThreshold, "chunk constants match")
    for c in fx["chunkSelection"] as! [[String: Any]] {
        check(ChunkPolicy.select(kind: TransferContentKind(rawValue: c["kind"] as! String)!, size: (c["size"] as! NSNumber).int64Value,
                                 negotiatedMaxChunk: c["maxChunkSize"] as! Int, preferFast: c["preferFast"] as! Bool) == c["expect"] as! Int,
              "chunk selection \(c)")
    }
    check((fx["dataPlaneTransports"] as! [String]) == ["tcpV2"], "data plane is tcpV2 only")
    check(DataTransport.allCases.allSatisfy { !(fx["forbiddenDataPlane"] as! [String]).contains($0.rawValue) }, "no forbidden data transport")

    // ── Journal ──
    do {
        var t: Int64 = 1_000
        let store = InMemoryJournalStore()
        let journal = TransferJournal(store: store, now: { t += 1; return t })
        let id = journal.createOutbound(peerRef: "ab12", kind: .otp, declaredSize: 6).transferId
        for s in [TransferState.validating, .connecting, .negotiating, .sending, .verifying, .completed] {
            check(journal.transition(id, to: s, reason: "t") != nil, "journal legal \(s.rawValue)")
        }
        let completedAt = journal.get(id)!.completedAt
        check(journal.transition(id, to: .completed, reason: "again") != nil && journal.get(id)!.completedAt == completedAt, "terminal repeat no-op")
        check(journal.transition(id, to: .sending, reason: "regress") == nil, "completed -> sending rejected")
        check(journal.transition(id, to: .failed, reason: "regress") == nil, "completed -> failed rejected")
        let f = journal.createOutbound(peerRef: "ab12", kind: .text, declaredSize: 1).transferId
        journal.transition(f, to: .failed, reason: "x", failure: .peerUnreachable)
        check(journal.transition(f, to: .verifying, reason: "regress") == nil, "failed -> verifying rejected")
        let c = journal.createOutbound(peerRef: "ab12", kind: .text, declaredSize: 1).transferId
        journal.transition(c, to: .cancelled, reason: "x")
        check(journal.transition(c, to: .completed, reason: "regress") == nil && journal.get(c)!.failureCode == .cancelled, "cancelled final")
        let restored = TransferJournal(store: store)
        check(restored.get(id)?.state == .completed && restored.get(id)?.contentKind == .otp, "journal persists")
        let json = try! JSONSerialization.jsonObject(with: store.saved!) as! [String: Any]
        let allowed: Set<String> = ["transferId", "peerRef", "direction", "contentKind", "declaredSize", "transport", "state", "createdAt",
            "updatedAt", "startedAt", "completedAt", "retryCount", "failureCode", "integrityVerified", "resumeSupported", "payloadStarted", "bytesTransferred"]
        check((json["records"] as! [[String: Any]]).allSatisfy { Set($0.keys).isSubset(of: allowed) }, "journal stores metadata only")
        check(TransferJournal(store: InMemoryJournalStore(Data("{bad".utf8))).all().isEmpty, "malformed journal ignored")
        check(TransferJournal(store: InMemoryJournalStore(Data("{\"version\":2,\"records\":[]}".utf8))).all().isEmpty, "future journal ignored")

        let inbound = InboundTransfers(journal: journal)
        let r = inbound.begin(peerRef: "ab12", kind: .file, declaredSize: 10)
        check(journal.get(r)?.state == .receiving && journal.get(r)?.transport == .tcpV2, "inbound starts receiving")
        check(!inbound.completed(r), "inbound cannot skip verification")
        check(inbound.verified(r, received: 10, declared: 10) && inbound.committing(r), "verify then commit")
        check(journal.transition(r, to: .cancelled, reason: "x") == nil, "commit cannot be half-cancelled")
        check(inbound.completed(r) && journal.get(r)!.integrityVerified, "inbound completion is integrity-verified")
        let short = inbound.begin(peerRef: "ab12", kind: .file, declaredSize: 10)
        check(!inbound.verified(short, received: 9, declared: 10) && journal.get(short)?.failureCode == .interrupted, "short read interrupted")

        let live = journal.createOutbound(peerRef: "ab12", kind: .file, declaredSize: 1).transferId
        journal.transition(live, to: .validating, reason: "t")
        let reborn = TransferJournal(store: store)
        let reconciled = reborn.reconcileAfterRestart()
        check(reconciled.map(\.transferId) == [live] && reborn.get(live)?.failureCode == .interrupted, "restart reconciles in-flight as interrupted")
        check(reborn.get(id)?.state == .completed && reborn.reconcileAfterRestart().isEmpty, "reconcile leaves terminal, is idempotent")
    }

    // ── Property: random lifecycle walks ──
    do {
        var seed: UInt64 = 20261004
        func next(_ n: Int) -> Int { seed = seed &* 6364136223846793005 &+ 1442695040888963407; return Int((seed >> 33) % UInt64(n)) }
        var violations = 0
        for _ in 0..<500 {
            let journal = TransferJournal(store: InMemoryJournalStore())
            let id = next(2) == 0 ? journal.createOutbound(peerRef: "p", kind: .text, declaredSize: 1).transferId
                                  : journal.createInbound(peerRef: "p", kind: .file, declaredSize: 1).transferId
            var history = [journal.get(id)!.state]
            for _ in 0..<40 {
                let target = TransferState.allCases[next(TransferState.allCases.count)]
                let before = journal.get(id)!.state
                _ = journal.transition(id, to: target, reason: "fuzz", failure: .unknown)
                let after = journal.get(id)!.state
                if before.isTerminal && after != before { violations += 1 }
                if after != history.last! { history.append(after) }
            }
            if let i = history.firstIndex(of: .completed), i > 0, ![.verifying, .committing].contains(history[i - 1]) { violations += 1 }
            if history.drop(while: { !$0.isTerminal }).count > 1 { violations += 1 }
            if let s = history.firstIndex(of: .sending), (history.firstIndex(of: .negotiating) ?? Int.max) > s { violations += 1 }
        }
        check(violations == 0, "random lifecycle walks preserve invariants")
    }

    // ── Atomic destination commit ──
    do {
        let dir = makeTempDir()
        let partial = try! TransferSecurityPolicy.createPartialFile(in: dir)
        check(partial.url.lastPathComponent.hasPrefix(".") && partial.url.lastPathComponent.hasSuffix(TransferSecurityPolicy.partialSuffix),
              "staging file is hidden and marked partial")
        try! partial.handle.write(contentsOf: Data("verified bytes".utf8)); partial.handle.closeFile()
        check(!FileManager.default.fileExists(atPath: dir.appendingPathComponent("report.pdf").path), "final name absent before commit")
        try! Data("existing".utf8).write(to: dir.appendingPathComponent("report.pdf"))
        let committed = try! TransferSecurityPolicy.commitPartialFile(partial.url, in: dir, preferredName: "report.pdf")
        check(committed.lastPathComponent == "report (1).pdf", "commit never clobbers an existing file")
        check((try? String(contentsOf: dir.appendingPathComponent("report.pdf"), encoding: .utf8)) == "existing", "existing file untouched")
        check((try? String(contentsOf: committed, encoding: .utf8)) == "verified bytes", "committed bytes intact")
        check(!FileManager.default.fileExists(atPath: partial.url.path), "staging file consumed by rename")
        let second = try! TransferSecurityPolicy.createPartialFile(in: dir)
        second.handle.closeFile()
        check((try? TransferSecurityPolicy.commitPartialFile(second.url, in: dir, preferredName: "../escape.txt")) == nil, "commit rejects traversal")
        check((try? TransferSecurityPolicy.commitPartialFile(second.url, in: dir, preferredName: "x\(TransferSecurityPolicy.partialSuffix)")) == nil,
              "commit refuses partial-looking names")
    }

    runCoordinatorSimulations()
}

private func runCoordinatorSimulations() {
    // Functional: text over TCP v2 with the full state path.
    do {
        let s = TransferSim()
        let t = s.send(.text("hello"))
        let r = s.finish(t.transferId)
        check(r?.state == .completed && r?.transport == .tcpV2 && r?.payloadStarted == true, "text completes over tcpV2")
        check(s.states(t.transferId) == ["queued", "validating", "connecting", "negotiating", "sending", "verifying", "completed"], "text state path")
        check(r?.integrityVerified == false, "sender without receipts never claims verified integrity")
    }
    do {
        let s = TransferSim()
        for item in [OutgoingItem.otp("482913"), .clipboardImage("[IMAGE_PAYLOAD]:abc"), file(1_048_576), file(512 * 1024 * 1024, "/tmp/big.mov")] {
            check(s.finish(s.send(item).transferId)?.state == .completed, "\(item.kind.rawValue) completes")
        }
        check(s.events.contains { $0.hasPrefix("send kind=file chunk=4194304") }, "large file uses automatic fast chunks")
        check(s.events.contains { $0.hasPrefix("send kind=otp chunk=1048576") }, "otp uses standard chunks")
    }
    do {
        let s = TransferSim(caps: textOnlyCaps())
        check(s.finish(s.send(file(10)).transferId)?.failureCode == .capabilityUnsupported && s.events.isEmpty, "unsupported fails before connecting")
        check(s.finish(s.send(.text(String(repeating: "x", count: 2048))).transferId)?.failureCode == .payloadTooLarge && s.sendCount == 0,
              "oversize payload never sent")
    }
    do {
        let s = TransferSim(caps: nil)
        let r = s.finish(s.send(.text("after restart")).transferId)
        let e = s.events
        check(r?.state == .completed, "missing capabilities renegotiated")
        check((e.firstIndex(of: "negotiated") ?? .max) < (e.firstIndex { $0.hasPrefix("send ") } ?? -1), "negotiation precedes payload")
    }
    do {
        let s = TransferSim(phase: .backgroundReady, hybrid: true)
        s.defaultResolve = { nil }; s.wakeReachableAfterMs = 1_500
        let r = s.finish(s.send(.text("wake")).transferId)
        check(r?.state == .completed && s.wakes == [WakeRequest(peerRef: TransferSim.peer.journalRef, reason: .transfer)], "wake then local path")
        check(s.states(r!.transferId).contains("wakingPeer"), "wake state journaled")
    }
    do {
        let s = TransferSim(phase: .backgroundReady, hybrid: true)
        s.defaultResolve = { nil }
        let secret = "my-clipboard-secret-123456"
        let r = s.finish(s.send(.text(secret)).transferId)
        check(r?.failureCode == .peerUnreachable && s.sendCount == 0 && r?.retryCount == s.retry.maxAttempts - 1, "never reachable fails clearly")
        check(!s.wakes.isEmpty && s.wakes.allSatisfy { "\($0)".contains(TransferSim.peer.journalRef) && !"\($0)".contains(secret) }, "wake has no content")
        check(Mirror(reflecting: s.wakes[0]).children.compactMap(\.label) == ["peerRef", "reason"], "WakeRequest has no content field")
        check(!s.logs.contains { $0.contains(secret) || $0.contains(TransferSim.peer.peerID) }, "logs never contain content or peer id")
        check(!String(data: s.store.saved!, encoding: .utf8)!.contains(secret), "journal never contains content")
    }
    do {
        let s = TransferSim(); s.defaultResolve = { nil }
        check(s.finish(s.send(.text("local")).transferId)?.failureCode == .peerUnreachable && s.wakes.isEmpty, "local peer never woken")
    }
    do {
        let s = TransferSim()
        s.sendScript = [{ _ in throw CrossivaError.connectionClosed }]
        let r = s.finish(s.send(.text("retry")).transferId)
        check(r?.state == .completed && r?.retryCount == 1 && s.sendCount == 2, "transient failure before payload retried once")
    }
    do {
        let s = TransferSim()
        s.sendScript = [{ l in try startPayload(s, l); throw CrossivaError.connectionClosed }]
        let r = s.finish(s.send(file(10_000_000)).transferId)
        check(r?.failureCode == .interrupted && s.sendCount == 1, "failure after payload start is interrupted, not resent \(String(describing: r?.failureCode)) sends=\(s.sendCount) ev=\(s.events)")
    }
    do {
        let s = TransferSim()
        let a = s.send(.text("same")), b = s.send(.text("same")), c = s.send(.text("different"))
        check(b.duplicate && a.transferId == b.transferId && !c.duplicate, "duplicate trigger suppressed, distinct kept")
        _ = s.finish(a.transferId); _ = s.finish(c.transferId)
        check(s.sendCount == 2, "duplicate never sent")
        s.clock.value += s.retry.dedupeWindowMs + 1
        check(!s.send(.text("same")).duplicate, "same content after window is a new send")
    }
    // Security
    for p in [TrustPhase.revoked, .unpaired, .proofVerified, .qrPresented] {
        let s = TransferSim(phase: p, hybrid: true)
        let r = s.finish(s.send(.text("secret")).transferId)
        check(r?.failureCode == (p == .revoked ? .peerRevoked : .peerUntrusted) && s.events.isEmpty && s.wakes.isEmpty, "\(p.rawValue) never starts")
    }
    for (outcome, failure) in [(AuthOutcome.unverified, CrossivaError.authenticationFailed), (.incompatible, .protocolIncompatible)] {
        let s = TransferSim(caps: nil); s.authScript = [{ outcome }]
        let r = s.finish(s.send(.text("x")).transferId)
        check(r?.failureCode == failure && s.sendCount == 0, "unauthenticated setup never sends (\(failure.rawValue))")
    }
    for failure in [CrossivaError.authenticationFailed, .replayRejected, .integrityFailed, .protocolIncompatible] {
        let s = TransferSim(); s.sendScript = [{ _ in throw failure }]
        let r = s.finish(s.send(.text("x")).transferId)
        check(r?.failureCode == failure && s.sendCount == 1 && r?.retryCount == 0, "\(failure.rawValue) not retried")
    }
    do {
        let s = TransferSim(caps: nil); s.caps["someone-else"] = baselineCaps(); s.authScript = [{ .unverified }]
        check(s.finish(s.send(.text("x")).transferId)?.failureCode == .authenticationFailed && s.sendCount == 0, "other peer's capabilities are no authority")
    }
    do {
        let s = TransferSim(caps: nil); s.capsOnAuth = textOnlyCaps()
        check(s.finish(s.send(.clipboardImage("[IMAGE_PAYLOAD]:x")).transferId)?.failureCode == .capabilityUnsupported && s.sendCount == 0,
              "capability mismatch blocks payload")
    }
    do {
        let s = TransferSim(caps: nil, stepTimeoutMs: 100)
        s.authScript = [{ try await Task.sleep(nanoseconds: 400_000_000); return .verified }]
        let r = s.finish(s.send(.text("slow")).transferId)
        check(r?.state == .completed && r?.retryCount == 1 && s.events.filter { $0 == "authenticate" }.count == 2, "step timeout bounded, retry succeeds")
        usleep(450_000)
        check(s.journal.get(r!.transferId)?.state == .completed, "late success after timeout ignored")
    }
    // Races
    do {
        let s = TransferSim()
        let group = DispatchGroup(); let tickets = Box<[SendTicket]>([]); let lock = NSLock()
        for _ in 0..<8 {
            DispatchQueue.global().async(group: group) { let t = s.send(.text("racy")); lock.lock(); tickets.value.append(t); lock.unlock() }
        }
        group.wait()
        check(Set(tickets.value.map(\.transferId)).count == 1 && tickets.value.filter(\.duplicate).count == 7, "concurrent identical starts -> one transfer ids=\(Set(tickets.value.map(\.transferId)).count) dups=\(tickets.value.filter(\.duplicate).count) n=\(tickets.value.count)")
        _ = s.finish(tickets.value[0].transferId)
        check(s.sendCount == 1 && s.journal.all().count == 1, "only one payload for concurrent starts")
    }
    do {
        let s = TransferSim()
        let gate = Box(false)
        s.sendScript = [{ l in try startPayload(s, l); while !gate.value { try await Task.sleep(nanoseconds: 2_000_000) } }]
        let first = s.send(.text("blocking")), queued = s.send(.text("queued"))
        s.waitUntil { s.events.contains("payload_started") }
        s.coordinator.cancel(queued.transferId)
        check(s.finish(queued.transferId)?.state == .cancelled, "queued transfer cancels")
        gate.value = true
        check(s.finish(first.transferId)?.state == .completed && s.sendCount == 1, "cancel touches only its own transfer sends=\(s.sendCount) logs=\(s.logs)")
    }
    do {
        let s = TransferSim()
        s.sendScript = [{ l in try startPayload(s, l); try await Task.sleep(nanoseconds: 60_000_000_000) }]
        let t = s.send(file(10_000))
        s.waitUntil { s.events.contains("payload_started") }
        s.coordinator.cancel(t.transferId)
        let r = s.finish(t.transferId)
        check(r?.state == .cancelled && r?.failureCode == .cancelled && !s.events.contains("payload_flushed"), "cancel while sending \(String(describing: r)) ev=\(s.events)")
    }
    do {
        let s = TransferSim(phase: .backgroundReady, hybrid: true)
        let gate = Box(false)
        s.defaultResolve = { nil }
        s.wakeResult = { while !gate.value { try? await Task.sleep(nanoseconds: 2_000_000) }; return true }
        let t = s.send(.text("wake"))
        s.waitUntil { s.events.contains("wake") }
        s.coordinator.cancel(t.transferId)
        gate.value = true
        let r = s.finish(t.transferId)
        usleep(30_000)
        check(r?.state == .cancelled && s.journal.get(t.transferId)?.state == .cancelled && s.sendCount == 0, "wake callback after cancel ignored")
    }
    do {
        let s = TransferSim()
        s.sendScript = [{ l in try startPayload(s, l); try await Task.sleep(nanoseconds: 60_000_000_000) }]
        let t = s.send(file(50_000_000))
        s.waitUntil { s.events.contains("payload_started") }
        s.setPhase(.revoked)
        s.coordinator.onTrustChanged(.revoked)
        let r = s.finish(t.transferId)
        usleep(30_000)
        check(r?.failureCode == .peerRevoked && s.journal.get(t.transferId)?.failureCode == .peerRevoked, "revoke while sending -> peer_revoked")
        check(s.finish(s.send(.text("after")).transferId)?.failureCode == .peerRevoked && s.sendCount == 1, "revoked peer never starts again sends=\(s.sendCount) ev=\(s.events)")
    }
    do {
        let s = TransferSim(caps: nil)
        s.authScript = [{ s.setPhase(.revoked); return .verified }]
        check(s.finish(s.send(.text("x")).transferId)?.failureCode == .peerRevoked && s.sendCount == 0, "revoke between setup and payload")
    }
    do {
        let s = TransferSim()
        let stale = Box<PayloadListener?>(nil)
        s.sendScript = [{ l in stale.value = l; throw CrossivaError.connectionClosed }]
        let r = s.finish(s.send(.text("x")).transferId)!
        stale.value?.progress(999)
        check(s.journal.get(r.transferId)?.state == .completed && s.journal.transition(r.transferId, to: .sending, reason: "stale") == nil,
              "stale retry callback cannot complete twice or regress")
        check(s.logs.filter { $0.hasPrefix("TRANSFER_STATE id=\(r.transferId.prefix(8)) ") && $0.contains("new=completed") }.count == 1, "completed once")
    }
    do {
        let s = TransferSim(phase: .backgroundReady, hybrid: true); s.defaultResolve = { nil }; s.wakeResult = { false }
        let r = s.finish(s.send(.text("x")).transferId)
        check(r?.failureCode == .wakeFailed && s.wakes.count == s.retry.maxAttempts, "wake failure bounded")
    }
}

/// Source-level guards: payloads only travel over authenticated TCP v2.
func runDataPlaneInvariantChecks() {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("Crossiva")
    let files = (try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? []
    let sources = files.filter { $0.pathExtension == "swift" }.map { ($0.lastPathComponent, (try? String(contentsOf: $0, encoding: .utf8)) ?? "") }
    check(!sources.isEmpty, "Mac sources found for data-plane scan")
    func matches(_ pattern: String) -> [String] {
        let regex = try! NSRegularExpression(pattern: pattern)
        return sources.filter { regex.firstMatch(in: $0.1, range: NSRange($0.1.startIndex..., in: $0.1)) != nil }.map(\.0)
    }
    check(matches(#"collection\("(clipboardItems|fileTransfers)"\)[\s\S]{0,200}?\.(addDocument|setData)\("#).isEmpty,
          "no Firestore clipboard/file payload writes")
    check(matches(#"push\(\.pushText"#).isEmpty, "no outbound BLE text payloads")
    check(matches(#"streamToAndroid\("#).sorted() == ["CrossivaServer.swift", "CrossivaTransfers.swift"],
          "only the coordinator link streams payloads")
    let wake = sources.first { $0.0 == "CrossivaTransfers.swift" }!.1
    let wakeWriter = wake.components(separatedBy: "final class MacCloudWake")[1].components(separatedBy: "\n}\n")[0]
    check(wakeWriter.contains("WakeRequestPolicy.fields(") && wakeWriter.contains(#"fields["timestamp"] = FieldValue.serverTimestamp()"#)
          && wakeWriter.contains(#"collection("wakeRequests").document(requestID).setData(fields)"#),
          "the only wake writer uses WakeRequestPolicy plus a server timestamp")
    let pairing: [String: Any] = ["pairingId": "P", "status": "active", "members": ["A", "M"]]
    let keys = Set(WakeRequestPolicy.fields(requestID: String(repeating: "a", count: 32), pairingID: "P", sourceUid: "A",
                                            pairing: pairing, region: "US")?.keys.map { $0 } ?? [])
    check(keys.union(["timestamp"]) == WakeRequestPolicy.fields &&
          WakeRequestPolicy.fields == ["requestId", "pairingId", "sourceUid", "targetUid", "region", "reason", "version", "timestamp"],
          "wake requests carry control fields only")

    // Firestore writes: control plane only. The Mac never writes clipboard/file payloads or OTP relay documents.
    let writeRegex = try! NSRegularExpression(pattern: #"collection\("(\w+)"\)(?:\.document\([^)]*\))?\s*\.(addDocument|setData|updateData)\("#)
    var written = Set<String>()
    for (_, text) in sources {
        for m in writeRegex.matches(in: text, range: NSRange(text.startIndex..., in: text)) {
            written.insert(String(text[Range(m.range(at: 1), in: text)!]))
        }
    }
    check(written == ["wakeRequests", "pairings"], "Mac Firestore writes are control plane only: \(written)")
    check(matches(#"collection\("notifications"\)[\s\S]{0,300}?\.(addDocument|setData|updateData)\("#).isEmpty,
          "the OTP relay exception is never written by the Mac")
    check(matches(#"FirebaseStorage|putData\(|putFile\("#).isEmpty, "no Firebase Storage payload path")

    // BLE: control plane only. No outbound push carries content-bearing fields.
    check(matches(#"push\([^)\n]*\.(content|directPayload)\s*:"#).isEmpty, "no outbound BLE content fields")
    check(matches(#"push\(\.pushText"#).isEmpty, "no outbound BLE pushText")

    // Only the coordinator's link opens a payload stream, from inside MacPeerLink.
    let link = wake.components(separatedBy: "final class MacPeerLink")[1].components(separatedBy: "final class MacCloudWake")[0]
    check(link.contains("CrossivaServer.shared.streamToAndroid("), "streamToAndroid is called from MacPeerLink")
    check(matches(#"func uploadClipboard|sendViaFirestore|sendDirectBLE"#).isEmpty, "legacy payload paths are gone")

    // Logs never interpolate content, identifiers or secrets.
    let sensitive = try! NSRegularExpression(pattern: #"(?i)(clipboard|content|plaintext|otpcode|decryptedotp|\btoken|fcmtoken|secret|hexkey|\bkey\b|filename|\.path\b|\burl\b|password|hmac|\buid\b|currentUid|pairingId|macUid|payload|text\b)"#)
    let safe = try! NSRegularExpression(pattern: #"(fingerprint|Fingerprint|payloadTypeName|\.count\b|\.isEmpty|!= nil|\.uuidString|== nil)"#)
    let interpolation = try! NSRegularExpression(pattern: #"\\\(([^()]*(?:\([^()]*\))?[^()]*)\)"#)
    var leaks: [String] = []
    for (name, text) in sources {
        for line in text.components(separatedBy: "\n") where line.contains("print(") || line.contains("NSLog(") || line.contains(".record(") {
            var exprs = interpolation.matches(in: line, range: NSRange(line.startIndex..., in: line))
                .map { String(line[Range($0.range(at: 1), in: line)!]) }
            if line.contains("NSLog("), let args = line.components(separatedBy: "\", ").dropFirst().first { exprs += args.components(separatedBy: ", ") }
            for expr in exprs {
                let r = NSRange(expr.startIndex..., in: expr)
                if sensitive.firstMatch(in: expr, range: r) != nil && safe.firstMatch(in: expr, range: r) == nil { leaks.append("\(name): \(expr)") }
            }
        }
    }
    check(leaks.isEmpty, "sensitive values interpolated into logs: \(leaks)")
}
