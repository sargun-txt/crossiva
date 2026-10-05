package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaErrors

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
            failed(id, CrossivaError.INTERRUPTED, "short_read")
            return false
        }
        return journal.transition(id, TransferState.VERIFYING, "chunks_authenticated") != null
    }

    fun committing(id: String) = journal.transition(id, TransferState.COMMITTING, "atomic_commit") != null

    fun completed(id: String) =
        journal.transition(id, TransferState.COMPLETED, "delivered", integrityVerified = true) != null

    fun failed(id: String, failure: CrossivaError, reason: String = failure.code) {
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

        /** Receiver-side TCP v2 codec failures (shared fixture `mappings.frame`). */
        fun failureFor(reason: TcpFrameProtocol.Reason): CrossivaError = CrossivaErrors.frame(reason)
    }
}
