import Foundation
import Network
import CryptoKit

// Domain error model, safe observability and active-client tracking. Asserted against the shared
// fixture protocol/crossiva-errors-v1.json (also used by the Kotlin tests and the Functions).

private func errorFixture() -> [String: Any] {
    let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().appendingPathComponent("protocol/crossiva-errors-v1.json")
    return try! JSONSerialization.jsonObject(with: Data(contentsOf: path)) as! [String: Any]
}

private func code(_ name: String) -> CrossivaError { CrossivaError.from(code: name)! }

func runErrorModelTests() {
    let fx = errorFixture()
    let errors = fx["errors"] as! [String: [String: Any]]
    let mappings = fx["mappings"] as! [String: Any]
    func table(_ name: String) -> [String: String] { (mappings[name] as! [String: Any]).compactMapValues { $0 as? String } }

    // ── Codes and attributes ──
    check(Set(errors.keys) == Set(CrossivaError.allCases.map(\.code)), "error codes match fixture")
    for e in CrossivaError.allCases {
        let o = errors[e.code]!
        check(o["domain"] as? String == e.domain.rawValue, "domain \(e.code)")
        check(o["retryable"] as? Bool == e.retryable, "retryable \(e.code)")
        check(o["severity"] as? String == e.severity.rawValue, "severity \(e.code)")
        check(o["category"] as? String == e.category.rawValue, "category \(e.code)")
        check(o["recovery"] as? String == e.recovery.rawValue, "recovery \(e.code)")
    }
    check(Set(fx["domains"] as! [String]) == Set(ErrorDomain.allCases.map(\.rawValue)), "domains match")
    check(Set(fx["severities"] as! [String]) == Set(ErrorSeverity.allCases.map(\.rawValue)), "severities match")
    check(Set(fx["categories"] as! [String]) == Set(UserCategory.allCases.map(\.rawValue)), "categories match")
    check(Set(fx["recoveries"] as! [String]) == Set(RecoveryAction.allCases.map(\.rawValue)), "recoveries match")
    check(Set(fx["journalFailureCodes"] as! [String]) == Set(CrossivaError.allCases.map(\.code)).subtracting(["duplicate_suppressed"]),
          "journal failure codes exclude duplicate_suppressed")

    // ── Retired codes decode to their successor ──
    for (old, successor) in fx["retiredCodes"] as! [String: String] {
        check(CrossivaError.from(code: old) == code(successor), "retired \(old) decodes")
        check(CrossivaError(rawValue: old) == nil, "retired \(old) is never written")
    }
    let legacyRow = #"{"transferId":"0f0e0d0c-aaaa","peerRef":"00","direction":"outbound","contentKind":"text","declaredSize":1,"transport":"none","state":"failed","createdAt":1,"updatedAt":2,"retryCount":0,"failureCode":"transient_disconnect","integrityVerified":false,"resumeSupported":false,"payloadStarted":false,"bytesTransferred":0}"#
    check((try? JSONDecoder().decode(TransferRecord.self, from: Data(legacyRow.utf8)))?.failureCode == .connectionClosed,
          "journal row with a retired code decodes to its successor")
    check((try? JSONDecoder().decode(TransferRecord.self, from: Data(legacyRow.replacingOccurrences(of: "transient_disconnect", with: "made_up").utf8))) == nil,
          "unknown failure code is rejected, not trusted")

    // ── Retryability ──
    let retryable: Set<CrossivaError> = [.notNegotiated, .peerUnreachable, .wakeFailed, .connectionTimeout, .connectionClosed, .cloudUnavailable]
    check(Set(CrossivaError.allCases.filter(\.retryable)) == retryable, "retryable set is exact")
    let policy = RetryPolicy()
    for e in CrossivaError.allCases {
        check(policy.shouldRetry(e, attemptsMade: 1, payloadStarted: false) == e.retryable, "retry policy follows \(e.code)")
        check(!policy.shouldRetry(e, attemptsMade: 1, payloadStarted: true), "never retried after payload: \(e.code)")
        if e.category == .security || e.severity == .critical { check(!e.retryable, "security error never retryable: \(e.code)") }
        let copy = CrossivaErrorCopy.message(e)
        check(!copy.isEmpty && !copy.contains("_") && !copy.contains("Error"), "safe user copy for \(e.code)")
    }

    // ── TCP v2 frame errors (Swift cases) ──
    let frame = table("frame")
    let swiftFrames: [(String, TcpFrameError)] = [("legacyProtocol", .legacyProtocol), ("badMagic", .badMagic), ("malformedHeader", .malformedHeader),
        ("unsupportedVersion", .unsupportedVersion), ("unknownType", .unknownType), ("wrongDirection", .wrongDirection), ("badReserved", .badReserved),
        ("invalidTotalSize", .invalidTotalSize), ("invalidChunkSize", .invalidChunkSize), ("invalidNameLength", .invalidNameLength),
        ("invalidSessionId", .invalidSessionId), ("badMac", .badMac), ("staleTimestamp", .staleTimestamp), ("replayed", .replayed),
        ("chunkLengthMismatch", .chunkLengthMismatch), ("chunkIndexOutOfRange", .chunkIndexOutOfRange),
        ("invalidControlFrame", .invalidControlFrame), ("chunkAuthenticationFailed", .chunkAuthenticationFailed)]
    for (name, e) in swiftFrames {
        check(frame[name].map(code) == CrossivaErrors.frame(e), "frame \(name)")
        check(frame[name].map(code) == CrossivaErrors.from(e), "frame via from() \(name)")
        check(InboundTransfers.failure(for: e) == CrossivaErrors.frame(e), "inbound frame \(name)")
    }

    // ── BLE envelope errors ──
    let ble = table("ble").merging(table("bleMacOnly")) { a, _ in a }
    let swiftBle: [(String, BleControlError)] = [("badMagic", .badMagic), ("unsupportedVersion", .unsupportedVersion),
        ("malformedEnvelope", .malformedEnvelope), ("unknownType", .unknownType), ("wrongDirection", .wrongDirection),
        ("badReserved", .badReserved), ("invalidLength", .invalidLength), ("invalidMessageId", .invalidMessageId), ("badMac", .badMac),
        ("staleTimestamp", .staleTimestamp), ("replayed", .replayed), ("malformedPayload", .malformedPayload),
        ("unexpectedField", .unexpectedField), ("missingField", .missingField), ("invalidValue", .invalidValue),
        ("uncorrelatedResponse", .uncorrelatedResponse), ("unexpectedType", .unexpectedType), ("notPaired", .notPaired)]
    check(Set(swiftBle.map(\.0)) == Set(ble.keys), "every BLE error is in the fixture")
    for (name, e) in swiftBle { check(ble[name].map(code) == CrossivaErrors.from(e), "ble \(name)") }

    // ── Setup outcomes ──
    let setup = table("setupOutcome")
    for (name, outcome) in [("verified", AuthOutcome.verified), ("unreachable", .unreachable), ("unverified", .unverified),
                            ("incompatible", .incompatible)] {
        check(setup[name].map(code) == CrossivaErrors.setup(outcome), "setup \(name)")
    }

    // ── POSIX / Network.framework / sockets ──
    let names: [String: POSIXErrorCode] = ["ECONNREFUSED": .ECONNREFUSED, "EHOSTUNREACH": .EHOSTUNREACH, "ENETUNREACH": .ENETUNREACH,
        "EHOSTDOWN": .EHOSTDOWN, "ENETDOWN": .ENETDOWN, "EADDRNOTAVAIL": .EADDRNOTAVAIL, "ETIMEDOUT": .ETIMEDOUT,
        "ECONNRESET": .ECONNRESET, "EPIPE": .EPIPE, "ENOTCONN": .ENOTCONN, "ECONNABORTED": .ECONNABORTED, "ECANCELED": .ECANCELED,
        "ENOSPC": .ENOSPC, "EDQUOT": .EDQUOT, "EACCES": .EACCES, "EPERM": .EPERM, "EROFS": .EROFS, "EIO": .EIO,
        "ENOENT": .ENOENT, "EEXIST": .EEXIST, "EFBIG": .EFBIG]
    let posix = table("posix")
    check(Set(posix.keys) == Set(names.keys), "posix table covers the fixture")
    for (name, c) in names {
        let expected = posix[name].map(code)
        check(CrossivaErrors.posix(c) == expected, "posix \(name)")
        check(CrossivaErrors.from(NWError.posix(c)) == expected, "NWError.posix \(name)")
        check(CrossivaErrors.from(POSIXError(c)) == expected, "POSIXError \(name)")
        check(CrossivaErrors.from(NSError(domain: NSPOSIXErrorDomain, code: Int(c.rawValue))) == expected, "NSPOSIXErrorDomain \(name)")
    }
    let socket = table("socket")
    let nativeSocket: [String: Error] = ["refused": NWError.posix(.ECONNREFUSED), "noRoute": NWError.posix(.EHOSTUNREACH),
        "unknownHost": NWError.dns(DNSServiceErrorType(kDNSServiceErr_NoSuchRecord)), "timeout": NWError.posix(.ETIMEDOUT),
        "reset": NWError.posix(.ECONNRESET), "endOfStream": NWError.posix(.EPIPE), "closed": NWError.posix(.ENOTCONN),
        "cancelled": CancellationError()]
    check(Set(socket.keys) == Set(nativeSocket.keys), "socket conditions covered")
    for (name, e) in nativeSocket { check(socket[name].map(code) == CrossivaErrors.from(e), "socket \(name)") }
    check(CrossivaErrors.from(NWError.tls(errSSLBadCert)) == .authenticationFailed, "TLS failure is authentication")

    // ── Files, crypto ──
    let file = table("file")
    let nativeFile: [String: Error] = ["notFound": CocoaError(.fileNoSuchFile), "permissionDenied": CocoaError(.fileReadNoPermission),
        "noSpace": CocoaError(.fileWriteOutOfSpace), "readOnly": CocoaError(.fileWriteVolumeReadOnly),
        "exists": CocoaError(.fileWriteFileExists), "securityDenied": CocoaError(.fileWriteNoPermission)]
    check(Set(file.keys) == Set(nativeFile.keys), "file conditions covered")
    for (name, e) in nativeFile { check(file[name].map(code) == CrossivaErrors.from(e), "file \(name)") }
    let crypto = table("crypto")
    check(crypto["badTag"].map(code) == CrossivaErrors.from(CryptoKitError.authenticationFailure), "crypto bad tag")
    check(crypto["invalidKey"].map(code) == CrossivaErrors.from(CryptoKitError.incorrectKeySize), "crypto invalid key")
    check(crypto["malformedKey"].map(code) == CrossivaErrors.from(CryptoKitError.incorrectParameterSize), "crypto malformed key")

    // ── Firebase (NSError domains; the SDK is not linked into these checks) ──
    let firestore = (mappings["firestore"] as! [String: Any])
    for (number, name) in mappings["firestoreGrpcNumbers"] as! [String: String] {
        let expected = (firestore[name] as? String).map(code)
        check(CrossivaErrors.firestore(grpc: Int(number)!) == expected, "firestore \(name)")
        check(CrossivaErrors.from(NSError(domain: "FIRFirestoreErrorDomain", code: Int(number)!)) == expected, "firestore NSError \(name)")
    }
    check(CrossivaErrors.firestore(grpc: 0) == nil, "firestore OK is not an error")
    let auth = table("firebaseAuth")
    for (number, condition) in mappings["firebaseAuthMacCodes"] as! [String: String] {
        check(CrossivaErrors.from(NSError(domain: "FIRAuthErrorDomain", code: Int(number)!)) == auth[condition].map(code), "auth \(condition)")
    }
    let region = table("region")
    for e in CloudRegionError.allCases { check(region[e.rawValue].map(code) == CrossivaErrors.from(e), "region \(e.rawValue)") }
    check(CrossivaErrors.from(NSError(domain: NSURLErrorDomain, code: NSURLErrorNotConnectedToInternet)) == .cloudUnavailable, "offline cloud")

    // ── Containment ──
    for e in CrossivaError.allCases { check(CrossivaErrors.from(e) == e, "domain error passes through \(e.code)") }
    struct Mystery: Error { let secret = "SECRET" }
    check(CrossivaErrors.from(Mystery()) == .unknown, "unknown errors are contained")
    check(CrossivaErrors.detail(Mystery()) == "Mystery", "detail is the type name only")
    check(CrossivaErrors.from(NSError(domain: "FIRFirestoreErrorDomain", code: 7)) == .cloudPermissionDenied, "permission denied")
    check(CrossivaErrors.from(NSError(domain: NSPOSIXErrorDomain, code: 7)) != .cloudPermissionDenied,
          "another domain's code 7 is never a cloud permission error")
}

