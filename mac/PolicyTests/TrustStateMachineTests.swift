import Foundation

func runTrustStateMachineTests() {
    let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent()
        .deletingLastPathComponent().deletingLastPathComponent()
        .appendingPathComponent("protocol/trust-state-v1.json")
    let shared = try! JSONSerialization.jsonObject(with: Data(contentsOf: path)) as! [String: Any]
    check(shared["version"] as? Int == 1, "shared trust-state vocabulary fixture loads")
    check((shared["durable"] as? [String]) == TrustPhase.allCases.filter(\.isDurable).map(\.rawValue),
          "Swift durable phases match shared cross-platform vocabulary")
    check((shared["transient"] as? [String]) == TrustPhase.allCases.filter { !$0.isDurable }.map(\.rawValue),
          "Swift transient phases match shared cross-platform vocabulary")

    var state = TrustPhase.unpaired
    for row in shared["happyPath"] as! [[String]] {
        check(state.rawValue == row[0], "happy path source matches")
        state = TrustStateMachine.transition(from: state, event: TrustEvent(rawValue: row[1])!).to
        check(state.rawValue == row[2], "happy path transition \(row[1])")
    }
    check(state == .backgroundReady, "normal pairing reaches backgroundReady")

    let transports = (shared["transportOnly"] as! [String]).map { TrustEvent(rawValue: $0)! }
    for phase in TrustPhase.allCases {
        for event in transports {
            check(TrustStateMachine.transition(from: phase, event: event).to == phase,
                  "transport-only \(event.rawValue) cannot elevate \(phase.rawValue)")
        }
    }
    check(TrustStateMachine.transition(from: .qrPresented, event: .invalidProof).to == .qrPresented,
          "invalid proof cannot elevate trust")
    check(TrustStateMachine.transition(from: .trusted, event: .verifySetupAck).to == .trusted,
          "ack without pending authenticated exchange cannot elevate readiness")
    check(TrustStateMachine.transition(from: .localSetupPending, event: .invalidSetupAck).to == .localSetupPending,
          "bad ack cannot elevate readiness")

    for phase in [.proofVerified, .trusted, .localSetupPending, .localReady, .backgroundReady] as [TrustPhase] {
        let revoked = TrustStateMachine.transition(from: phase, event: .revoke).to
        check(revoked == .revoked, "trusted phase can be revoked")
        for event in TrustEvent.allCasesForTests where event != .reset {
            check(!TrustStateMachine.transition(from: revoked, event: event).to.isTrusted,
                  "revoked cannot regain trust without reset/fresh pairing")
        }
    }

    for phase in TrustPhase.allCases {
        let restored = TrustStateMachine.restore(phase, pairingID: "pair", peerID: "peer", hasKey: true)
        check(restored == (phase.isDurable ? phase : .revoked), "restart restores only durable \(phase.rawValue)")
    }
    for phase in [.proofVerified, .trusted, .localReady, .backgroundReady] as [TrustPhase] {
        check(TrustStateMachine.restore(phase, pairingID: nil, peerID: "peer", hasKey: true) == .revoked,
              "missing pairing ID revokes")
        check(TrustStateMachine.restore(phase, pairingID: "pair", peerID: nil, hasKey: true) == .revoked,
              "missing peer revokes")
        check(TrustStateMachine.restore(phase, pairingID: "pair", peerID: "peer", hasKey: false) == .revoked,
              "deleted key material revokes")
    }

    let record = TrustRecord(version: 1, pairingID: "pair", peerID: "peer", peerName: "Synthetic",
                             phase: .localReady, protocolVersion: 2, createdAtMs: 1, updatedAtMs: 2,
                             region: "CA", keyReference: "keychain:test")
    let encoded = TrustRecordCodec.encode(record)!
    check(TrustRecordCodec.decode(encoded, hasKey: true) == record, "versioned trust record round trips")
    check(TrustRecordCodec.decode(encoded, hasKey: false) == nil, "record restoration fails closed without key")
}

private extension TrustEvent {
    static let allCasesForTests: [TrustEvent] = [
        .startDiscovery, .pairPresence, .presentQR, .verifyProof, .commitTrust,
        .beginLocalSetup, .verifySetupAck, .verifyBackground, .revoke, .reset,
        .bleConnected, .bleDisconnected, .tcpAccepted, .tcpUnavailable,
        .firestoreUnavailable, .fcmUnavailable, .invalidProof, .invalidSetupAck, .networkLost
    ]
}
