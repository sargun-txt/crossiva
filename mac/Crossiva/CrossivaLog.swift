import Foundation

// Structured, safe observability events (see CROSSIVA_OBSERVABILITY.md).
//
// An event line is `NAME key=value …`. Values can only be built through `SafeValue`, which accepts
// String-backed enum constants, numbers, booleans, truncated random transfer IDs and short
// code-defined reason tokens. There is no way to attach free text, so clipboard text, OTPs, file
// names, keys, HMACs, frames, tokens or pairing/peer identifiers cannot reach a log line.

nonisolated enum CrossivaEvent: String, CaseIterable {
    case trustState = "TRUST_STATE"
    case capabilityNegotiated = "CAPABILITY_NEGOTIATED"
    case transportSelected = "TRANSPORT_SELECTED"
    case tcpAuthOk = "TCP_AUTH_OK"
    case tcpAuthRejected = "TCP_AUTH_REJECTED"
    case transferState = "TRANSFER_STATE"
    case transferStateRejected = "TRANSFER_STATE_REJECTED"
    case transferRetry = "TRANSFER_RETRY"
    case transferCompleted = "TRANSFER_COMPLETED"
    case transferFailed = "TRANSFER_FAILED"
    case transferDuplicateSuppressed = "TRANSFER_DUPLICATE_SUPPRESSED"
    case wakeRequested = "WAKE_REQUESTED"
    case wakeReceived = "WAKE_RECEIVED"
    case cloudError = "CLOUD_ERROR"
    case clientActive = "CLIENT_ACTIVE"
    case crashReported = "CRASH_REPORTED"
}

/// A value that is safe to log by construction.
nonisolated struct SafeValue: CustomStringConvertible, Sendable {
    let description: String
    private init(_ rendered: String) { description = rendered }

    /// Any String-backed enum: its raw values are code constants.
    static func of<T: RawRepresentable>(_ value: T) -> SafeValue where T.RawValue == String { SafeValue(value.rawValue) }
    static func of(_ value: Int) -> SafeValue { SafeValue(String(value)) }
    static func of(_ value: Int64) -> SafeValue { SafeValue(String(value)) }
    static func of(_ value: Bool) -> SafeValue { SafeValue(value ? "true" : "false") }

    /// First 8 characters of a random (non-secret) transfer ID; anything else is refused.
    static func id(_ transferId: String) -> SafeValue {
        let ok = (8...64).contains(transferId.count) && transferId.allSatisfy { $0.isHexDigit || $0 == "-" }
        return SafeValue(ok ? String(transferId.prefix(8)) : "invalid")
    }

    /// A short code-defined token such as `setup_timeout`; anything else is redacted.
    static func reason(_ token: String) -> SafeValue {
        let ok = (1...48).contains(token.count) && token.first!.isASCII && token.first!.isLetter
            && token.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "_") }
        return SafeValue(ok ? token : "redacted")
    }
}

nonisolated enum CrossivaLog {
    private static let lock = NSLock()
    nonisolated(unsafe) private static var sinkStorage: (String) -> Void = { NSLog("%@", $0) }

    /// Where event lines go. Replaced in tests; production writes to the unified log via NSLog.
    static var sink: (String) -> Void {
        get { lock.lock(); defer { lock.unlock() }; return sinkStorage }
        set { lock.lock(); sinkStorage = newValue; lock.unlock() }
    }

    static func line(_ event: CrossivaEvent, _ fields: [(String, SafeValue)]) -> String {
        var out = event.rawValue
        for (key, value) in fields where isValidKey(key) { out += " \(key)=\(value.description)" }
        return out
    }

    static func emit(_ event: CrossivaEvent, _ fields: (String, SafeValue)...) { sink(line(event, fields)) }

    /// Cloud control-plane failure: operation token plus mapped domain code, never the error text.
    static func cloudError(_ operation: String, _ error: Error) {
        emit(.cloudError, ("op", .reason(operation)), ("code", .of(CrossivaErrors.from(error))),
             ("type", .reason(CrossivaErrors.detail(error))))
    }

    private static func isValidKey(_ key: String) -> Bool {
        guard (1...24).contains(key.count), let first = key.first, first.isASCII, first.isLowercase else { return false }
        return key.allSatisfy { $0.isASCII && ($0.isLetter || $0.isNumber) }
    }
}

/// The only way Crossiva reports to Crashlytics. A report is an `NSError` in a fixed domain whose
/// code is the stable index of the mapped `CrossivaError` and whose userInfo holds only a fixed
/// component token, the domain code and the error's type name. The original error, its
/// localized description and its underlying errors are never sent, because they can embed
/// clipboard text, OTPs, file names, paths, IPs, pairing IDs, UIDs, document paths, FCM tokens or
/// key material. No custom keys or user IDs are ever set.
nonisolated enum CrashReports {
    static let domain = "com.singheverything.crossiva.report"
    private static let lock = NSLock()
    nonisolated(unsafe) private static var sinkStorage: (NSError) -> Void = { _ in }

    /// Installed at launch by the app (Crashlytics `record(error:)`); a no-op until then.
    static var sink: (NSError) -> Void {
        get { lock.lock(); defer { lock.unlock() }; return sinkStorage }
        set { lock.lock(); sinkStorage = newValue; lock.unlock() }
    }

    static func sanitize(component: String, _ error: Error) -> NSError {
        let code = CrossivaErrors.from(error)
        return NSError(domain: domain, code: CrossivaError.allCases.firstIndex(of: code) ?? -1, userInfo: [
            "component": SafeValue.reason(component).description,
            "code": code.code,
            "type": SafeValue.reason(CrossivaErrors.detail(error)).description,
        ])
    }

    static func record(component: String, _ error: Error) {
        let report = sanitize(component: component, error)
        CrossivaLog.emit(.crashReported, ("component", .reason(component)),
                         ("code", .of(CrossivaErrors.from(error))), ("type", .reason(CrossivaErrors.detail(error))))
        sink(report)
    }
}
