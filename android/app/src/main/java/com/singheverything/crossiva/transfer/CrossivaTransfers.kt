package com.singheverything.crossiva.transfer

import android.content.Context
import com.singheverything.crossiva.CloudAuth
import com.singheverything.crossiva.CrossivaSender
import com.singheverything.crossiva.DeviceManager
import com.singheverything.crossiva.FirestoreManager
import com.singheverything.crossiva.LocalSyncManager
import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.PeerCapabilityStore
import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TcpSetupVerification
import com.singheverything.crossiva.TrustPhase
import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaErrors
import com.singheverything.crossiva.domain.CrossivaEvent
import com.singheverything.crossiva.domain.CrossivaException
import com.singheverything.crossiva.domain.CrossivaLog
import com.singheverything.crossiva.domain.SafeValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayInputStream
import kotlin.coroutines.resume

/**
 * Android wiring for [PeerTransportCoordinator]. Application code sends with [send] and
 * observes [journal]; it never opens sockets, drives BLE, or triggers wakes itself.
 */
object CrossivaTransfers {
    private const val JOURNAL_PREFS = "crossiva_transfer_journal"
    private const val JOURNAL_KEY = "journal_v1"

    @Volatile private var instance: PeerTransportCoordinator? = null
    @Volatile private var inbound: InboundTransfers? = null

    private val safeLogger = TransferLogger { line -> CrossivaLog.sink(line) }

    /** Idempotent. Called at process start; reconciles transfers interrupted by the last exit. */
    @Synchronized
    fun init(context: Context): PeerTransportCoordinator {
        instance?.let { return it }
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE)
        val store = object : TransferJournalStore {
            override fun load(): String? = prefs.getString(JOURNAL_KEY, null)
            override fun save(json: String) { prefs.edit().putString(JOURNAL_KEY, json).apply() }
        }
        val journal = TransferJournal(store, logger = safeLogger)
        journal.reconcileAfterRestart()
        val coordinator = PeerTransportCoordinator(
            journal = journal,
            trust = AndroidTrustPort(app),
            capabilities = object : CapabilityPort {
                override fun negotiated(peer: PeerRef): NegotiatedCapabilities? = PeerCapabilityStore.negotiatedFor(peer.peerId)
            },
            link = AndroidPeerLink(app),
            wake = AndroidCloudWake(app),
            policy = object : TransferPolicyPort {
                override fun allows(item: OutgoingItem): Boolean = true
                override fun preferFast(): Boolean = DeviceManager.isUltraFastModeEnabled(app)
            },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            logger = safeLogger
        )
        inbound = InboundTransfers(journal)
        instance = coordinator
        return coordinator
    }

    fun coordinator(context: Context): PeerTransportCoordinator = instance ?: init(context)

    fun inbound(context: Context): InboundTransfers { coordinator(context); return checkNotNull(inbound) }

    /** Current paired Mac, or null when there is no trusted peer identity. */
    fun currentPeer(context: Context): PeerRef? =
        DeviceManager.getPairedMacDeviceId(context)?.takeIf { it.isNotBlank() }?.let(::PeerRef)

    /** Journal reference for inbound records; never the raw identity. */
    fun peerJournalRef(context: Context): String = currentPeer(context)?.journalRef ?: "unknown"

    /**
     * Sends [item] to the paired Mac. Without a paired peer identity the request is still
     * journaled and fails closed as `peer_untrusted`.
     */
    fun send(context: Context, item: OutgoingItem): SendTicket =
        coordinator(context).send(item, currentPeer(context) ?: PeerRef(""))

    fun cancel(context: Context, transferId: String) = coordinator(context).cancel(transferId)

    private val lastNegotiationAttemptMs = java.util.concurrent.atomic.AtomicLong(0)
    const val RENEGOTIATE_MIN_INTERVAL_MS = 10_000L

    /**
     * Re-runs the authenticated setup exchange when the Mac signals an upcoming transfer
     * (authenticated BLE `ping`). Only Android can initiate setup, so this is how a restarted
     * Mac regains negotiated capabilities. Rate-limited; never runs for an untrusted peer and
     * never changes trust except through the existing local-ready transition.
     */
    suspend fun refreshNegotiation(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val app = context.applicationContext
        val peer = currentPeer(app) ?: return false
        if (!DeviceManager.currentTrustPhase(app).isTrusted) return false
        val last = lastNegotiationAttemptMs.get()
        if (nowMs - last < RENEGOTIATE_MIN_INTERVAL_MS || !lastNegotiationAttemptMs.compareAndSet(last, nowMs)) return false
        val ip = DeviceManager.getMacLocalIp(app) ?: return false
        val port = DeviceManager.getMacLocalPort(app)
        if (!withContext(Dispatchers.IO) { LocalSyncManager.probeLan(ip, port, "renegotiate") }) return false
        return AndroidPeerLink(app).authenticate(peer, PeerEndpoint(ip, port)) == AuthOutcome.VERIFIED
    }

    /** Called by [DeviceManager] on every trust change; safe before [init]. */
    fun onTrustChanged(phase: TrustPhase) { instance?.onTrustChanged(phase) }
}

