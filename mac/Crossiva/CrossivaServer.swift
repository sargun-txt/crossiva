// CrossivaServer.swift
// Always-on TCP server that listens on port 8765 for encrypted clipboard payloads
// from the paired Android device.  Also advertises itself via Bonjour/mDNS so
// Android's NSD layer can discover the Mac's IP without manual configuration.
//
// Wire protocol: TCP protocol v2 (see TcpFrameProtocol.swift, shared with TcpFrameProtocol.kt).
// An HMAC-SHA256-authenticated header (magic "CLS2", type, direction, plaintext totalSize,
// chunk size, timestamp, random session ID, file name) followed by AES-256-GCM chunks whose
// AAD binds each one to the session, type, direction, total size and chunk index.
// Legacy v1 ("CLSY") frames are refused, except the no-data diagnostic ping.

import Foundation
import Network
import CryptoKit
import AppKit
import Combine
import UserNotifications
import FirebaseCrashlytics

class CrossivaServer: ObservableObject {

    // MARK: - Constants
    static let shared   = CrossivaServer()
    @Published private(set) var dynamicPort: Int = 0

    /// Session IDs of recently accepted v2 transfers (bounded, time-limited).
    private let replayCache = TcpReplayCache()
    private let queue = DispatchQueue(label: "com.singheverything.crossiva.tcpserver", qos: .userInitiated)
    private let diskWriteQueue = DispatchQueue(label: "com.singheverything.crossiva.diskwrite", qos: .userInitiated)
    private let diskWriteSemaphore = DispatchSemaphore(value: 8)

    // MARK: - State (observed by UI)
    @Published var isListening       = false
    /// True only while at least one inbound connection whose TCP v2 header authenticated is still
    /// open (see `ActiveClientTracker`). A raw socket accept never sets it.
    @Published private(set) var hasActiveClient = false
    @Published private(set) var setupVerified = false
    /// Last listener failure as a domain error (UI shows `CrossivaErrorCopy`, never error text).
    @Published var lastError: CrossivaError? = nil
    @Published var bytesReceived: Int64    = 0
    @Published var transferProgress: Double = 0.0

    // Send-side state
    @Published var isSendingFile: Bool     = false
    @Published var sendFileProgress: Double = 0.0
    @Published var transferSpeedString: String = ""
    @Published var transferTotalBytes: Int64 = 0
    @Published var currentTransferFileName: String? = nil

    private var lastBytesSnapshot: Int64 = 0
    private var speedTimer: Timer?

    private var activeReceiveConnection: NWConnection?
    private var activeSendConnection: NWConnection?
    private var activeReceiveFileHandle: FileHandle?
    /// Hidden staging file of the active receive; never the final, user-visible name.
    private var activeReceiveFileURL: URL?
    private var activeReceiveTransferId: String?

    private var listener: NWListener?
    let clientTracker = ActiveClientTracker()
    /// Only a ready listener's actual bound port may be advertised over BLE.
    var readyTcpPort: Int? {
        EndpointAdvertisementPolicy.port(isReady: isListening, boundPort: listener?.port.map { Int($0.rawValue) })
    }

    init() {
        clientTracker.onChange = { [weak self] in
            // Always publish the tracker's current value, never a captured one.
            DispatchQueue.main.async {
                guard let self else { return }
                let active = self.clientTracker.isActive
                if self.hasActiveClient != active {
                    self.hasActiveClient = active
                    CrossivaLog.emit(.clientActive, ("active", .of(active)), ("count", .of(self.clientTracker.activeCount)))
                }
            }
        }
    }

    // MARK: - Start / Stop

