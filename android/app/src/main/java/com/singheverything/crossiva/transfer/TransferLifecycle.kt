package com.singheverything.crossiva.transfer

/**
 * Authoritative transfer lifecycle shared with macOS (`protocol/transfer-lifecycle-v1.json`).
 *
 * Outbound transfers start in [QUEUED]; inbound transfers are only created after an
 * authenticated TCP v2 header and start in [RECEIVING]. Terminal states never change again:
 * repeating the same terminal state is an idempotent no-op, any other change is rejected.
 */
enum class TransferState(val wire: String) {
    QUEUED("queued"),
    VALIDATING("validating"),
    WAKING_PEER("wakingPeer"),
    CONNECTING("connecting"),
    AUTHENTICATING("authenticating"),
    NEGOTIATING("negotiating"),
    SENDING("sending"),
    RECEIVING("receiving"),
    VERIFYING("verifying"),
    COMMITTING("committing"),
    COMPLETED("completed"),
    FAILED("failed"),
    CANCELLED("cancelled");

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED

    companion object {
        fun fromWire(value: String): TransferState? = entries.firstOrNull { it.wire == value }
    }
}

enum class TransferDirection(val wire: String) { OUTBOUND("outbound"), INBOUND("inbound") }

/** User-visible content category. Large files are files whose size needs `largeFile`. */
enum class ContentKind(val wire: String) {
    TEXT("text"), OTP("otp"), IMAGE("image"), FILE("file");
    companion object { fun fromWire(value: String) = entries.firstOrNull { it.wire == value } }
}

/** Data-plane transport actually used. Only authenticated TCP v2 may carry payloads. */
enum class DataTransport(val wire: String) {
    NONE("none"), TCP_V2("tcpV2");
    companion object { fun fromWire(value: String) = entries.firstOrNull { it.wire == value } ?: NONE }
}

/** Stable transfer-domain failure codes. Platform exceptions are mapped into these. */
enum class TransferFailure(val wire: String, val retryable: Boolean) {
    PEER_UNTRUSTED("peer_untrusted", false),
    PEER_REVOKED("peer_revoked", false),
    KEY_UNAVAILABLE("key_unavailable", false),
    POLICY_BLOCKED("policy_blocked", false),
    NOT_NEGOTIATED("not_negotiated", true),
    CAPABILITY_UNSUPPORTED("capability_unsupported", false),
    PAYLOAD_TOO_LARGE("payload_too_large", false),
    PEER_UNREACHABLE("peer_unreachable", true),
    WAKE_FAILED("wake_failed", true),
    CONNECTION_TIMEOUT("connection_timeout", true),
    TRANSIENT_DISCONNECT("transient_disconnect", true),
    AUTHENTICATION_FAILED("authentication_failed", false),
    PROTOCOL_INCOMPATIBLE("protocol_incompatible", false),
    REPLAY_REJECTED("replay_rejected", false),
    INTEGRITY_FAILED("integrity_failed", false),
    IO_FAILED("io_failed", false),
    CANCELLED("cancelled", false),
    INTERRUPTED("interrupted", false),
    UNKNOWN("unknown", false);

    companion object { fun fromWire(value: String) = entries.firstOrNull { it.wire == value } }
}

/** A domain failure raised by transport ports; never carries payload or key material. */
class TransferException(val failure: TransferFailure, val detail: String = failure.wire) :
    Exception(detail)

data class TransitionResult(val from: TransferState, val to: TransferState, val legal: Boolean) {
    val changed: Boolean get() = legal && from != to
}

object TransferLifecycle {
    private val edges: Map<TransferState, Set<TransferState>> = mapOf(
        TransferState.QUEUED to setOf(TransferState.VALIDATING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.VALIDATING to setOf(TransferState.CONNECTING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.WAKING_PEER to setOf(TransferState.CONNECTING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.CONNECTING to setOf(TransferState.WAKING_PEER, TransferState.AUTHENTICATING,
            TransferState.NEGOTIATING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.AUTHENTICATING to setOf(TransferState.NEGOTIATING, TransferState.CONNECTING,
            TransferState.FAILED, TransferState.CANCELLED),
        TransferState.NEGOTIATING to setOf(TransferState.SENDING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.SENDING to setOf(TransferState.VERIFYING, TransferState.CONNECTING,
            TransferState.FAILED, TransferState.CANCELLED),
        TransferState.RECEIVING to setOf(TransferState.VERIFYING, TransferState.FAILED, TransferState.CANCELLED),
        TransferState.VERIFYING to setOf(TransferState.COMMITTING, TransferState.COMPLETED,
            TransferState.FAILED, TransferState.CANCELLED),
        // A commit is an atomic rename: it either lands or fails, it cannot be half-cancelled.
        TransferState.COMMITTING to setOf(TransferState.COMPLETED, TransferState.FAILED),
        TransferState.COMPLETED to emptySet(),
        TransferState.FAILED to emptySet(),
        TransferState.CANCELLED to emptySet()
    )

    /** Edges that represent a bounded retry before any payload byte has been written. */
    val retryEdges: Set<Pair<TransferState, TransferState>> = setOf(
        TransferState.AUTHENTICATING to TransferState.CONNECTING,
        TransferState.SENDING to TransferState.CONNECTING
    )

    fun allowedFrom(state: TransferState): Set<TransferState> = edges.getValue(state)

    fun isLegal(from: TransferState, to: TransferState): Boolean = to in edges.getValue(from)

    /** Same-state requests are idempotent no-ops; everything else must be a listed edge. */
    fun transition(from: TransferState, to: TransferState): TransitionResult =
        if (from == to) TransitionResult(from, to, legal = true)
        else TransitionResult(from, to, isLegal(from, to))
}

/** Metadata-only journal record. Never contains content, OTPs, keys, MACs or secrets. */
data class TransferRecord(
    val transferId: String,
    val peerRef: String,
    val direction: TransferDirection,
    val contentKind: ContentKind,
    val declaredSize: Long,
    val transport: DataTransport,
    val state: TransferState,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val startedAtMs: Long? = null,
    val completedAtMs: Long? = null,
    val retryCount: Int = 0,
    val failureCode: TransferFailure? = null,
    val integrityVerified: Boolean = false,
    val resumeSupported: Boolean = false,
    val payloadStarted: Boolean = false,
    val bytesTransferred: Long = 0
)
