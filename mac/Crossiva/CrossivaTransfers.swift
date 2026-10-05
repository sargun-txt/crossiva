import Foundation
import Combine
import Network
import FirebaseFirestore

/// Thread-safe view of trust/key/mode/capabilities for the nonisolated coordinator. Updated on
/// the main actor by `PairingManager` and `PeerCapabilityStore`; never holds key material.
nonisolated final class TransferStateSnapshot: @unchecked Sendable {
    private let lock = NSLock()
    private var phase: TrustPhase = .unpaired
    private var keyAvailable = false
    private var pairingID: String?
    private var capabilities: (peerID: String, value: NegotiatedCapabilities)?

    func update(phase: TrustPhase, pairingID: String?, keyAvailable: Bool) {
        lock.lock(); self.phase = phase; self.pairingID = pairingID; self.keyAvailable = keyAvailable; lock.unlock()
    }
    func setCapabilities(peerID: String?, _ value: NegotiatedCapabilities?) {
        lock.lock()
        if let peerID, let value { capabilities = (peerID, value) } else { capabilities = nil }
        lock.unlock()
    }
    var currentPhase: TrustPhase { lock.lock(); defer { lock.unlock() }; return phase }
    var hasKey: Bool { lock.lock(); defer { lock.unlock() }; return keyAvailable }
    var peer: PeerRef? { lock.lock(); defer { lock.unlock() }; return pairingID.flatMap { $0.isEmpty ? nil : PeerRef(peerID: $0) } }
    var peerJournalRef: String { peer?.journalRef ?? "unknown" }
    func negotiated(for peer: PeerRef) -> NegotiatedCapabilities? {
        lock.lock(); defer { lock.unlock() }
        guard let capabilities, capabilities.peerID == peer.peerID else { return nil }
        return capabilities.value
    }
}

/// Process-wide transfer runtime (nonisolated so network/disk queues can reach it).
nonisolated enum TransferRuntime {
    static let snapshot = TransferStateSnapshot()
    static let journal: TransferJournal = {
        let journal = TransferJournal(store: UserDefaultsJournalStore(), log: { CrossivaLog.sink($0) })
        journal.reconcileAfterRestart()
        return journal
    }()
    static let inbound = InboundTransfers(journal: journal)
    static let coordinator = PeerTransportCoordinator(
        journal: journal, trust: MacTrustPort(), capabilities: MacCapabilityPort(), link: MacPeerLink(),
        wake: MacCloudWake(), policy: MacTransferPolicy())
}

nonisolated final class MacTrustPort: TrustPort, @unchecked Sendable {
    func phase() -> TrustPhase { TransferRuntime.snapshot.currentPhase }
    func keyAvailable() -> Bool { TransferRuntime.snapshot.hasKey }
    func hybridMode() -> Bool { UserDefaults.standard.string(forKey: "sync_mode") != "local" }
}

nonisolated final class MacCapabilityPort: CapabilityPort, @unchecked Sendable {
    func negotiated(_ peer: PeerRef) -> NegotiatedCapabilities? { TransferRuntime.snapshot.negotiated(for: peer) }
}

nonisolated final class MacTransferPolicy: TransferPolicyPort, @unchecked Sendable {
    /// Preserves the existing "sync from Mac" preference for every outbound kind (the previous
    /// file and clipboard paths both required it).
    func allows(_ item: OutgoingItem) -> Bool {
        UserDefaults.standard.object(forKey: "syncFromMac") as? Bool ?? true
    }
    func preferFast() -> Bool { UserDefaults.standard.bool(forKey: "UltraFastTransfer") }
}