private class AndroidTrustPort(private val context: Context) : TrustPort {
    override fun phase(): TrustPhase = DeviceManager.currentTrustPhase(context)
    override fun keyAvailable(): Boolean = !DeviceManager.getEncryptionKey(context).isNullOrEmpty()
    override fun hybridMode(): Boolean = DeviceManager.getSyncMode(context) == "hybrid"
}

/**
 * Control assist (BLE endpoint resolution, BLE wakeup ping) plus the only data plane:
 * authenticated TCP v2 via [CrossivaSender]. No BLE payload, Firebase or plaintext path exists.
 */
private class AndroidPeerLink(private val context: Context) : PeerLinkPort {
    override suspend fun resolveEndpoint(peer: PeerRef, item: OutgoingItem): PeerEndpoint? = withContext(Dispatchers.IO) {
        if (!LocalSyncManager.isWifiConnected(context)) return@withContext null
        val ip = LocalSyncManager.resolveMacIpViaBle(context) ?: DeviceManager.getMacLocalIp(context)
        val port = DeviceManager.getMacLocalPort(context)
        if (ip == null || !LocalSyncManager.probeLan(ip, port, "coordinator")) return@withContext null
        // Control-plane hint only: tells the Mac a transfer of this size/type is coming.
        LocalSyncManager.sendBleWakeup(context, ip, item.declaredSize, item.kind.wire)
        PeerEndpoint(ip, port)
    }

    override suspend fun authenticate(peer: PeerRef, endpoint: PeerEndpoint): AuthOutcome = withContext(Dispatchers.IO) {
        val key = DeviceManager.getEncryptionKey(context).orEmpty()
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "unknown"
        val result = TcpSetupVerification.verify(endpoint.host, endpoint.port, key, peerIdentity = peer.peerId, appVersion = version)
        CrossivaErrors.setup(result)?.let { error ->
            CrossivaLog.emit(CrossivaEvent.TCP_AUTH_REJECTED, "role" to SafeValue.reason("setup_initiator"), "code" to SafeValue.of(error))
        } ?: CrossivaLog.emit(CrossivaEvent.TCP_AUTH_OK, "role" to SafeValue.reason("setup_initiator"))
        when (result) {
            TcpSetupVerification.Result.VERIFIED -> {
                // First authenticated exchange after pairing advances readiness through the trust machine.
                if (DeviceManager.currentTrustPhase(context) == TrustPhase.TRUSTED)
                    DeviceManager.markLocalReady(context, "authenticated_setup_ack")
                AuthOutcome.VERIFIED
            }
            TcpSetupVerification.Result.UNREACHABLE -> AuthOutcome.UNREACHABLE
            TcpSetupVerification.Result.INCOMPATIBLE -> AuthOutcome.INCOMPATIBLE
            TcpSetupVerification.Result.UNVERIFIED -> AuthOutcome.UNVERIFIED
        }
    }

