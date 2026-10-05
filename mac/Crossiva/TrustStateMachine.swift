import Foundation

nonisolated enum TrustPhase: String, Codable, CaseIterable {
    case unpaired, discoverable, pairingRequested, qrPresented, proofVerified, trusted
    case localSetupPending, localReady, backgroundReady, revoked

    var isDurable: Bool {
        switch self {
        case .unpaired, .proofVerified, .trusted, .localReady, .backgroundReady, .revoked: true
        default: false
        }
    }
    var isTrusted: Bool {
        self == .trusted || self == .localSetupPending || self == .localReady || self == .backgroundReady
    }
    var isLocalReady: Bool { self == .localReady || self == .backgroundReady }
}

enum TrustEvent: String {
    case startDiscovery, pairPresence, presentQR, verifyProof, commitTrust
    case beginLocalSetup, verifySetupAck, verifyBackground, revoke, reset
    case bleConnected, bleDisconnected, tcpAccepted, tcpUnavailable
    case firestoreUnavailable, fcmUnavailable, invalidProof, invalidSetupAck, networkLost
}

struct TrustTransition: Equatable {
    let from: TrustPhase
    let to: TrustPhase
    var changed: Bool { from != to }
}

enum TrustStateMachine {
    static func transition(from: TrustPhase, event: TrustEvent) -> TrustTransition {
        let to: TrustPhase = switch event {
        case .startDiscovery: from == .unpaired ? .discoverable : from
        case .pairPresence: from == .discoverable ? .pairingRequested : from
        case .presentQR: from == .pairingRequested ? .qrPresented : from
        case .verifyProof: from == .qrPresented ? .proofVerified : from
        case .commitTrust: from == .proofVerified ? .trusted : from
        case .beginLocalSetup: from == .trusted ? .localSetupPending : from
        case .verifySetupAck: from == .localSetupPending ? .localReady : from
        case .verifyBackground: from == .localReady ? .backgroundReady : from
        case .revoke: (from.isTrusted || from == .proofVerified) ? .revoked : from
        case .reset: from == .revoked ? .unpaired : from
        case .bleConnected, .bleDisconnected, .tcpAccepted, .tcpUnavailable,
             .firestoreUnavailable, .fcmUnavailable, .invalidProof, .invalidSetupAck, .networkLost: from
        }
        return TrustTransition(from: from, to: to)
    }

    static func restore(_ phase: TrustPhase, pairingID: String?, peerID: String?, hasKey: Bool) -> TrustPhase {
        if phase == .unpaired || phase == .revoked { return phase }
        guard phase.isDurable, !(pairingID ?? "").isEmpty, !(peerID ?? "").isEmpty, hasKey else { return .revoked }
        return phase
    }
}

struct TrustRecord: Codable, Equatable {
    let version: Int
    let pairingID: String
    let peerID: String
    let peerName: String
    let phase: TrustPhase
    let protocolVersion: Int
    let createdAtMs: Int64
    let updatedAtMs: Int64
    let region: String
    let keyReference: String
}

enum TrustRecordCodec {
    static func encode(_ record: TrustRecord) -> Data? {
        guard record.version == 1, record.phase.isDurable else { return nil }
        return try? JSONEncoder().encode(record)
    }
    static func decode(_ data: Data, hasKey: Bool) -> TrustRecord? {
        guard let record = try? JSONDecoder().decode(TrustRecord.self, from: data),
              record.version == 1, record.protocolVersion == 2,
              TrustStateMachine.restore(record.phase, pairingID: record.pairingID,
                                        peerID: record.peerID, hasKey: hasKey) == record.phase else { return nil }
        return record
    }
}