/// BLE is control only (ping → ping_ack with the phone's IP, then text_incoming/file_incoming →
/// tcp_ready). The payload goes over authenticated TCP v2 via `CrossivaServer.streamToAndroid`.
nonisolated final class MacPeerLink: PeerLinkPort, @unchecked Sendable {
    static let androidTcpPort = 8766

    private func waitForPing(_ type: String, timeoutMs: Int) async throws -> Bool {
        let deadline = Date().addingTimeInterval(Double(timeoutMs) / 1000)
        while Date() < deadline {
            try Task.checkCancellation()
            if await MainActor.run(body: { WakeupReceiver.shared.lastPing?.payloadType == type }) { return true }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        return false
    }

    func resolveEndpoint(_ peer: PeerRef, item: OutgoingItem) async throws -> PeerEndpoint? {
        guard await MainActor.run(body: { WakeupReceiver.shared.hasAndroidSubscriber }) else { return nil }
        // Clear first so a stale ping_ack from an earlier transfer cannot satisfy this wait.
        await MainActor.run { WakeupReceiver.shared.lastPing = nil; _ = WakeupReceiver.shared.push(.ping) }
        _ = try await waitForPing("ping_ack", timeoutMs: 5_000)
        guard let ip = await MainActor.run(body: { WakeupReceiver.shared.getFreshAndroidIp() }) else { return nil }

        // Control signal: the phone opens a one-shot listener of the right kind.
        let port = Self.androidTcpPort
        await MainActor.run {
            WakeupReceiver.shared.lastPing = nil
            switch item {
            case .file(_, let name, let size):
                _ = WakeupReceiver.shared.push(.fileIncoming, [.fileName: BleControlProtocol.utf8(name),
                                                               .size: BleControlProtocol.i64(size),
                                                               .port: BleControlProtocol.u16(port)])
            default:
                _ = WakeupReceiver.shared.push(.textIncoming, [.size: BleControlProtocol.i64(item.declaredSize),
                                                               .port: BleControlProtocol.u16(port)])
            }
        }
        _ = try await waitForPing("tcp_ready", timeoutMs: 3_000)
        return PeerEndpoint(host: ip, port: port)
    }

    /// Only the phone can initiate the authenticated setup exchange. Our BLE ping (sent while
    /// resolving) prompts it to renegotiate; wait for the authenticated result.
    func authenticate(_ peer: PeerRef, endpoint: PeerEndpoint) async throws -> AuthOutcome {
        let deadline = Date().addingTimeInterval(8)
        while Date() < deadline {
            try Task.checkCancellation()
            if TransferRuntime.snapshot.negotiated(for: peer) != nil { return .verified }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        return .unreachable
    }

    func send(_ peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int,
              listener: PayloadListener) async throws {
        let source: CrossivaServer.ChunkSource
        let typeCode: UInt8
        let name: String?
        var scopedURL: URL? = nil
        switch item {
        case .text(let s), .otp(let s), .clipboardImage(let s):
            source = .init(data: Data(s.utf8)); typeCode = TransferTypeCode.text; name = nil
        case .file(let url, let fileName, _):
            let accessing = url.startAccessingSecurityScopedResource()
            if accessing { scopedURL = url }
            guard let handle = try? FileHandle(forReadingFrom: url) else {
                if accessing { url.stopAccessingSecurityScopedResource() }
                throw CrossivaError.ioFailed
            }
            source = .init(handle: handle); typeCode = TransferTypeCode.file; name = fileName
        }
        defer { scopedURL?.stopAccessingSecurityScopedResource() }

        // Callbacks run on the server's network queue, so they are built here (nonisolated)
        // rather than inside the main-actor hop.
        let started: @Sendable () throws -> Void = { try listener.payloadStarted() }
        let progress: @Sendable (Int64) -> Void = { listener.progress($0) }
        let size = item.declaredSize
        let result: Error? = await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Error?, Never>) in
                let resume: @Sendable (Error?) -> Void = { continuation.resume(returning: $0) }
                Task { @MainActor in
                    CrossivaServer.shared.streamToAndroid(
                        source: source, totalSize: size, typeCode: typeCode, fileName: name,
                        chunkSize: chunkSize, ip: endpoint.host, port: endpoint.port,
                        onPayloadStarted: started, onProgress: progress, completion: resume)
                }
            }
        } onCancel: {
            Task { @MainActor in CrossivaServer.shared.cancelActiveSend() }
        }
        try Task.checkCancellation()
        guard let result else { return }
        throw Self.map(result)
    }

    /// Sender-side mapping into the domain model; `CancellationError` passes through.
    static func map(_ error: Error) -> Error {
        guard let stream = error as? CrossivaServer.StreamError else {
            let mapped = CrossivaErrors.from(error)
            return mapped == .cancelled ? CancellationError() : mapped
        }
        switch stream {
        case .cancelled: return CancellationError()
        case .connectTimeout: return CrossivaError.connectionTimeout
        case .sourceSizeMismatch: return CrossivaError.ioFailed
        case .encryptionFailed: return CrossivaError.keyUnavailable
        case .transport(let nw): return CrossivaErrors.network(nw)
        }
    }
}

