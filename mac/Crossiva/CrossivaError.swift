import Foundation
import Network
import CryptoKit

// The Crossiva domain error model (shared fixture `protocol/crossiva-errors-v1.json`).
//
// Every platform, Network.framework, BLE, Firebase, file and coordinator error is mapped into exactly
// one code by `CrossivaErrors`. UI and business logic consume these values, never raw errors. The raw
// value is a stable machine identifier persisted in the transfer journal: never rename or reuse one.
// None of the fields carries content, identifiers or key material.

nonisolated enum ErrorDomain: String, CaseIterable { case trust, policy, capability, transport, transfer, cloud, `internal` }
nonisolated enum ErrorSeverity: String, CaseIterable { case info, warning, error, critical }
/// Safe, user-facing grouping. UI picks copy from this, never from error text.
nonisolated enum UserCategory: String, CaseIterable {
    case pairing, settings, compatibility, connection, security, storage, transfer, cancelled, cloud
}
/// What the user can safely do next.
nonisolated enum RecoveryAction: String, CaseIterable {
    case none, retry
    case pairAgain = "pair_again", updateApps = "update_apps", checkConnection = "check_connection"
    case changeSettings = "change_settings", sendSmaller = "send_smaller", checkStorage = "check_storage"
    case signIn = "sign_in"
}

nonisolated enum CrossivaError: String, Codable, CaseIterable, Error, Sendable {
    // trust
    case peerUntrusted = "peer_untrusted"
    case peerRevoked = "peer_revoked"
    case keyUnavailable = "key_unavailable"
    // policy
    case policyBlocked = "policy_blocked"
    // capability
    case notNegotiated = "not_negotiated"
    case capabilityUnsupported = "capability_unsupported"
    case payloadTooLarge = "payload_too_large"
    case protocolIncompatible = "protocol_incompatible"
    // transport
    case peerUnreachable = "peer_unreachable"
    case wakeFailed = "wake_failed"
    case connectionTimeout = "connection_timeout"
    case connectionClosed = "connection_closed"
    case authenticationFailed = "authentication_failed"
    case replayRejected = "replay_rejected"
    case sessionMismatch = "session_mismatch"
    // transfer
    case integrityFailed = "integrity_failed"
    case ioFailed = "io_failed"
    case interrupted
    case cancelled
    case duplicateSuppressed = "duplicate_suppressed"
    // cloud (control plane only)
    case cloudUnavailable = "cloud_unavailable"
    case cloudPermissionDenied = "cloud_permission_denied"
    case cloudRejected = "cloud_rejected"
    case tokenInvalid = "token_invalid"
    case regionMismatch = "region_mismatch"
    // internal
    case unknown

    var code: String { rawValue }

    /// Codes renamed before release; decoded to their successor, never written.
    static let retired: [String: CrossivaError] = ["transient_disconnect": .connectionClosed]

    static func from(code: String) -> CrossivaError? { CrossivaError(rawValue: code) ?? retired[code] }

    init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        guard let value = CrossivaError.from(code: raw) else {
            throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "unknown error code"))
        }
        self = value
    }

    var domain: ErrorDomain {
        switch self {
        case .peerUntrusted, .peerRevoked, .keyUnavailable: .trust
        case .policyBlocked: .policy
        case .notNegotiated, .capabilityUnsupported, .payloadTooLarge, .protocolIncompatible: .capability
        case .peerUnreachable, .wakeFailed, .connectionTimeout, .connectionClosed, .authenticationFailed,
             .replayRejected, .sessionMismatch: .transport
        case .integrityFailed, .ioFailed, .interrupted, .cancelled, .duplicateSuppressed: .transfer
        case .cloudUnavailable, .cloudPermissionDenied, .cloudRejected, .tokenInvalid, .regionMismatch: .cloud
        case .unknown: .internal
        }
    }

    /// Whether the coordinator may retry automatically (only ever before payload bytes left).
    var retryable: Bool {
        switch self {
        case .notNegotiated, .peerUnreachable, .wakeFailed, .connectionTimeout, .connectionClosed, .cloudUnavailable: true
        default: false
        }
    }

    var severity: ErrorSeverity {
        switch self {
        case .policyBlocked, .cancelled, .duplicateSuppressed: .info
        case .notNegotiated, .capabilityUnsupported, .payloadTooLarge, .peerUnreachable, .wakeFailed,
             .connectionTimeout, .connectionClosed, .interrupted, .cloudUnavailable: .warning
        case .authenticationFailed, .replayRejected, .sessionMismatch, .integrityFailed: .critical
        default: .error
        }
    }

    var category: UserCategory {
        switch self {
        case .peerUntrusted, .peerRevoked, .keyUnavailable: .pairing
        case .policyBlocked: .settings
        case .capabilityUnsupported, .payloadTooLarge, .protocolIncompatible: .compatibility
        case .notNegotiated, .peerUnreachable, .wakeFailed, .connectionTimeout, .connectionClosed: .connection
        case .authenticationFailed, .replayRejected, .sessionMismatch, .integrityFailed: .security
        case .ioFailed: .storage
        case .interrupted, .duplicateSuppressed, .unknown: .transfer
        case .cancelled: .cancelled
        case .cloudUnavailable, .cloudPermissionDenied, .cloudRejected, .tokenInvalid, .regionMismatch: .cloud
        }
    }

    var recovery: RecoveryAction {
        switch self {
        case .peerUntrusted, .peerRevoked, .keyUnavailable, .authenticationFailed, .cloudPermissionDenied,
             .regionMismatch: .pairAgain
        case .policyBlocked: .changeSettings
        case .capabilityUnsupported, .protocolIncompatible, .cloudRejected: .updateApps
        case .payloadTooLarge: .sendSmaller
        case .peerUnreachable, .wakeFailed, .cloudUnavailable: .checkConnection
        case .ioFailed: .checkStorage
        case .tokenInvalid: .signIn
        case .cancelled, .duplicateSuppressed: .none
        case .notNegotiated, .connectionTimeout, .connectionClosed, .replayRejected, .sessionMismatch,
             .integrityFailed, .interrupted, .unknown: .retry
        }
    }
}

