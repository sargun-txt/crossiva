package com.singheverything.crossiva

/** Cross-platform trust vocabulary. Only [TrustPhase.isDurable] phases may be persisted. */
enum class TrustPhase(val isDurable: Boolean) {
    UNPAIRED(true),
    DISCOVERABLE(false),
    PAIRING_REQUESTED(false),
    QR_PRESENTED(false),
    PROOF_VERIFIED(true),
    TRUSTED(true),
    LOCAL_SETUP_PENDING(false),
    LOCAL_READY(true),
    BACKGROUND_READY(true),
    REVOKED(true);

    val isTrusted: Boolean
        get() = this == TRUSTED || this == LOCAL_SETUP_PENDING || this == LOCAL_READY || this == BACKGROUND_READY
    val isLocalReady: Boolean get() = this == LOCAL_READY || this == BACKGROUND_READY
}

enum class TrustEvent {
    START_DISCOVERY, PAIR_PRESENCE, PRESENT_QR, VERIFY_PROOF, COMMIT_TRUST,
    BEGIN_LOCAL_SETUP, VERIFY_SETUP_ACK, VERIFY_BACKGROUND, REVOKE, RESET,
    BLE_CONNECTED, BLE_DISCONNECTED, TCP_ACCEPTED, TCP_UNAVAILABLE,
    FIRESTORE_UNAVAILABLE, FCM_UNAVAILABLE, INVALID_PROOF, INVALID_SETUP_ACK,
    NETWORK_LOST
}

data class TrustTransition(val from: TrustPhase, val to: TrustPhase, val changed: Boolean)

object TrustStateMachine {
    fun transition(from: TrustPhase, event: TrustEvent): TrustTransition {
        val to = when (event) {
            TrustEvent.START_DISCOVERY -> if (from == TrustPhase.UNPAIRED) TrustPhase.DISCOVERABLE else from
            TrustEvent.PAIR_PRESENCE -> if (from == TrustPhase.DISCOVERABLE) TrustPhase.PAIRING_REQUESTED else from
            TrustEvent.PRESENT_QR -> if (from == TrustPhase.PAIRING_REQUESTED) TrustPhase.QR_PRESENTED else from
            TrustEvent.VERIFY_PROOF -> if (from == TrustPhase.QR_PRESENTED) TrustPhase.PROOF_VERIFIED else from
            TrustEvent.COMMIT_TRUST -> if (from == TrustPhase.PROOF_VERIFIED) TrustPhase.TRUSTED else from
            TrustEvent.BEGIN_LOCAL_SETUP -> if (from == TrustPhase.TRUSTED) TrustPhase.LOCAL_SETUP_PENDING else from
            TrustEvent.VERIFY_SETUP_ACK -> if (from == TrustPhase.LOCAL_SETUP_PENDING) TrustPhase.LOCAL_READY else from
            TrustEvent.VERIFY_BACKGROUND -> if (from == TrustPhase.LOCAL_READY) TrustPhase.BACKGROUND_READY else from
            TrustEvent.REVOKE -> if (from.isTrusted || from == TrustPhase.PROOF_VERIFIED) TrustPhase.REVOKED else from
            TrustEvent.RESET -> if (from == TrustPhase.REVOKED) TrustPhase.UNPAIRED else from
            // Signals and failures never elevate durable trust. Network loss does not revoke trust.
            TrustEvent.BLE_CONNECTED, TrustEvent.BLE_DISCONNECTED, TrustEvent.TCP_ACCEPTED,
            TrustEvent.TCP_UNAVAILABLE, TrustEvent.FIRESTORE_UNAVAILABLE, TrustEvent.FCM_UNAVAILABLE,
            TrustEvent.INVALID_PROOF, TrustEvent.INVALID_SETUP_ACK, TrustEvent.NETWORK_LOST -> from
        }
        return TrustTransition(from, to, from != to)
    }

    fun restoresSafely(phase: TrustPhase, hasPairingId: Boolean, hasPeer: Boolean, hasKey: Boolean): TrustPhase {
        if (phase == TrustPhase.UNPAIRED || phase == TrustPhase.REVOKED) return phase
        if (!phase.isDurable || !hasPairingId || !hasPeer || !hasKey) return TrustPhase.REVOKED
        return phase
    }
}

data class TrustRecord(
    val version: Int = 1,
    val pairingId: String,
    val peerId: String,
    val peerName: String,
    val phase: TrustPhase,
    val protocolVersion: Int = 2,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val region: String,
    val keyReference: String = "android-keystore:crossiva_prefs_secure/encryption_key"
) {
    init { require(phase.isDurable) }
}
