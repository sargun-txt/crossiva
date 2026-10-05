package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.TrustPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic fake transport harness. Nothing here touches sockets, BLE or Firebase; every
 * fault the real stack can produce is scripted, and every observable side effect is recorded
 * in [events] so tests can assert ordering invariants (e.g. "no payload before negotiation").
 */
class TransferSimulation(
    phase: TrustPhase = TrustPhase.LOCAL_READY,
    var hybrid: Boolean = false,
    initialCaps: NegotiatedCapabilities? = baselineCaps(),
    val retry: RetryPolicy = RetryPolicy(),
    stepTimeoutMs: Long = 5_000,
    store: TransferJournalStore = InMemoryJournalStore()
) {
    companion object {
        fun baselineCaps(maxChunk: Int = 4 * 1024 * 1024) = NegotiatedCapabilities(
            setOf("bleControl", "cloudWake", "tcpV2"), setOf("file", "image", "largeFile", "otp", "text"),
            setOf("backgroundWake", "clipboardHistory", "semanticOtp", "transferReceipts"),
            128L * 1024 * 1024, maxChunk, 64L * 1024 * 1024 * 1024, 1)

        fun textOnlyCaps() = NegotiatedCapabilities(setOf("bleControl", "tcpV2"), setOf("text"), emptySet(),
            1024, 1024 * 1024, 1024, 1)

        val peer = PeerRef("mac-peer-1")
        val endpoint = PeerEndpoint("192.0.2.10", 8765)
    }

    val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val clock = AtomicLong(1_700_000_000_000)
    val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile var phase: TrustPhase = phase
    @Volatile var keyAvailable = true
    @Volatile var policyAllowed = true
    @Volatile var preferFast = false
    val capsByPeer = java.util.concurrent.ConcurrentHashMap<String, NegotiatedCapabilities>().apply {
        initialCaps?.let { put(peer.peerId, it) }
    }

    /** Scripted link behaviour. Each list is consumed per call; when empty, the default applies. */
    val resolveScript: MutableList<suspend () -> PeerEndpoint?> = Collections.synchronizedList(mutableListOf())
    var defaultResolve: suspend () -> PeerEndpoint? = { endpoint }
    val authScript: MutableList<suspend () -> AuthOutcome> = Collections.synchronizedList(mutableListOf())
    var capsGrantedOnAuth: NegotiatedCapabilities? = baselineCaps()
    val sendScript: MutableList<suspend (PayloadListener) -> Unit> = Collections.synchronizedList(mutableListOf())
    var defaultSend: suspend (PayloadListener) -> Unit = { l -> l.onPayloadStarted(); l.onProgress(1) }
    var wakeResult: suspend () -> Boolean = { true }
    /** When set, a successful wake makes the endpoint resolvable after this virtual delay. */
    var wakeMakesReachableAfterMs: Long? = null
    @Volatile private var reachableAt: Long? = null

    val trustPort = object : TrustPort {
        override fun phase() = this@TransferSimulation.phase
        override fun keyAvailable() = this@TransferSimulation.keyAvailable
        override fun hybridMode() = hybrid
    }
    val capabilityPort = object : CapabilityPort {
        override fun negotiated(peer: PeerRef) = capsByPeer[peer.peerId]
    }
    val link = object : PeerLinkPort {
        override suspend fun resolveEndpoint(peer: PeerRef, item: OutgoingItem): PeerEndpoint? {
            events += "resolve"
            reachableAt?.let { if (clock.get() >= it) return endpoint }
            val step = synchronized(resolveScript) { resolveScript.removeFirstOrNull() } ?: defaultResolve
            return step()
        }
        override suspend fun authenticate(peer: PeerRef, endpoint: PeerEndpoint): AuthOutcome {
            events += "authenticate"
            val outcome = (synchronized(authScript) { authScript.removeFirstOrNull() } ?: { AuthOutcome.VERIFIED })()
            if (outcome == AuthOutcome.VERIFIED) capsGrantedOnAuth?.let { capsByPeer[peer.peerId] = it; events += "negotiated" }
            return outcome
        }
        override suspend fun send(peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener) {
            val negotiated = capsByPeer[peer.peerId] != null
            events += "send kind=${item.kind.wire} chunk=$chunkSize negotiated=$negotiated trusted=${phase.isTrusted}"
            val step = synchronized(sendScript) { sendScript.removeFirstOrNull() } ?: defaultSend
            step(object : PayloadListener {
                override fun onPayloadStarted() { events += "payload_started"; listener.onPayloadStarted() }
                override fun onProgress(bytesSent: Long) = listener.onProgress(bytesSent)
            })
            events += "payload_flushed"
        }
    }
    val wakes: MutableList<WakeRequest> = Collections.synchronizedList(mutableListOf())
    val wakePort = object : WakePort {
        override suspend fun requestWake(request: WakeRequest): Boolean {
            wakes += request; events += "wake"
            val ok = wakeResult()
            if (ok) wakeMakesReachableAfterMs?.let { reachableAt = clock.get() + it }
            return ok
        }
    }
    val policyPort = object : TransferPolicyPort {
        override fun allows(item: OutgoingItem) = policyAllowed
        override fun preferFast() = this@TransferSimulation.preferFast
    }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    var journalStore: TransferJournalStore = store
    val journal = TransferJournal(store, now = { clock.get() }, logger = { logs += it })
    val sleeper = Sleeper { ms -> clock.addAndGet(ms); yield() }
    val coordinator = PeerTransportCoordinator(journal, trustPort, capabilityPort, link, wakePort, policyPort,
        scope, retry, now = { clock.get() }, sleeper = sleeper, logger = { logs += it }, stepTimeoutMs = stepTimeoutMs)

    fun awaitTerminal(id: String, timeoutMs: Long = 5_000): TransferRecord = runBlocking {
        withTimeout(timeoutMs) { coordinator.await(id) }
    }

    fun send(item: OutgoingItem) = coordinator.send(item, peer)

    fun close() = scope.cancel()

    /** A suspension point a test can open from outside, to interleave races deterministically. */
    class Gate { private val d = CompletableDeferred<Unit>(); suspend fun pass() = d.await(); fun open() { d.complete(Unit) } }

    fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) = runBlocking {
        withTimeout(timeoutMs) { while (!condition()) delay(2) }
    }
}