/// User-facing copy chosen by safe category and recovery action only; error text never reaches UI.
nonisolated enum CrossivaErrorCopy {
    static func message(_ error: CrossivaError?) -> String {
        guard let error else { return "Transfer failed" }
        switch error.category {
        case .pairing: return "Pair again to keep syncing"
        case .settings: return "Sending is turned off"
        case .compatibility:
            return error.recovery == .sendSmaller ? "Too large for your phone"
                : "Your phone doesn't support this yet. Update Crossiva on both devices."
        case .connection:
            return error.recovery == .checkConnection ? "Phone isn't reachable. Keep Bluetooth on and both devices on the same Wi-Fi."
                : "Connection lost. Try again."
        case .security: return "Secure connection could not be verified"
        case .storage: return "Couldn't read or save the file"
        case .transfer: return error == .duplicateSuppressed ? "Already sending" : "Transfer was interrupted"
        case .cancelled: return "Cancelled"
        case .cloud: return "Couldn't reach Crossiva cloud to wake your phone"
        }
    }
}

/// A Firebase project/region that does not match the pairing's region. Carries no identifiers.
nonisolated enum CloudRegionError: String, Error, CaseIterable {
    case projectMismatch, unknownRegion, regionChanged, wrongApp, issuerMismatch, missingConfig, clientMismatch
}

