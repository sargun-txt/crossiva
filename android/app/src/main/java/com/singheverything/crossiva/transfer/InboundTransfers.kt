package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.TcpFrameProtocol

/**
 * Receive-side journal helper. A record is created only after the TCP v2 header MAC, timestamp,
 * direction and replay checks passed, so unauthenticated traffic never enters the journal.
 * Completion requires all bytes, every chunk's AEAD tag and (for files) the destination commit.
 */
class InboundTransfers(private val journal: TransferJournal) {

    fun begin(peerRef: String, kind: ContentKind, declaredSize: Long): String =
        journal.createInbound(peerRef, kind, declaredSize).transferId

    fun progress(id: String, bytes: Long) { journal.recordProgress(id, bytes) }

    /** All bytes arrived and every chunk authenticated. */
    fun verified(id: String, receivedBytes: Long, declaredSize: Long): Boolean {
        if (receivedBytes != declaredSize) {
            failed(id, TransferFailure.INTERRUPTED, "short_read")
            return false
        }
        return journal.transition(id, TransferState.VERIFYING, "chunks_authenticated") != null
    }

    fun committing(id: String) = journal.transition(id, TransferState.COMMITTING, "atomic_commit") != null

    fun completed(id: String) =
        journal.transition(id, TransferState.COMPLETED, "delivered", integrityVerified = true) != null

    fun failed(id: String, failure: TransferFailure, reason: String = failure.wire) {
        if (journal.get(id)?.state?.isTerminal == false) journal.transition(id, TransferState.FAILED, reason, failure)
    }

    fun cancelled(id: String) {
        if (journal.get(id)?.state?.isTerminal == false) journal.transition(id, TransferState.CANCELLED, "receiver_cancel")
    }

    companion object {
        fun kindFor(type: Byte, isOtp: Boolean = false): ContentKind = when (type) {
            TcpFrameProtocol.TYPE_IMAGE -> ContentKind.IMAGE
            TcpFrameProtocol.TYPE_FILE -> ContentKind.FILE
            else -> if (isOtp) ContentKind.OTP else ContentKind.TEXT
        }

        /** Maps TCP v2 codec failures to stable domain codes (shared fixture `frameErrorMapping`). */
        fun failureFor(reason: TcpFrameProtocol.Reason): TransferFailure = when (reason) {
            TcpFrameProtocol.Reason.LEGACY_PROTOCOL, TcpFrameProtocol.Reason.BAD_MAGIC,
            TcpFrameProtocol.Reason.MALFORMED_HEADER, TcpFrameProtocol.Reason.UNSUPPORTED_VERSION,
            TcpFrameProtocol.Reason.UNKNOWN_TYPE, TcpFrameProtocol.Reason.BAD_RESERVED,
            TcpFrameProtocol.Reason.INVALID_TOTAL_SIZE, TcpFrameProtocol.Reason.INVALID_CHUNK_SIZE,
            TcpFrameProtocol.Reason.INVALID_NAME_LENGTH, TcpFrameProtocol.Reason.INVALID_SESSION_ID,
            TcpFrameProtocol.Reason.INVALID_CONTROL_FRAME -> TransferFailure.PROTOCOL_INCOMPATIBLE
            TcpFrameProtocol.Reason.BAD_MAC, TcpFrameProtocol.Reason.WRONG_DIRECTION,
            TcpFrameProtocol.Reason.STALE_TIMESTAMP, TcpFrameProtocol.Reason.BAD_KEY,
            TcpFrameProtocol.Reason.WRONG_SETUP_SESSION -> TransferFailure.AUTHENTICATION_FAILED
            TcpFrameProtocol.Reason.REPLAYED -> TransferFailure.REPLAY_REJECTED
            TcpFrameProtocol.Reason.CHUNK_LENGTH_MISMATCH, TcpFrameProtocol.Reason.CHUNK_INDEX_OUT_OF_RANGE,
            TcpFrameProtocol.Reason.CHUNK_AUTHENTICATION_FAILED,
            TcpFrameProtocol.Reason.SOURCE_SIZE_MISMATCH -> TransferFailure.INTEGRITY_FAILED
            TcpFrameProtocol.Reason.INCOMPLETE -> TransferFailure.INTERRUPTED
        }
    }
}