/// Payload-free wake: a `wakeRequests/{requestId}` control document built only by
/// `WakeRequestPolicy` (pairing, caller, the other member of the active pairing read from the
/// authoritative pairing document, logical region, one-time nonce, version, server timestamp).
/// The Function sends that member a content-free `peer_wake`.
nonisolated final class MacCloudWake: WakePort, @unchecked Sendable {
    func requestWake(_ request: WakeRequest) async -> Bool {
        guard UserDefaults.standard.string(forKey: "sync_mode") != "local" else { return false }
        return await withCheckedContinuation { continuation in
            Task { @MainActor in
                let firebase = FirebaseManager.shared
                guard let pairingID = PairingManager.shared.pairingId,
                      let uid = await firebase.authenticatedUid() else {
                    continuation.resume(returning: false); return
                }
                firebase.collection("pairings").document(pairingID).getDocument { snapshot, error in
                    if let error { CrossivaLog.cloudError("wake_pairing_read", error) }
                    let requestID = WakeRequestPolicy.newRequestID()
                    guard var fields = WakeRequestPolicy.fields(requestID: requestID, pairingID: pairingID, sourceUid: uid,
                                                                pairing: snapshot?.data(), region: firebase.configuredRegion) else {
                        continuation.resume(returning: false); return
                    }
                    fields["timestamp"] = FieldValue.serverTimestamp()
                    firebase.collection("wakeRequests").document(requestID).setData(fields) { error in
                        if let error { CrossivaLog.cloudError("wake_request", error) }
                        continuation.resume(returning: error == nil)
                    }
                }
            }
        }
    }
}

/// Main-actor facade: application/UI code sends and observes here, never touching transports.
final class CrossivaTransfers: ObservableObject {
    static let shared = CrossivaTransfers()
    @Published private(set) var records: [TransferRecord] = []
    private var cancellables = Set<AnyCancellable>()
    private var started = false

    /// Idempotent; called at launch. Reconciles transfers interrupted by the last exit.
    func start() {
        guard !started else { return }
        started = true
        let journal = TransferRuntime.journal
        journal.onChange = { [weak self] list in DispatchQueue.main.async { self?.records = list } }
        records = journal.all()
        refreshSnapshot()
        PeerCapabilityStore.shared.$negotiated
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in self?.refreshSnapshot() }
            .store(in: &cancellables)
    }

    func refreshSnapshot() {
        let pairing = PairingManager.shared
        TransferRuntime.snapshot.update(phase: pairing.trustPhase, pairingID: pairing.pairingId,
                                        keyAvailable: KeychainHelper.getEncryptionKey()?.count == 64)
        let peerID = pairing.pairingId
        TransferRuntime.snapshot.setCapabilities(peerID: peerID,
            peerID.flatMap { PeerCapabilityStore.shared.capabilities(for: $0) })
    }

    /// Trust wins over transfers: losing trust aborts every active transfer. Called from
    /// `PairingManager.applyPhase` (including during its initialization), so it must not read
    /// `PairingManager.shared` back.
    func onTrustChanged(_ phase: TrustPhase, pairingID: String?) {
        TransferRuntime.snapshot.update(phase: phase, pairingID: pairingID,
                                        keyAvailable: KeychainHelper.getEncryptionKey()?.count == 64)
        if !phase.isTrusted { TransferRuntime.snapshot.setCapabilities(peerID: nil, nil) }
        TransferRuntime.coordinator.onTrustChanged(phase)
        CrossivaServer.shared.onTrustChanged(phase)
    }

    @discardableResult
    func send(_ item: OutgoingItem) -> SendTicket {
        start()
        refreshSnapshot()
        let peer = TransferRuntime.snapshot.peer ?? PeerRef(peerID: "")
        return TransferRuntime.coordinator.send(item, to: peer)
    }

    func sendFiles(_ urls: [URL]) {
        for url in urls {
            var name = url.lastPathComponent
            // Share Extension prepends "<UUID>_" to avoid collisions; show the original name.
            let parts = name.components(separatedBy: "_")
            if parts.count > 1, UUID(uuidString: parts[0]) != nil { name = parts.dropFirst().joined(separator: "_") }
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize).map(Int64.init) ?? 0
            let ticket = send(.file(url: url, name: name, size: size))
            // Share-extension staging copies are removed once their transfer is terminal.
            if url.path.contains("PendingDrops"), !ticket.duplicate {
                Task.detached {
                    _ = await TransferRuntime.coordinator.awaitTerminal(ticket.transferId)
                    try? FileManager.default.removeItem(at: url)
                }
            }
        }
    }

    func cancel(_ transferId: String) { TransferRuntime.coordinator.cancel(transferId) }

    /// User-facing status for a failed/cancelled record: domain copy only, never error text.
    static func userMessage(for record: TransferRecord) -> String? {
        record.state == .failed || record.state == .cancelled ? CrossivaErrorCopy.message(record.failureCode) : nil
    }

    func cancelActiveOutbound() {
        for record in TransferRuntime.journal.active() where record.direction == .outbound {
            TransferRuntime.coordinator.cancel(record.transferId)
        }
    }
}
