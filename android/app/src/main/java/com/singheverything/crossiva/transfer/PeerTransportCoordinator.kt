package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.TrustPhase
import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaErrors
import com.singheverything.crossiva.domain.CrossivaEvent
import com.singheverything.crossiva.domain.CrossivaException
import com.singheverything.crossiva.domain.SafeValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Stable peer reference. Only a one-way digest of the identity is journaled. */
data class PeerRef(val peerId: String) {
    val journalRef: String
        get() = MessageDigest.getInstance("SHA-256").digest(peerId.toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
}

/** Authenticated local data-plane endpoint (TCP v2 listener). */
data class PeerEndpoint(val host: String, val port: Int)

/** Something to send. Content lives only in memory for the lifetime of the transfer. */
sealed class OutgoingItem(val kind: ContentKind) {
    abstract val declaredSize: Long
    /** Bytes identifying an accidental re-trigger; hashed under a process key, never stored. */
    abstract fun dedupeIdentity(): ByteArray

    class Text(val text: String) : OutgoingItem(ContentKind.TEXT) {
        private val bytes = text.toByteArray(Charsets.UTF_8)
        override val declaredSize: Long get() = bytes.size.toLong()
        fun bytes(): ByteArray = bytes
        override fun dedupeIdentity() = bytes
    }

    class Otp(val code: String) : OutgoingItem(ContentKind.OTP) {
        private val bytes = code.toByteArray(Charsets.UTF_8)
        override val declaredSize: Long get() = bytes.size.toLong()
        fun bytes(): ByteArray = bytes
        override fun dedupeIdentity() = bytes
    }