    override suspend fun send(peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener) {
        val key = DeviceManager.getEncryptionKey(context)
            ?: throw CrossivaException(CrossivaError.KEY_UNAVAILABLE)
        AndroidTransferWire.send(endpoint.host, endpoint.port, key, item, chunkSize, listener)
    }
}

/**
 * The Android data plane: one authenticated TCP v2 transfer per item via [CrossivaSender], with
 * platform exceptions mapped to stable [CrossivaError] codes. Separated for loopback tests.
 */
internal object AndroidTransferWire {
    suspend fun send(host: String, port: Int, hexKey: String, item: OutgoingItem, chunkSize: Int,
                     listener: PayloadListener, connectMs: Int = 3_000) {
        val (type, name, source) = when (item) {
            is OutgoingItem.Text -> Triple(TcpFrameProtocol.TYPE_TEXT, null, { ByteArrayInputStream(item.bytes()) })
            is OutgoingItem.Otp -> Triple(TcpFrameProtocol.TYPE_TEXT, null, { ByteArrayInputStream(item.bytes()) })
            is OutgoingItem.Streamed -> Triple(
                if (item.kind == ContentKind.IMAGE) TcpFrameProtocol.TYPE_IMAGE else TcpFrameProtocol.TYPE_FILE,
                item.name, item.open)
        }
        try {
            CrossivaSender.sendAuthenticated(host, port, type, name, item.declaredSize, chunkSize, hexKey,
                source = { try { source() } catch (e: Exception) { throw CrossivaException(CrossivaError.IO_FAILED, "source_open") } },
                onPayloadStarted = listener::onPayloadStarted,
                onBytes = listener::onProgress,
                connectMs = connectMs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A cancelled send unwinds through socket/stream errors; report it as cancellation.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            throw mapFailure(e)
        }
    }

    /** Sender-side mapping into the domain model; frame size mismatches are local read errors. */
    internal fun mapFailure(e: Exception): CrossivaException = when (e) {
        is CrossivaException -> e
        is TcpFrameProtocol.FrameException ->
            CrossivaException(CrossivaErrors.frame(e.reason, sender = true), "frame_${e.reason.name.lowercase()}")
        // Malformed pairing key material: fail closed, never send.
        is IllegalArgumentException -> CrossivaException(CrossivaError.KEY_UNAVAILABLE, "bad_key")
        // A generic I/O fault becomes `interrupted` in the coordinator once payload started.
        else -> CrossivaException(CrossivaErrors.from(e), CrossivaErrors.detail(e))
    }
}

/**
 * Payload-free wake: writes a `wakeRequests` control document (pairing, author UID, server
 * timestamp, reason). The Function resolves the other pairing member and sends a content-free
 * FCM `peer_wake`. Only used in hybrid mode for `backgroundReady` peers.
 */
private class AndroidCloudWake(private val context: Context) : WakePort {
    override suspend fun requestWake(request: WakeRequest): Boolean {
        if (DeviceManager.getSyncMode(context) != "hybrid") return false
        val pairingId = DeviceManager.getPairingId(context) ?: return false
        return suspendCancellableCoroutine { continuation ->
            CloudAuth.withUid(context, onFailure = {
                CrossivaLog.cloudError("wake_auth", it)
                if (continuation.isActive) continuation.resume(false)
            }) { uid ->
                runCatching {
                    FirestoreManager.getDb(context).collection("wakeRequests").add(hashMapOf(
                        "pairingId" to pairingId,
                        "sourceUid" to uid,
                        "reason" to request.reason.wire,
                        "timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp()
                    )).addOnCompleteListener { task ->
                        task.exception?.let { CrossivaLog.cloudError("wake_request", it) }
                        if (continuation.isActive) continuation.resume(task.isSuccessful)
                    }
                }.onFailure {
                    CrossivaLog.cloudError("wake_request", it)
                    if (continuation.isActive) continuation.resume(false)
                }
            }
        }
    }
}