// MARK: - Safe logging

func runSafeLoggingTests() {
    let clipboard = "SECRET-CLIPBOARD-correct horse battery staple"
    let otp = "482913"
    let fileName = "Tax-Return-SECRET-2025.pdf"
    let peerID = "pairing-SECRET-7f3a9c"
    let key = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
    let fcmToken = "fcm-SECRET-token:APA91bHun4MxP5egoKMwt2KZFBaFUH"
    let uid = "uid-SECRET-Q2xpcHN5bmM"
    let secrets = [clipboard, "correct horse", otp, fileName, "Tax-Return", peerID, key, String(key.prefix(16)), fcmToken, "APA91", uid, "SECRET"]
    let structure = try! NSRegularExpression(pattern: #"^[A-Z_]+( [a-z][a-zA-Z0-9]*=[^ ]+)*$"#)
    func assertSafe(_ lines: [String], _ label: String) {
        check(!lines.isEmpty, "\(label): produced log lines")
        for line in lines {
            for secret in secrets where line.range(of: secret, options: .caseInsensitive) != nil {
                check(false, "\(label): leaked \(secret) in \(line)")
            }
            check(structure.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)) != nil, "\(label): structured line \(line)")
        }
    }

    check(SafeValue.reason(clipboard).description == "redacted", "free text reason redacted")
    check(SafeValue.reason(otp).description == "redacted", "numeric reason redacted")
    check(SafeValue.reason(fileName).description == "redacted", "file name redacted")
    check(SafeValue.id(peerID).description == "invalid", "non-hex id refused")
    check(SafeValue.id(key).description.count == 8, "hex value is truncated, never whole")
    check(CrossivaLog.line(.transferState, [("id", .of(1)), ("bad key", .of(true)), (clipboard, .of(false))]) == "TRANSFER_STATE id=1",
          "invalid keys dropped")

    // Coordinator lifecycle with secret-laden inputs and errors.
    let sim = TransferSim()
    let peer = PeerRef(peerID: peerID)
    sim.caps[peerID] = sim.caps[TransferSim.peer.peerID]
    let tmp = makeTempDir().appendingPathComponent(fileName)
    try? Data(count: 10).write(to: tmp)
    for item in [OutgoingItem.text(clipboard), .otp(otp), .file(url: tmp, name: fileName, size: 10)] {
        let ticket = sim.coordinator.send(item, to: peer)
        check(sim.finish(ticket.transferId)?.state == .completed, "secret item completes")
    }
    _ = sim.coordinator.send(.text(clipboard), to: peer) // duplicate
    sim.sendScript = [{ _ in throw NSError(domain: NSPOSIXErrorDomain, code: Int(POSIXErrorCode.ECONNRESET.rawValue),
                                           userInfo: [NSLocalizedDescriptionKey: "\(clipboard) \(key)"]) },
                      { _ in throw NSError(domain: NSPOSIXErrorDomain, code: Int(POSIXErrorCode.ECONNRESET.rawValue),
                                           userInfo: [NSLocalizedDescriptionKey: fcmToken]) },
                      { _ in throw NSError(domain: NSPOSIXErrorDomain, code: Int(POSIXErrorCode.ECONNRESET.rawValue),
                                           userInfo: [NSLocalizedDescriptionKey: uid]) }]
    let failed = sim.coordinator.send(.text(clipboard + " 2"), to: peer)
    let failedRecord = sim.finish(failed.transferId)
    check(failedRecord?.failureCode == .connectionClosed && failedRecord?.retryCount == 2, "raw platform errors are mapped and retried")
    struct Leaky: Error { let message: String }
    sim.sendScript = [{ _ in throw Leaky(message: "\(otp) \(fileName)") }]
    let unknown = sim.coordinator.send(.otp(otp + "9"), to: peer)
    check(sim.finish(unknown.transferId)?.failureCode == .unknown, "unexpected error contained as unknown")
    sim.setPhase(.revoked)
    sim.coordinator.onTrustChanged(.revoked)
    sim.journal.reconcileAfterRestart()
    let lines = sim.logs
    assertSafe(lines, "coordinator")
    for event in ["TRANSFER_STATE", "TRANSFER_COMPLETED", "TRANSFER_FAILED", "TRANSPORT_SELECTED", "TRANSFER_DUPLICATE_SUPPRESSED", "TRANSFER_RETRY"] {
        check(lines.contains { $0.hasPrefix(event + " ") }, "coordinator emits \(event)")
    }
    let persisted = String(data: sim.store.saved ?? Data(), encoding: .utf8) ?? ""
    for secret in secrets { check(!persisted.contains(secret), "journal never persists \(secret)") }

    // Wake request event.
    let wakeSim = TransferSim(phase: .backgroundReady, hybrid: true)
    wakeSim.caps[peerID] = wakeSim.caps[TransferSim.peer.peerID]
    wakeSim.defaultResolve = { nil }
    wakeSim.wakeResult = { false }
    _ = wakeSim.finish(wakeSim.coordinator.send(.text(clipboard), to: peer).transferId)
    check(wakeSim.logs.contains { $0.hasPrefix("WAKE_REQUESTED ") }, "wake request is observable")
    assertSafe(wakeSim.logs, "wake")
    check(wakeSim.wakes.allSatisfy { !"\($0)".contains(peerID) }, "wake request carries no peer identity")

    // Inbound journal.
    let inboundSim = TransferSim()
    let inbound = InboundTransfers(journal: inboundSim.journal)
    let id = inbound.begin(peerRef: PeerRef(peerID: peerID).journalRef, kind: .file, declaredSize: 42)
    inbound.verified(id, received: 42, declared: 42); inbound.committing(id); inbound.completed(id)
    let bad = inbound.begin(peerRef: PeerRef(peerID: peerID).journalRef, kind: .text, declaredSize: 5)
    inbound.failed(bad, .integrityFailed, reason: clipboard)
    assertSafe(inboundSim.logs, "inbound")

    // Global sink: cloud errors, capability negotiation, trust and auth events.
    let captured = Box<[String]>([])
    let lock = NSLock()
    let previous = CrossivaLog.sink
    CrossivaLog.sink = { line in lock.lock(); captured.value.append(line); lock.unlock() }
    CrossivaLog.cloudError("fcm_token_write", NSError(domain: "FIRFirestoreErrorDomain", code: 7,
        userInfo: [NSLocalizedDescriptionKey: "token=\(fcmToken) uid=\(uid) path=pairings/\(peerID)"]))
    CrossivaLog.cloudError(fcmToken, NSError(domain: "FIRAuthErrorDomain", code: 17020))
    let local = CapabilityManifest.local(appVersion: "9.9.9-SECRET")
    if let negotiated = try? CapabilityNegotiator.negotiate(local: local, remote: local) {
        PeerCapabilityStore.shared.acceptAuthenticated(peerID: peerID, remoteAppVersion: "9.9.9-SECRET", value: negotiated)
        PeerCapabilityStore.shared.invalidate()
    }
    CrossivaLog.emit(.trustState, ("old", .of(TrustPhase.localReady)), ("new", .of(TrustPhase.revoked)), ("reason", .reason(clipboard)))
    CrossivaLog.emit(.tcpAuthRejected, ("role", .reason("receiver")), ("code", .of(CrossivaErrors.frame(.badMac))))
    CrossivaLog.sink = previous
    let globalLines = captured.value
    assertSafe(globalLines, "global sink")
    check(globalLines.contains("CLOUD_ERROR op=fcm_token_write code=cloud_permission_denied type=NSError"), "cloud error line is code-only")
    check(globalLines.contains { $0.contains("op=redacted") }, "free-text operation redacted")
    check(globalLines.contains { $0.hasPrefix("CAPABILITY_NEGOTIATED tcpV2=true") }, "capability event emitted")
    check(globalLines.contains("TCP_AUTH_REJECTED role=receiver code=authentication_failed"), "auth rejection event")
}