/// Maps low-level errors into `CrossivaError`. Tables mirror `crossiva-errors-v1.json` `mappings`.
nonisolated enum CrossivaErrors {
    static func from(_ error: Error) -> CrossivaError {
        switch error {
        case let e as CrossivaError: return e
        case is CancellationError: return .cancelled
        case let e as TcpFrameError: return frame(e)
        case let e as BleControlError: return ble(e)
        case let e as CloudRegionError: return region(e)
        case let e as NWError: return network(e)
        case let e as POSIXError: return posix(e.code) ?? .connectionClosed
        case let e as CryptoKitError: return crypto(e)
        default: return nsError(error as NSError)
        }
    }

    /// Safe detail token for journals and events: the error's type name only.
    static func detail(_ error: Error) -> String {
        if let e = error as? CrossivaError { return e.code }
        return String(describing: type(of: error))
    }

    /// TCP v2 codec failures (Swift has no sender-side frame errors; see `MacPeerLink.map`).
    static func frame(_ e: TcpFrameError) -> CrossivaError {
        switch e {
        case .legacyProtocol, .badMagic, .malformedHeader, .unsupportedVersion, .unknownType, .badReserved,
             .invalidTotalSize, .invalidChunkSize, .invalidNameLength, .invalidSessionId, .invalidControlFrame:
            return .protocolIncompatible
        case .badMac, .wrongDirection, .staleTimestamp: return .authenticationFailed
        case .replayed: return .replayRejected
        case .chunkLengthMismatch, .chunkIndexOutOfRange, .chunkAuthenticationFailed: return .integrityFailed
        }
    }

    /// BLE v2 (CLB2) envelope rejections. BLE is control plane only.
    static func ble(_ e: BleControlError) -> CrossivaError {
        switch e {
        case .badMagic, .unsupportedVersion, .malformedEnvelope, .unknownType, .badReserved, .invalidLength,
             .invalidMessageId, .malformedPayload, .unexpectedField, .missingField, .invalidValue, .unexpectedType:
            return .protocolIncompatible
        case .wrongDirection, .badMac, .staleTimestamp: return .authenticationFailed
        case .replayed: return .replayRejected
        case .notPaired: return .peerUntrusted
        case .uncorrelatedResponse: return .sessionMismatch
        }
    }

    /// Authenticated setup outcome as seen by the coordinator; nil when verified.
    static func setup(_ outcome: AuthOutcome) -> CrossivaError? {
        switch outcome {
        case .verified: nil
        case .unreachable: .peerUnreachable
        case .unverified: .authenticationFailed
        case .incompatible: .protocolIncompatible
        }
    }

    static let posixTable: [POSIXErrorCode: CrossivaError] = [
        .ECONNREFUSED: .peerUnreachable, .EHOSTUNREACH: .peerUnreachable, .ENETUNREACH: .peerUnreachable,
        .EHOSTDOWN: .peerUnreachable, .ENETDOWN: .peerUnreachable, .EADDRNOTAVAIL: .peerUnreachable,
        .ETIMEDOUT: .connectionTimeout,
        .ECONNRESET: .connectionClosed, .EPIPE: .connectionClosed, .ENOTCONN: .connectionClosed, .ECONNABORTED: .connectionClosed,
        .ECANCELED: .cancelled,
        .ENOSPC: .ioFailed, .EDQUOT: .ioFailed, .EACCES: .ioFailed, .EPERM: .ioFailed, .EROFS: .ioFailed, .EIO: .ioFailed,
        .ENOENT: .ioFailed, .EEXIST: .ioFailed, .EFBIG: .ioFailed
    ]

    static func posix(_ code: POSIXErrorCode) -> CrossivaError? { posixTable[code] }

    /// Network.framework errors.
    static func network(_ e: NWError) -> CrossivaError {
        switch e {
        case .posix(let code): return posix(code) ?? .connectionClosed
        case .dns: return .peerUnreachable
        case .tls: return .authenticationFailed
        default: return .connectionClosed
        }
    }

    static func crypto(_ e: CryptoKitError) -> CrossivaError {
        switch e {
        case .authenticationFailure: return .integrityFailed
        case .incorrectKeySize, .incorrectParameterSize: return .keyUnavailable
        default: return .keyUnavailable
        }
    }

    /// Firestore status codes (gRPC numbers in `FIRFirestoreErrorDomain`); nil for OK.
    static func firestore(grpc code: Int) -> CrossivaError? {
        switch code {
        case 0: return nil
        case 1: return .cancelled
        case 7: return .cloudPermissionDenied
        case 16: return .tokenInvalid
        case 3, 5, 6, 9, 11, 12: return .cloudRejected
        default: return .cloudUnavailable // 2 UNKNOWN, 4 DEADLINE_EXCEEDED, 8, 10, 13, 14, 15
        }
    }

    /// Firebase Auth error codes (`FIRAuthErrorDomain`). Any other auth failure is an unusable identity.
    static func firebaseAuth(code: Int) -> CrossivaError {
        switch code {
        case 17020, 17010, 17999: return .cloudUnavailable      // network, too many requests, internal
        case 17028, 17023: return .regionMismatch                // app not authorized, invalid API key
        default: return .tokenInvalid                            // token expired/invalid, user disabled/not found, …
        }
    }

    static func region(_ e: CloudRegionError) -> CrossivaError { .regionMismatch }

    static func nsError(_ e: NSError) -> CrossivaError {
        switch e.domain {
        case NSPOSIXErrorDomain:
            return POSIXErrorCode(rawValue: Int32(e.code)).flatMap(posix) ?? .connectionClosed
        case NSCocoaErrorDomain:
            // File read/write errors (NSFileNoSuchFileError…NSFileWriteVolumeReadOnlyError and friends).
            return (0..<1024).contains(e.code) ? .ioFailed : .unknown
        case "FIRFirestoreErrorDomain":
            return firestore(grpc: e.code) ?? .cloudUnavailable
        case "FIRAuthErrorDomain":
            return firebaseAuth(code: e.code)
        case "com.google.fcm", "com.firebase.messaging", "com.google.firebase.messaging":
            return .cloudUnavailable
        case NSURLErrorDomain:
            return e.code == NSURLErrorCancelled ? .cancelled : .cloudUnavailable
        default:
            return .unknown
        }
    }
}