    func start() {
        guard listener == nil else {
            return
        }
        // A new listener is a new generation: nothing from a previous one counts as active.
        clientTracker.reset()


        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcpOptions)
        params.allowLocalEndpointReuse = true
        // Explicitly force IPv4 so Android (192.168.x.x) can reach us.
        // NWParameters.tcp defaults to dual-stack but macOS often binds
        // to IPv6 only in practice. Setting ip.version = .v4 on the
        // protocol stack is the reliable way to ensure IPv4 binding.
        if let ip = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ip.version = .v4
        }

        do {
            let tcpListener = try NWListener(using: params) // Binds to any available ephemeral port
            advertiseBonjour(on: tcpListener)
            listener = tcpListener
        } catch {
            if UserDefaults.standard.string(forKey: "sync_mode") != "local" {
                Crashlytics.crashlytics().record(error: error)
            }
            lastError = CrossivaErrors.from(error)
            return
        }

        listener?.stateUpdateHandler = { [weak self, weak currentListener = listener] state in
            DispatchQueue.main.async {
                guard let self, let currentListener, self.listener === currentListener else { return }
                switch state {
                case .ready:
                    self.isListening = currentListener.port != nil
                    self.lastError   = nil
                    if let p = currentListener.port?.rawValue {
                        self.dynamicPort = Int(p)
                        #if DEBUG
                        NSLog("CrossivaEndpoint source=NWListener.ready boundPort=%d", Int(p))
                        #endif
                    }
                    if self.listener?.service != nil {
                    }
                case .failed(let err):
                    self.isListening = false
                    self.lastError   = CrossivaErrors.network(err)
                default:
                    break
                }
            }
        }

        listener?.newConnectionHandler = { [weak self] connection in
            self?.handleConnection(connection)
        }

        listener?.start(queue: queue)
    }

    func stop() {
        listener?.cancel()
        listener = nil
        isListening = false
        dynamicPort = 0
        clientTracker.reset() // cancels tracked connections; hasActiveClient follows via onChange
        hasActiveClient = false
        setupVerified = false
    }

    /// Trust wins over connections: losing trust (revocation, unpair) closes every inbound
    /// connection, fails the active receive and clears the active-client and setup flags.
    func onTrustChanged(_ phase: TrustPhase) {
        guard !phase.isTrusted else { return }
        if let id = activeReceiveTransferId {
            TransferRuntime.inbound.failed(id, phase == .revoked ? .peerRevoked : .peerUntrusted, reason: "trust_lost")
        }
        clientTracker.reset()
        hasActiveClient = false
        setupVerified = false
    }

    /// Handles an incoming small payload transferred directly via BLE.
    func handleDirectBLEPayload(base64Encrypted: String, type: String) {
        guard ClipboardManager.shared.syncToMac else {
            return
        }
        guard let data = Data(base64Encoded: base64Encrypted),
              let decrypted = decryptChunk(data) else {
            return
        }

        let typeCode: UInt8
        switch type {
        case "text": typeCode = 0x01
        case "image": typeCode = 0x02
        case "file": typeCode = 0x03
        default: typeCode = 0x01
        }

        deliver(data: decrypted, typeCode: typeCode, fileName: nil, fileUrl: nil)
    }

    // MARK: - mDNS / Bonjour advertisement

    private let bonjourType = "_crossiva._tcp"

    /// Advertises "_crossiva._tcp." with a TXT record containing the pairingId.
    /// This allows Android to find exactly this Mac (not any other Crossiva Mac on
    /// the same network) by matching the pairingId from the QR code.
    private func advertiseBonjour(on listener: NWListener) {
        let macName = Host.current().localizedName ?? "Crossiva Mac"
        let pairingId = PairingManager.shared.pairingId ?? ""

        var txt = NWTXTRecord()
        txt["v"]         = "1"
        txt["pairingId"] = pairingId
        txt["device"]    = macName

        listener.service = NWListener.Service(
            name:      macName,
            type:      bonjourType,
            domain:    nil,
            txtRecord: txt
        )
    }

    // MARK: - Connection handling

    private func handleConnection(_ connection: NWConnection) {
        print("CrossivaTCP stage=accepted responseExpected=false")
        // A raw accept is tracked (so a reset can close it) but never counts as an active client.
        let tracker = clientTracker
        let token = tracker.accepted(cancel: { connection.cancel() })
        connection.stateUpdateHandler = { state in
            switch state {
            case .cancelled, .failed: tracker.closed(token)
            default: break
            }
        }
        connection.start(queue: queue)
        activeReceiveConnection = connection

        // The 4-byte magic selects the protocol: "CLS2" (authenticated v2) or legacy "CLSY".
        readExact(connection: connection, length: 4) { [weak self] magicData in
            guard let self, let magicData else {
                print("CrossivaTCP stage=magic error=incompleteHeader")
                connection.cancel()
                return
            }
            print("CrossivaTCP stage=magic frameLength=\(magicData.count) v2=\([UInt8](magicData) == TcpFrameProtocol.magic)")
            if [UInt8](magicData) == TcpFrameProtocol.legacyMagic {
                self.handleLegacyFrame(connection: connection)
            } else if [UInt8](magicData) == TcpFrameProtocol.magic {
                self.readAuthenticatedHeader(magic: magicData, connection: connection, token: token)
            } else {
                connection.cancel()
            }
        }
    }

    /// Legacy v1 frames are unauthenticated. The only one still honoured is the no-data
    /// diagnostic ping (type 0x99) from ConnectionDiagnostics, which just posts a UI event.
    /// Every other v1 frame — including the retired plaintext 0x04 — is refused.
    private func handleLegacyFrame(connection: NWConnection) {
        readExact(connection: connection, length: 20) { rest in
            connection.cancel()
            guard let rest, rest.count == 20, [UInt8](rest)[1] == TransferTypeCode.diagnosticPing else {
                // A real v1 transfer from an old phone: refused (never parsed further), user told once.
                WakeupReceiver.notifyLegacyPeerOnce()
                return
            }
            DispatchQueue.main.async {
                NotificationCenter.default.post(name: NSNotification.Name("DiagnosticTCPPingReceived"), object: nil)
            }
        }
    }

    /// Reads and verifies the v2 header. Nothing from the header is trusted, and nothing is
    /// created on disk, until its HMAC, timestamp and session ID have all been checked.
    private func readAuthenticatedHeader(magic magicData: Data, connection: NWConnection, token: ActiveClientTracker.Token) {
        readExact(connection: connection, length: TcpFrameProtocol.fixedPrefixLength - 4) { [weak self] rest in
            guard let self, let rest else { connection.cancel(); return }
            let fixed = magicData + rest
            guard let unverified = try? TcpFrameProtocol.parseFixedPrefix(fixed, expectedDirection: .androidToMac) else {
                print("CrossivaTCP stage=prefix validation=false error=invalidPrefix")
                connection.cancel()
                return
            }
            self.readExact(connection: connection, length: unverified.nameLength + TcpFrameProtocol.macLength) { [weak self] tail in
                guard let self, let tail else { connection.cancel(); return }
                let tailBytes = [UInt8](tail)
                let prefix = fixed + Data(tailBytes[0..<unverified.nameLength])
                let mac = Data(tailBytes[unverified.nameLength...])

                guard let rootKey = self.pairingRootKey() else { print("CrossivaTCP stage=header keyAvailable=false"); connection.cancel(); return }
                let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                let header: TcpFrameHeader
                do {
                    header = try TcpFrameProtocol.verifyHeader(
                        prefix: prefix, mac: mac,
                        authKey: TcpFrameProtocol.authKey(rootKey: rootKey),
                        expectedDirection: .androidToMac, nowMs: nowMs)
                } catch let error as TcpFrameError {
                    print("CrossivaTCP stage=header validation=false error=\(error)")
                    CrossivaLog.emit(.tcpAuthRejected, ("role", .reason("receiver")), ("code", .of(CrossivaErrors.frame(error))))
                    connection.cancel()
                    return
                } catch {
                    print("CrossivaTCP stage=header validation=false error=unknown")
                    connection.cancel()
                    return
                }
                let fingerprint = SHA256.hash(data: header.sessionId).prefix(8).map { String(format: "%02x", $0) }.joined()
                let fresh = self.replayCache.insertIfNew(header.sessionId, nowMs: nowMs)
                print("CrossivaTCP stage=header frameLength=\(prefix.count + mac.count) sessionFingerprint=\(fingerprint) hmacValid=true timestampValid=true replayValid=\(fresh)")
                guard fresh else {
                    CrossivaLog.emit(.tcpAuthRejected, ("role", .reason("receiver")), ("code", .of(CrossivaError.replayRejected)))
                    connection.cancel(); return
                }
                // An ack can never initiate a transfer or authenticate a client on this listener.
                guard header.type != TcpFrameProtocol.typeSetupAck else { connection.cancel(); return }
                CrossivaLog.emit(.tcpAuthOk, ("role", .reason(header.type == TcpFrameProtocol.typeSetupProbe ? "setup_responder" : "receiver")),
                                 ("kind", .of(InboundTransfers.kind(forType: header.type))))
                // Only an authenticated, still-open connection is an active client.
                self.clientTracker.authenticated(token)
                if header.type == TcpFrameProtocol.typeSetupProbe {
                    self.sendSetupAck(for: header, rootKey: rootKey, connection: connection)
                    return
                }
                self.processVerifiedHeader(header, rootKey: rootKey, connection: connection)
            }
        }
    }

    private func sendSetupAck(for probe: TcpFrameHeader, rootKey: SymmetricKey, connection: NWConnection) {
        do {
            let remoteManifest = try CapabilityManifest.parse(probe.fileName)
            let localManifest = CapabilityManifest.local(appVersion:
                Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "dev")
            let negotiated = try CapabilityNegotiator.negotiate(local: localManifest, remote: remoteManifest)
            var setupState = TcpSetupVerificationState()
            try setupState.acceptVerifiedProbe(probe)
            let exchangeListener = listener
            let ack = try TcpFrameProtocol.setupAck(for: probe,
                nowMs: Int64(Date().timeIntervalSince1970 * 1000), manifest: localManifest.canonicalData())
            let frame = try TcpFrameProtocol.encodeHeader(ack, authKey: TcpFrameProtocol.authKey(rootKey: rootKey))
            print("CrossivaTCP stage=setup type=setup_ack frameLength=\(frame.count) writeInitiated=true")
            connection.send(content: frame, completion: .contentProcessed { [weak self] error in
                setupState.finishAckWrite(succeeded: error == nil)
                guard setupState.isVerified else {
                    print("CrossivaTCP stage=setup writeCompleted=false error=transport")
                    connection.cancel()
                    return
                }
                print("CrossivaTCP stage=setup writeCompleted=true validation=true")
                DispatchQueue.main.async {
                    guard let self, let exchangeListener, self.listener === exchangeListener else { return }
                    let manager = PairingManager.shared
                    PeerCapabilityStore.shared.acceptAuthenticated(peerID: manager.pairingId ?? "",
                        remoteAppVersion: remoteManifest.appVersion, value: negotiated)
                    if manager.trustPhase == .trusted {
                        _ = manager.transition(.beginLocalSetup, reason: "authenticated_setup_probe")
                    }
                    guard manager.transition(.verifySetupAck,
                                             reason: "authenticated_setup_ack_written").to == .localReady else {
                        print("CrossivaTCP stage=setup error=illegalTrustTransition")
                        return
                    }
                    self.setupVerified = true
                }
                connection.cancel()
            })
        } catch {
            print("CrossivaTCP stage=setup error=invalidControlFrame")
            connection.cancel()
        }
    }

    private func processVerifiedHeader(_ header: TcpFrameHeader, rootKey: SymmetricKey, connection: NWConnection) {
        guard ClipboardManager.shared.syncToMac else {
            connection.cancel()
            return
        }
        let typeCode = header.type
        let totalSize = header.totalSize

        let isFile = typeCode == TransferTypeCode.file
        let destinationDir: URL?
        if isFile {
            guard let dir = incomingFileDirectory() else {
                connection.cancel()
                return
            }
            destinationDir = dir
        } else {
            destinationDir = nil
        }

        // Validate the (now authenticated) size before anything is created or buffered.
        guard TransferSecurityPolicy.isAcceptableTotalSize(
            totalSize,
            typeCode: typeCode,
            availableCapacity: destinationDir.flatMap { availableCapacity(of: $0) }
        ) else {
            connection.cancel()
            return
        }

        DispatchQueue.main.async {
            self.bytesReceived = 0
            self.transferProgress = 0
            self.transferTotalBytes = totalSize
            self.transferSpeedString = ""
            self.currentTransferFileName = nil
            self.lastBytesSnapshot = 0
            self.startSpeedTimer()
        }

        // Journal only after the header authenticated and passed size policy; metadata only.
        let transferId = TransferRuntime.inbound.begin(peerRef: TransferRuntime.snapshot.peerJournalRef,
                                                       kind: InboundTransfers.kind(forType: typeCode),
                                                       declaredSize: totalSize)
        let rawName = header.fileName.isEmpty ? nil : String(data: header.fileName, encoding: .utf8)
        beginPayload(connection: connection, header: header, rootKey: rootKey, rawFileName: rawName,
                     destinationDir: destinationDir, transferId: transferId)
    }

    /// Opens the destination (files only) and starts reading encrypted chunks.
    /// Files are always created fresh under `destinationDir`; an existing file is never opened.
    private func beginPayload(connection: NWConnection, header: TcpFrameHeader, rootKey: SymmetricKey, rawFileName: String?,
                              destinationDir: URL?, transferId: String) {
        let fileName = TransferSecurityPolicy.sanitizedFileName(rawFileName)
            ?? "Crossiva_\(Int(Date().timeIntervalSince1970))"

        // Files stream into a hidden staging file in the destination directory and are only
        // published (atomic, no-clobber rename) after every chunk authenticated.
        var handle: FileHandle? = nil
        var partialUrl: URL? = nil
        if let destinationDir {
            guard let created = try? TransferSecurityPolicy.createPartialFile(in: destinationDir) else {
                TransferRuntime.inbound.failed(transferId, .ioFailed, reason: "staging_failed")
                connection.cancel()
                return
            }
            handle = created.handle
            partialUrl = created.url
            self.activeReceiveFileHandle = handle
            self.activeReceiveFileURL = partialUrl
        }
        self.activeReceiveTransferId = transferId

        DispatchQueue.main.async { self.currentTransferFileName = fileName }

        let commit = destinationDir.map { (directory: $0, preferredName: fileName) }
        readChunks(connection: connection, header: header, rootKey: rootKey, index: 0, buffer: Data(), fileName: fileName,
                   fileHandle: handle, fileUrl: partialUrl, accumulatedReceived: 0, transferId: transferId, commit: commit,
                   writeFailed: WriteFailureFlag())
    }

    /// Set from the disk-write queue if any staged write throws (for example, disk full).
    private final class WriteFailureFlag: @unchecked Sendable {
        private let lock = NSLock(); private var failed = false
        func set() { lock.lock(); failed = true; lock.unlock() }
        var value: Bool { lock.lock(); defer { lock.unlock() }; return failed }
    }

    /// Where received files are saved: the user's preferred location, else ~/Downloads.
    private func incomingFileDirectory() -> URL? {
        let prefPath = UserDefaults.standard.string(forKey: "PreferredFileStorageLocation") ?? ""
        if !prefPath.isEmpty {
            return URL(fileURLWithPath: prefPath, isDirectory: true)
        }
        return FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
    }

    /// Free space on the volume holding `directory`, or nil if it cannot be determined.
    private func availableCapacity(of directory: URL) -> Int64? {
        let values = try? directory.resourceValues(forKeys: [
            .volumeAvailableCapacityForImportantUsageKey,
            .volumeAvailableCapacityKey
        ])
        let important = values?.volumeAvailableCapacityForImportantUsage ?? 0
        let plain = Int64(values?.volumeAvailableCapacity ?? 0)
        let best = max(important, plain)
        // Some volumes report 0 when the value is unavailable; treat that as unknown.
        return best > 0 ? best : nil
    }

    /// The pairing key used for chunk encryption and as the HKDF root for header auth.
    private func pairingRootKey() -> SymmetricKey? {
        guard let hexKey = KeychainHelper.getEncryptionKey(),
              hexKey.count == 64,
              let keyData = hexKey.hexToData() else { return nil }
        return SymmetricKey(data: keyData)
    }

    /// Reads chunk `index`. Its sealed length must be exactly what the authenticated header
    /// implies, and it must open under AAD bound to this session, type, size and index.
    private func readChunks(
        connection:          NWConnection,
        header:              TcpFrameHeader,
        rootKey:             SymmetricKey,
        index:               UInt32,
        buffer:              Data,
        fileName:            String?,
        fileHandle:          FileHandle?,
        fileUrl:             URL?,
        accumulatedReceived: Int64,
        transferId:          String,
        commit:              (directory: URL, preferredName: String)?,
        writeFailed:         WriteFailureFlag
    ) {
        let totalSize = header.totalSize
        let typeCode = header.type

        func fail(_ failure: CrossivaError) {
            connection.cancel()
            fileHandle?.closeFile()
            if let fileUrl { try? FileManager.default.removeItem(at: fileUrl) }
            self.activeReceiveFileHandle = nil
            self.activeReceiveFileURL = nil
            if self.activeReceiveTransferId == transferId { self.activeReceiveTransferId = nil }
            TransferRuntime.inbound.failed(transferId, failure)
        }

        // Read 4-byte chunk length prefix
        readExact(connection: connection, length: 4) { [weak self] lenData in
            guard let self = self else { return }
            guard let lenData = lenData else { fail(.interrupted); return }
            guard let expectedLen = try? TcpFrameProtocol.expectedSealedLength(header, index: index),
                  Int(lenData.readUInt32BE(at: 0)) == expectedLen else {
                fail(.integrityFailed)
                return
            }

            self.readExact(connection: connection, length: expectedLen) { [weak self] chunkData in
                guard let self = self else { return }
                guard let chunkData else { fail(.interrupted); return }
                guard let decrypted = try? TcpFrameProtocol.openChunk(chunkData, key: rootKey, header: header, index: index) else {
                    fail(.integrityFailed)
                    return
                }
                guard !writeFailed.value else { fail(.ioFailed); return }

                var accumulated = buffer
                var bytesToCount = 0
                if let handle = fileHandle {
                    guard self.activeReceiveFileHandle != nil else { return } // Cancelled mid-read

                    // Decouple disk write from network read
                    self.diskWriteSemaphore.wait()
                    self.diskWriteQueue.async {
                        defer { self.diskWriteSemaphore.signal() }
                        do { try handle.write(contentsOf: decrypted) } catch { writeFailed.set() }
                    }
                    bytesToCount = decrypted.count
                } else {
                    accumulated.append(decrypted)
                }

                // Counts plaintext only; equals totalSize exactly after the last chunk.
                let received = fileHandle != nil ? accumulatedReceived + Int64(bytesToCount) : Int64(accumulated.count)
                TransferRuntime.inbound.progress(transferId, bytes: received)
                DispatchQueue.main.async {
                    self.bytesReceived = received
                    self.transferProgress = totalSize > 0
                        ? Double(received) / Double(totalSize)
                        : 1.0
                }

                if received >= totalSize {
                    // All chunks received and authenticated. Runs after every queued disk write.
                    self.diskWriteQueue.async {
                        let inbound = TransferRuntime.inbound
                        guard inbound.verified(transferId, received: received, declared: totalSize) else {
                            fail(.interrupted); return
                        }
                        guard let commit, let fileHandle, let fileUrl else {
                            self.deliver(data: accumulated, typeCode: typeCode, fileName: fileName, fileUrl: nil)
                            inbound.completed(transferId)
                            return
                        }
                        // Durable bytes, then atomic no-clobber publish under the final name.
                        guard !writeFailed.value, (try? fileHandle.synchronize()) != nil else { fail(.ioFailed); return }
                        fileHandle.closeFile()
                        inbound.committing(transferId)
                        do {
                            let finalUrl = try TransferSecurityPolicy.commitPartialFile(
                                fileUrl, in: commit.directory, preferredName: commit.preferredName)
                            inbound.completed(transferId)
                            self.deliver(data: Data(), typeCode: typeCode, fileName: finalUrl.lastPathComponent, fileUrl: finalUrl)
                        } catch {
                            try? FileManager.default.removeItem(at: fileUrl)
                            inbound.failed(transferId, .ioFailed, reason: "commit_failed")
                        }
                        DispatchQueue.main.async {
                            self.activeReceiveFileHandle = nil
                            self.activeReceiveFileURL = nil
                            if self.activeReceiveTransferId == transferId { self.activeReceiveTransferId = nil }
                        }
                    }
                } else {
                    // More chunks to read
                    self.readChunks(
                        connection:          connection,
                        header:              header,
                        rootKey:             rootKey,
                        index:               index + 1,
                        buffer:              accumulated,
                        fileName:            fileName,
                        fileHandle:          fileHandle,
                        fileUrl:             fileUrl,
                        accumulatedReceived: received,
                        transferId:          transferId,
                        commit:              commit,
                        writeFailed:         writeFailed
                    )
                }
            }
        }
    }

    // MARK: - Decryption

    private func decryptChunk(_ data: Data) -> Data? {
        guard let hexKey = KeychainHelper.getEncryptionKey(),
              hexKey.count == 64,
              let keyData = hexKey.hexToData() else {
            return nil
        }

        guard data.count > 12 else { return nil }

        let ivData         = data.prefix(12)
        let ciphertextData = data.dropFirst(12)

        do {
            let key       = SymmetricKey(data: keyData)
            let sealed    = try AES.GCM.SealedBox(combined: ivData + ciphertextData)
            let plaintext = try AES.GCM.open(sealed, using: key)
            return plaintext
        } catch _ {
            return nil
        }
    }

    // MARK: - Clipboard delivery

    private func deliver(data: Data, typeCode: UInt8, fileName: String?, fileUrl: URL?) {
        DispatchQueue.main.async {
            let pasteboard = NSPasteboard.general
            pasteboard.clearContents()

            var historyContent: String? = nil

            switch typeCode {
            case 0x01: // text
                if let text = String(data: data, encoding: .utf8) {
                    pasteboard.setString(text, forType: .string)
                    historyContent = text

                    // If the received text looks like a standalone OTP (4–8 digits),
                    // fire the OTP bubble — covers local-synced OTPs (BLE/TCP route)
                    // that never go through Firestore and thus bypass OTPNotificationManager.
                    let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
                    if trimmed.range(of: #"^\d{4,8}$"#, options: .regularExpression) != nil {
                        OTPNotificationManager.shared.triggerBubble(otpCode: trimmed)
                    }
                }
            case 0x02: // image
                if let image = NSImage(data: data) {
                    pasteboard.writeObjects([image])
                    historyContent = "Image received"
                }
            case 0x03: // file — saved to Downloads
                if let url = fileUrl {
                    historyContent = url.lastPathComponent

                    let content = UNMutableNotificationContent()
                    content.title = "File Received"
                    content.body = "\(url.lastPathComponent) saved to Downloads"
                    content.userInfo = ["type": "file", "path": url.path]
                    content.sound = .default
                    let request = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
                    UNUserNotificationCenter.current().add(request)
                }
            default:
                if let text = String(data: data, encoding: .utf8) {
                    pasteboard.setString(text, forType: .string)
                    historyContent = text
                }
            }

            if let content = historyContent {
                let deviceName = PairingManager.shared.pairedDeviceName
                let isImage = (typeCode == 0x02)
                let isFile = (typeCode == 0x03)
                let newItem = ClipboardItem(
                    content: content,
                    timestamp: Date(),
                    deviceName: deviceName,
                    direction: .received,
                    isImage: isImage,
                    isFile: isFile,
                    filePath: isFile ? fileUrl?.path : nil
                )
                ClipboardManager.shared.history.insert(newItem, at: 0)
                ClipboardManager.shared.ignoreNextChange = true
                ClipboardManager.shared.lastCopiedText = (typeCode == 0x01 || typeCode == 0x03) ? content : ""
            }

            self.transferProgress = 1.0
            self.currentTransferFileName = nil
            self.stopSpeedTimer()
            UserDefaults.standard.set(false, forKey: "UltraFastTransfer")
            // Also reset send-side state if this was a receive-complete call
            // (send-side cleaned up in finishAndroidFileSend)
        }
    }

    // MARK: - Speed Timer

    private func startSpeedTimer() {
        stopSpeedTimer()
        lastBytesSnapshot = 0
        speedTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            guard let self else { return }
            let current = self.bytesReceived
            let delta = current - self.lastBytesSnapshot
            self.lastBytesSnapshot = current
            let mbps = Double(delta) / 1_048_576.0
            DispatchQueue.main.async {
                if mbps > 0.01 {
                    self.transferSpeedString = String(format: "%.1f MB/s", mbps)
                } else {
                    self.transferSpeedString = ""
                }
            }
        }
    }

    private func stopSpeedTimer() {
        speedTimer?.invalidate()
        speedTimer = nil
        transferSpeedString = ""
    }

    // MARK: - Manual Cancellation

    func cancelReceive() {
        activeReceiveConnection?.cancel()
        activeReceiveConnection = nil

        activeReceiveFileHandle?.closeFile()
        activeReceiveFileHandle = nil
        if let url = activeReceiveFileURL {
            try? FileManager.default.removeItem(at: url)
            activeReceiveFileURL = nil
        }
        if let id = activeReceiveTransferId {
            TransferRuntime.inbound.cancelled(id)
            activeReceiveTransferId = nil
        }

        DispatchQueue.main.async {
            self.transferProgress = 0
            self.bytesReceived = 0
            self.currentTransferFileName = nil
        }
    }

    func cancelSend() {
        CrossivaTransfers.shared.cancelActiveOutbound()
        activeSendConnection?.cancel()
        DispatchQueue.main.async {
            self.isSendingFile = false
            self.sendFileProgress = 0
            self.currentTransferFileName = nil
        }
    }

    // MARK: - Outbound Sending (Mac -> Android)
    //
    // Application code never orchestrates sends here. `sendFiles` and clipboard sync hand items to
    // `PeerTransportCoordinator` (via `CrossivaTransfers`), which uses BLE only for control
    // (ping / text_incoming / file_incoming / tcp_ready) and authenticated TCP v2 as the only data
    // plane. `streamToAndroid` below is the coordinator's TCP v2 sender.

    /// Sends files to the paired phone through the transfer coordinator.
    func sendFiles(urls: [URL]) {
        let files = urls.filter { !$0.hasDirectoryPath }
        guard !files.isEmpty else { return }
        CrossivaTransfers.shared.sendFiles(files)
    }

    func sendFileToAndroid(url: URL) { sendFiles(urls: [url]) }

    /// Alias kept for backwards compatibility with MenuBarView and other callers.
    func sendFile(url: URL) { sendFiles(urls: [url]) }

    /// Plaintext source for one authenticated transfer: a file on disk or bytes held in memory
    /// (clipboard text/OTP/images are never written to disk for sending).
    nonisolated final class ChunkSource: @unchecked Sendable {
        private let handle: FileHandle?
        private var data: Data
        private var offset = 0
        init(handle: FileHandle) { self.handle = handle; self.data = Data() }
        init(data: Data) { self.handle = nil; self.data = data }
        func read(upToCount count: Int) -> Data {
            if let handle { return (try? handle.read(upToCount: count)) ?? Data() }
            let end = min(offset + count, data.count)
            defer { offset = end }
            return data.subdata(in: offset..<end)
        }
        func close() { handle?.closeFile(); data = Data() }
    }

    enum StreamError: Error { case encryptionFailed, sourceSizeMismatch, connectTimeout, cancelled, transport(NWError) }

    /// One authenticated TCP v2 transfer to the phone's per-transfer listener. `onPayloadStarted`
    /// runs once the connection is ready and immediately before the authenticated header (and
    /// any payload byte) is written; it may throw to abort. `completion` is called exactly once.
    func streamToAndroid(source: ChunkSource, totalSize: Int64, typeCode: UInt8, fileName: String?, chunkSize: Int,
                         ip: String, port: Int, onPayloadStarted: @escaping () throws -> Void,
                         onProgress: @escaping (Int64) -> Void, completion: @escaping (Error?) -> Void) {
        let once = CompletionOnce(completion)
        guard let hexKey = KeychainHelper.getEncryptionKey(), let keyData = hexKey.hexToData(),
              let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)) else {
            source.close(); once.call(StreamError.encryptionFailed); return
        }
        let key = SymmetricKey(data: keyData)
        let header = TcpFrameHeader(type: typeCode, direction: .macToAndroid, totalSize: totalSize, chunkSize: chunkSize,
                                    timestampMs: Int64(Date().timeIntervalSince1970 * 1000),
                                    sessionId: TcpFrameProtocol.newSessionId(), fileName: Data((fileName ?? "").utf8))
        guard let headerBytes = try? TcpFrameProtocol.encodeHeader(header, authKey: TcpFrameProtocol.authKey(rootKey: key)) else {
            source.close(); once.call(StreamError.encryptionFailed); return
        }

        let tcpOptions = NWProtocolTCP.Options()
        tcpOptions.noDelay = true
        let connection = NWConnection(host: NWEndpoint.Host(ip), port: nwPort, using: NWParameters(tls: nil, tcp: tcpOptions))
        activeSendConnection = connection
        let finish: (Error?) -> Void = { [weak self] error in
            source.close()
            connection.cancel()
            DispatchQueue.main.async {
                if self?.activeSendConnection === connection { self?.activeSendConnection = nil }
                self?.isSendingFile = false
                self?.sendFileProgress = error == nil ? 1.0 : 0.0
                self?.currentTransferFileName = nil
                self?.transferSpeedString = ""
            }
            once.call(error)
        }
        DispatchQueue.main.async {
            self.isSendingFile = true
            self.sendFileProgress = 0
            self.transferTotalBytes = totalSize
            self.currentTransferFileName = typeCode == TransferTypeCode.file ? fileName : nil
        }

        let startTime = Date()
        connection.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                do { try onPayloadStarted() } catch { finish(error); return }
                connection.send(content: headerBytes, completion: .contentProcessed { [weak self] error in
                    guard let self else { return }
                    if let error { finish(StreamError.transport(error)); return }
                    self.sendNextChunk(connection: connection, source: source, key: key, header: header, index: 0,
                                       totalSent: 0, startTime: startTime, onProgress: onProgress, finish: finish)
                })
            case .failed(let error):
                finish(StreamError.transport(error))
            case .cancelled:
                finish(StreamError.cancelled)
            default:
                break
            }
        }
        connection.start(queue: queue)
        // Connect timeout only: a large transfer that is already streaming is never cut off.
        queue.asyncAfter(deadline: .now() + 10) {
            if connection.state != .ready && !once.called { finish(StreamError.connectTimeout) }
        }
    }

    /// Cancels the in-flight Mac → phone TCP connection (used by coordinator cancellation).
    func cancelActiveSend() {
        activeSendConnection?.cancel()
    }

    private final class CompletionOnce: @unchecked Sendable {
        private let lock = NSLock(); private var done = false; private let body: (Error?) -> Void
        init(_ body: @escaping (Error?) -> Void) { self.body = body }
        var called: Bool { lock.lock(); defer { lock.unlock() }; return done }
        func call(_ error: Error?) {
            lock.lock(); let first = !done; done = true; lock.unlock()
            if first { body(error) }
        }
    }

    /// Reads chunk `index` (exactly the length the header implies), seals it with AAD bound to
    /// the session, and sends it. If the source is shorter or longer than declared, the transfer
    /// fails before its final chunk, so the receiver never completes with a wrong file.
    private func sendNextChunk(connection: NWConnection, source: ChunkSource, key: SymmetricKey, header: TcpFrameHeader,
                               index: UInt32, totalSent: Int64, startTime: Date,
                               onProgress: @escaping (Int64) -> Void, finish: @escaping (Error?) -> Void) {
        let fileSize = header.totalSize
        func sourceHasMoreBytes() -> Bool { !source.read(upToCount: 1).isEmpty }

        guard let expectedLength = TcpFrameProtocol.plainLength(header, index: index) else {
            finish((index == 0 && sourceHasMoreBytes()) ? StreamError.sourceSizeMismatch : nil)
            return
        }
        let rawChunk = source.read(upToCount: expectedLength)
        let isLast = Int64(index) + 1 == TcpFrameProtocol.chunkCount(header)
        guard rawChunk.count == expectedLength, !(isLast && sourceHasMoreBytes()) else {
            finish(StreamError.sourceSizeMismatch); return
        }
        guard let packet = try? TcpFrameProtocol.sealChunk(rawChunk, key: key, header: header, index: index) else {
            finish(StreamError.encryptionFailed); return
        }
        let newTotalSent = totalSent + Int64(rawChunk.count)
        let elapsed = max(Date().timeIntervalSince(startTime), 0.001)
        let mbps = Double(newTotalSent) / elapsed / 1_048_576.0
        DispatchQueue.main.async {
            self.sendFileProgress = Double(newTotalSent) / Double(max(fileSize, 1))
            self.transferSpeedString = mbps > 0.01 ? String(format: "%.1f MB/s", mbps) : ""
        }
        connection.send(content: packet, completion: .contentProcessed { [weak self] error in
            guard let self else { return }
            if let error { finish(StreamError.transport(error)); return }
            onProgress(newTotalSent)
            self.sendNextChunk(connection: connection, source: source, key: key, header: header, index: index + 1,
                               totalSent: newTotalSent, startTime: startTime, onProgress: onProgress, finish: finish)
        })
    }

    // MARK: - File Receive (unchanged)

    private func saveFileToDisk(data: Data, fileName: String?) {
        // Intentionally left blank as file saving is now incremental in readChunks
    }

    // MARK: - Low-level read helpers

    /// Reads exactly [length] bytes, calling [completion] on success or nil on failure.
    private func readExact(
        connection: NWConnection,
        length:     Int,
        completion: @escaping (Data?) -> Void
    ) {
        connection.receive(
            minimumIncompleteLength: length,
            maximumLength:           length
        ) { data, _, isDone, error in
            if error != nil {
                print("CrossivaTCP stage=receive requestedLength=\(length) receivedLength=\(data?.count ?? 0) error=transport")
                completion(nil)
                return
            }
            guard let data, data.count == length else {
                print("CrossivaTCP stage=receive requestedLength=\(length) receivedLength=\(data?.count ?? 0) error=incomplete")
                completion(nil)
                return
            }
            completion(data)
        }
    }
}

// MARK: - Data helpers

private extension Data {
    func readUInt32BE(at offset: Int) -> UInt32 {
        let slice = self[offset ..< offset + 4]
        return slice.reversed().enumerated().reduce(0) { acc, pair in
            acc | (UInt32(pair.element) << (pair.offset * 8))
        }
    }
}

private extension String {
    func hexToData() -> Data? {
        let clean = self.lowercased()
        guard clean.count % 2 == 0 else { return nil }
        var data = Data(capacity: clean.count / 2)
        var idx = clean.startIndex
        while idx < clean.endIndex {
            let nextIdx = clean.index(idx, offsetBy: 2)
            guard let byte = UInt8(clean[idx ..< nextIdx], radix: 16) else { return nil }
            data.append(byte)
            idx = nextIdx
        }
        return data
    }
}