// MARK: - Active client tracking

func runActiveClientTrackerTests() {
    let tracker = ActiveClientTracker()
    let changes = Box(0)
    tracker.onChange = { changes.value += 1 }

    let raw = tracker.accepted()
    check(!tracker.isActive, "raw TCP socket acceptance does not count as active")
    check(tracker.openCount == 1, "raw socket is tracked")
    check(tracker.authenticated(raw), "authenticated connection accepted")
    check(tracker.isActive && tracker.activeCount == 1, "authenticated connection is active")
    tracker.closed(raw)
    check(!tracker.isActive, "disconnect clears active state")
    check(!tracker.authenticated(raw), "stale callback after close cannot reactivate")
    check(!tracker.isActive, "still inactive after stale callback")
    tracker.closed(raw)
    check(!tracker.isActive && tracker.openCount == 0, "close is idempotent")

    // Two connections: one closing leaves the other active.
    let a = tracker.accepted(), b = tracker.accepted()
    tracker.authenticated(a); tracker.authenticated(b)
    tracker.closed(a)
    check(tracker.isActive && tracker.activeCount == 1, "other authenticated connection keeps it active")
    tracker.closed(b)
    check(!tracker.isActive, "last authenticated connection closing clears it")

    // Reset (server restart / revocation) cancels and invalidates everything.
    let cancelled = Box(0)
    let c = tracker.accepted(cancel: { cancelled.value += 1 }), d = tracker.accepted(cancel: { cancelled.value += 1 })
    tracker.authenticated(c)
    let before = changes.value
    tracker.reset()
    check(!tracker.isActive && tracker.openCount == 0, "reset clears active state")
    check(cancelled.value == 2, "reset cancels every tracked connection")
    check(changes.value == before + 1, "reset notifies once")
    check(!tracker.authenticated(c) && !tracker.authenticated(d), "callbacks from a previous generation cannot revive it")
    tracker.closed(c)
    check(!tracker.isActive, "stale close after reset is harmless")
    let e = tracker.accepted()
    tracker.reset()
    tracker.authenticated(e)
    check(!tracker.isActive, "authentication racing a reset never revives the flag")

    // Concurrent accept/authenticate/close storms always settle inactive.
    let stress = ActiveClientTracker()
    DispatchQueue.concurrentPerform(iterations: 400) { i in
        let t = stress.accepted()
        if i % 3 != 0 { stress.authenticated(t) }
        if i % 7 == 0 { stress.reset() }
        stress.closed(t)
        stress.authenticated(t) // late duplicate callback
    }
    check(!stress.isActive && stress.openCount == 0, "concurrent lifecycle settles with no active client")

    // Server wiring (source-level): only authenticated headers activate; every reset path clears.
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent().appendingPathComponent("Crossiva")
    let server = (try? String(contentsOf: root.appendingPathComponent("CrossivaServer.swift"), encoding: .utf8)) ?? ""
    check(!server.contains("hasActiveClient = true"), "nothing sets hasActiveClient directly")
    check(server.contains("@Published private(set) var hasActiveClient"), "hasActiveClient is read-only outside the server")
    let authIndex = server.range(of: "clientTracker.authenticated(token)")?.lowerBound
    let verifyIndex = server.range(of: "TcpFrameProtocol.verifyHeader(")?.lowerBound
    let replayIndex = server.range(of: "replayCache.insertIfNew")?.lowerBound
    check(authIndex != nil && verifyIndex != nil && replayIndex != nil && verifyIndex! < authIndex! && replayIndex! < authIndex!,
          "activation happens only after header verification and the replay check")
    check(server.components(separatedBy: "clientTracker.authenticated(").count == 2, "exactly one activation site")
    let handle = server.components(separatedBy: "private func handleConnection")[1].components(separatedBy: "private func ")[0]
    check(handle.contains("tracker.accepted(") && handle.contains("tracker.closed(token)") && !handle.contains("authenticated("),
          "accept tracks without activating and every disconnect closes")
    for fn in ["func stop()", "func start()", "func onTrustChanged("] {
        let body = server.components(separatedBy: fn)[1].components(separatedBy: "\n    }\n")[0]
        check(body.contains("clientTracker.reset()"), "\(fn) resets the active-client state")
    }
    let transfers = (try? String(contentsOf: root.appendingPathComponent("CrossivaTransfers.swift"), encoding: .utf8)) ?? ""
    check(transfers.contains("CrossivaServer.shared.onTrustChanged(phase)"), "revocation reaches the server")
}