    /** Image or file streamed from [open]; [identity] names the source (URI/path), not its bytes. */
    class Streamed(
        kind: ContentKind,
        val name: String?,
        override val declaredSize: Long,
        private val identity: String,
        val open: () -> InputStream
    ) : OutgoingItem(kind) {
        init { require(kind == ContentKind.IMAGE || kind == ContentKind.FILE) }
        override fun dedupeIdentity() = "$identity|$declaredSize|${name.orEmpty()}".toByteArray()
    }
}

enum class WakeReason(val wire: String) : com.singheverything.crossiva.domain.LogToken {
    TRANSFER("transfer");
    override val logToken: String get() = wire
}

/** The only information a cloud wake may carry. There is deliberately no content field. */
data class WakeRequest(val peerRef: String, val reason: WakeReason)

enum class AuthOutcome { VERIFIED, UNREACHABLE, UNVERIFIED, INCOMPATIBLE }

interface TrustPort {
    fun phase(): TrustPhase
    fun keyAvailable(): Boolean
    fun hybridMode(): Boolean
}

interface CapabilityPort { fun negotiated(peer: PeerRef): NegotiatedCapabilities? }

interface PayloadListener {
    /** Called immediately before the first authenticated payload byte is written. */
    fun onPayloadStarted()
    fun onProgress(bytesSent: Long)
}

/**
 * Local link: BLE may assist endpoint discovery/control, but [send] must use authenticated
 * TCP v2 only. Implementations throw [CrossivaException] with a domain failure.
 */
interface PeerLinkPort {
    suspend fun resolveEndpoint(peer: PeerRef, item: OutgoingItem): PeerEndpoint?
    /** Runs the authenticated setup_probe/setup_ack exchange, refreshing negotiated capabilities. */
    suspend fun authenticate(peer: PeerRef, endpoint: PeerEndpoint): AuthOutcome
    suspend fun send(peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener)
}

/** Payload-free cloud wake (control plane only). Returns false if it could not be requested. */
interface WakePort { suspend fun requestWake(request: WakeRequest): Boolean }

interface TransferPolicyPort {
    fun allows(item: OutgoingItem): Boolean
    fun preferFast(): Boolean
}

fun interface Sleeper { suspend fun sleep(ms: Long) }

data class SendTicket(val transferId: String, val duplicate: Boolean)

/**
 * The single entry point for sending. Application code calls [send]; the coordinator validates
 * trust and negotiated capabilities, picks the only permitted data plane (authenticated TCP v2),
 * uses BLE/cloud wake purely for control, bounds retries, classifies failures and reports every
 * step through the [TransferJournal]. It never falls back to plaintext, unauthenticated TCP or
 * cloud payload transport.
 */
class PeerTransportCoordinator(
    val journal: TransferJournal,
    private val trust: TrustPort,
    private val capabilities: CapabilityPort,
    private val link: PeerLinkPort,
    private val wake: WakePort,
    private val policy: TransferPolicyPort,
    private val scope: CoroutineScope,
    private val retry: RetryPolicy = RetryPolicy(),
    private val now: () -> Long = System::currentTimeMillis,
    private val sleeper: Sleeper = Sleeper { delay(it) },
    private val logger: TransferLogger = TransferLogger { },
    private val stepTimeoutMs: Long = 20_000
) {
    private val dedupe = DedupeGuard(retry.dedupeWindowMs, now)
    private val jobs = ConcurrentHashMap<String, Job>()
    private val dedupeKeys = ConcurrentHashMap<String, String>()
    private val revokedIds = ConcurrentHashMap.newKeySet<String>()
    /** Negotiated `maxConcurrentTransfers` is 1 on both platforms; sends are serialized. */
    private val sendMutex = Mutex()
    private val startLock = Any()

    fun send(item: OutgoingItem, peer: PeerRef): SendTicket {
        val key = dedupe.key(item.kind, item.dedupeIdentity())
        val created: TransferRecord
        val job: Job
        synchronized(startLock) {
            dedupe.existing(key)?.let { existing ->
                logger.event(CrossivaEvent.TRANSFER_DUPLICATE_SUPPRESSED, "id" to SafeValue.id(existing),
                    "code" to SafeValue.of(CrossivaError.DUPLICATE_SUPPRESSED), "kind" to SafeValue.of(item.kind))
                return SendTicket(existing, duplicate = true)
            }
            created = journal.createOutbound(peer.journalRef, item.kind, item.declaredSize)
            dedupe.bind(key, created.transferId)
            dedupeKeys[created.transferId] = key
            job = scope.launch(start = CoroutineStart.LAZY) { run(created.transferId, item, peer) }
            jobs[created.transferId] = job
        }
        job.invokeOnCompletion { jobs.remove(created.transferId) }
        job.start()
        return SendTicket(created.transferId, duplicate = false)
    }

    /** Cancels a transfer in any non-terminal state. Terminal transfers are unaffected. */
    fun cancel(transferId: String) {
        val job = jobs[transferId]
        if (job != null) job.cancel(CancellationException("user_cancel"))
        else if (journal.get(transferId)?.state?.isTerminal == false) {
            journal.transition(transferId, TransferState.CANCELLED, "user_cancel")
        }
    }

    /**
     * Trust changes take precedence over transfers. Revocation (or loss of trust) aborts every
     * active outbound transfer with a deterministic failure; nothing is reused afterwards.
     */
    fun onTrustChanged(phase: TrustPhase) {
        if (phase.isTrusted) return
        val code = if (phase == TrustPhase.REVOKED) CrossivaError.PEER_REVOKED else CrossivaError.PEER_UNTRUSTED
        dedupe.clear()
        for (record in journal.active()) {
            revokedIds += record.transferId
            journal.transition(record.transferId, TransferState.FAILED, "trust_${phase.name.lowercase()}", code)
            jobs[record.transferId]?.cancel(CancellationException(code.code))
        }
    }

    /** Suspends until [transferId] is terminal. */
    suspend fun await(transferId: String): TransferRecord {
        journal.snapshot.first { list -> list.any { it.transferId == transferId && it.state.isTerminal } }
        return checkNotNull(journal.get(transferId))
    }

    fun isActive(transferId: String): Boolean = jobs.containsKey(transferId)

    private suspend fun run(id: String, item: OutgoingItem, peer: PeerRef) {
        try {
            sendMutex.withLock { execute(id, item, peer) }
        } catch (e: Exception) {
            // Anything that surfaces after cancellation (closed sockets, aborted streams) is a
            // cancellation, never a transfer failure.
            if (e is CancellationException || !currentCoroutineContext().isActive) {
                withContext(NonCancellable) {
                    if (journal.get(id)?.state?.isTerminal == false) journal.transition(id, TransferState.CANCELLED, "cancelled")
                    releaseDedupe(id)
                }
                throw e as? CancellationException ?: CancellationException("cancelled")
            }
            // Ports should throw CrossivaException; anything else is still mapped, never surfaced raw.
            fail(id, CrossivaErrors.from(e), CrossivaErrors.detail(e))
        }
    }

    private fun fail(id: String, failure: CrossivaError, reason: String) {
        if (journal.get(id)?.state?.isTerminal == false) journal.transition(id, TransferState.FAILED, reason, failure)
        releaseDedupe(id)
    }

    /** A failed or cancelled send may be retried by the user immediately as a new transfer. */
    private fun releaseDedupe(id: String) {
        dedupeKeys.remove(id)?.let { dedupe.release(it, id) }
    }

    private fun step(id: String, to: TransferState, reason: String, transport: DataTransport? = null) {
        if (id in revokedIds) throw CancellationException("revoked")
        journal.transition(id, to, reason, transport = transport)
            ?: throw CrossivaException(CrossivaError.UNKNOWN, "illegal_transition")
    }

    private fun ensureTrusted() {
        val phase = trust.phase()
        if (phase == TrustPhase.REVOKED) throw CrossivaException(CrossivaError.PEER_REVOKED)
        if (!phase.isTrusted) throw CrossivaException(CrossivaError.PEER_UNTRUSTED)
    }

    private suspend fun execute(id: String, item: OutgoingItem, peer: PeerRef) {
        step(id, TransferState.VALIDATING, "start")
        TransferGates.preflight(trust.phase(), trust.keyAvailable(), policy.allows(item))
            ?.let { throw CrossivaException(it) }
        // Fail fast on known-unsupported items before waking or contacting the peer.
        capabilities.negotiated(peer)?.let { known ->
            TransferGates.capabilityGate(known, item.kind, item.declaredSize)?.let { throw CrossivaException(it) }
        }

        var attempt = 1
        var woke = false
        while (true) {
            ensureTrusted()
            step(id, TransferState.CONNECTING, if (attempt == 1) "resolve_endpoint" else "retry_$attempt")
            try {
                val endpoint = resolve(id, item, peer, wokeAlready = woke).also { woke = it.second }.first
                ensureTrusted()

                var negotiated = capabilities.negotiated(peer)
                if (negotiated == null) {
                    step(id, TransferState.AUTHENTICATING, "authenticated_setup")
                    val outcome = withTimeoutOrNull(stepTimeoutMs) { link.authenticate(peer, endpoint) }
                        ?: throw CrossivaException(CrossivaError.CONNECTION_TIMEOUT, "setup_timeout")
                    when (outcome) {
                        AuthOutcome.VERIFIED -> Unit
                        AuthOutcome.UNREACHABLE -> throw CrossivaException(CrossivaError.PEER_UNREACHABLE, "setup_unreachable")
                        AuthOutcome.UNVERIFIED -> throw CrossivaException(CrossivaError.AUTHENTICATION_FAILED, "setup_unverified")
                        AuthOutcome.INCOMPATIBLE -> throw CrossivaException(CrossivaError.PROTOCOL_INCOMPATIBLE, "setup_incompatible")
                    }
                    negotiated = capabilities.negotiated(peer)
                        ?: throw CrossivaException(CrossivaError.NOT_NEGOTIATED)
                }

                step(id, TransferState.NEGOTIATING, "capability_gate")
                ensureTrusted()
                TransferGates.capabilityGate(negotiated, item.kind, item.declaredSize)
                    ?.let { throw CrossivaException(it) }
                val chunk = ChunkPolicy.select(item.kind, item.declaredSize, negotiated.maxChunkSize, policy.preferFast())

                step(id, TransferState.SENDING, "payload", DataTransport.TCP_V2)
                logger.event(CrossivaEvent.TRANSPORT_SELECTED, "id" to SafeValue.id(id), "data" to SafeValue.of(DataTransport.TCP_V2),
                    "chunk" to SafeValue.of(chunk), "woke" to SafeValue.of(woke), "kind" to SafeValue.of(item.kind))
                link.send(peer, endpoint, item, chunk, object : PayloadListener {
                    override fun onPayloadStarted() {
                        ensureTrusted()
                        journal.markPayloadStarted(id)
                    }
                    override fun onProgress(bytesSent: Long) { journal.recordProgress(id, bytesSent) }
                })
                step(id, TransferState.VERIFYING, "payload_flushed")
                // Without negotiated receipts the receiver alone verifies integrity (GCM per chunk).
                step(id, TransferState.COMPLETED, "transmitted")
                return
            } catch (e: CancellationException) {
                throw e
            } catch (raw: Exception) {
                // Ports should throw CrossivaException; any other platform error is mapped here so
                // retry policy and UI only ever see domain codes.
                if (!currentCoroutineContext().isActive) throw CancellationException("cancelled")
                val e = raw as? CrossivaException ?: CrossivaException(CrossivaErrors.from(raw), CrossivaErrors.detail(raw))
                val started = journal.get(id)?.payloadStarted == true
                // Once payload bytes left, a transient fault is an interruption: never auto-resent.
                val failure = if (started && e.error.retryable) CrossivaError.INTERRUPTED else e.error
                if (failure == CrossivaError.CANCELLED) throw CancellationException("cancelled")
                if (!retry.shouldRetry(failure, attempt, started)) throw CrossivaException(failure, e.detail)
                journal.recordRetry(id, failure)
                sleeper.sleep(retry.backoffMs(attempt))
                attempt++
            }
        }
    }

    /** Resolves a local endpoint, requesting at most one payload-free wake per transfer. */
    private suspend fun resolve(id: String, item: OutgoingItem, peer: PeerRef, wokeAlready: Boolean): Pair<PeerEndpoint, Boolean> {
        val direct = withTimeoutOrNull(stepTimeoutMs) { link.resolveEndpoint(peer, item) }
        if (direct != null) return direct to wokeAlready
        if (wokeAlready || !TransferGates.wakePermitted(trust.phase(), trust.hybridMode(), capabilities.negotiated(peer)))
            throw CrossivaException(CrossivaError.PEER_UNREACHABLE)

        step(id, TransferState.WAKING_PEER, "cloud_wake")
        val requested = runCatching { wake.requestWake(WakeRequest(peer.journalRef, WakeReason.TRANSFER)) }
            .getOrElse { if (it is CancellationException) throw it else false }
        logger.event(CrossivaEvent.WAKE_REQUESTED, "id" to SafeValue.id(id), "reason" to SafeValue.of(WakeReason.TRANSFER),
            "accepted" to SafeValue.of(requested))
        if (!requested) throw CrossivaException(CrossivaError.WAKE_FAILED)

        val deadline = now() + retry.wakeWaitMs
        while (now() < deadline) {
            ensureTrusted()
            withTimeoutOrNull(stepTimeoutMs) { link.resolveEndpoint(peer, item) }?.let { endpoint ->
                step(id, TransferState.CONNECTING, "woken")
                return endpoint to true
            }
            sleeper.sleep(retry.endpointPollMs)
        }
        throw CrossivaException(CrossivaError.PEER_UNREACHABLE, "wake_timeout")
    }
}
