package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.domain.CrossivaError

import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TcpReplayCache
import com.singheverything.crossiva.TcpTestSupport
import com.singheverything.crossiva.TrustPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android sender → (Mac-equivalent) receiver over real loopback TCP: the production coordinator
 * and [AndroidTransferWire] send; the receiver verifies with the real TCP v2 codec and journals
 * inbound records exactly as the platform receivers do.
 */
class CoordinatorWireIntegrationTest {
    private val random = SecureRandom()
    private val rootKey = ByteArray(32).also { random.nextBytes(it) }
    private val hexKey = TcpTestSupport.hexOf(rootKey)
    private val server = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
    private val executor = Executors.newCachedThreadPool()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val caps = NegotiatedCapabilities(setOf("bleControl", "tcpV2"), setOf("file", "image", "largeFile", "otp", "text"),
        emptySet(), 128L * 1024 * 1024, 4 * 1024 * 1024, 64L * 1024 * 1024 * 1024, 1)
    private val peer = PeerRef("mac-under-test")
    private val payloadStarted = AtomicBoolean(false)
    private val senderJournal = TransferJournal(InMemoryJournalStore())
    private val receiverJournal = TransferJournal(InMemoryJournalStore())
    private val inbound = InboundTransfers(receiverJournal)

    @After fun tearDown() { scope.cancel(); server.close(); executor.shutdownNow() }

    private fun coordinator(preferFast: Boolean = false, key: String = hexKey) = PeerTransportCoordinator(
        senderJournal,
        trust = object : TrustPort { override fun phase() = TrustPhase.LOCAL_READY; override fun keyAvailable() = true; override fun hybridMode() = false },
        capabilities = object : CapabilityPort { override fun negotiated(peer: PeerRef) = caps },
        link = object : PeerLinkPort {
            override suspend fun resolveEndpoint(peer: PeerRef, item: OutgoingItem) = PeerEndpoint("127.0.0.1", server.localPort)
            override suspend fun authenticate(peer: PeerRef, endpoint: PeerEndpoint) = AuthOutcome.VERIFIED
            override suspend fun send(peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener) =
                AndroidTransferWire.send(endpoint.host, endpoint.port, key, item, chunkSize, object : PayloadListener {
                    override fun onPayloadStarted() { payloadStarted.set(true); listener.onPayloadStarted() }
                    override fun onProgress(bytesSent: Long) = listener.onProgress(bytesSent)
                })
        },
        wake = object : WakePort { override suspend fun requestWake(request: WakeRequest) = false },
        policy = object : TransferPolicyPort { override fun allows(item: OutgoingItem) = true; override fun preferFast() = preferFast },
        scope = scope)

    /** Receiver mirroring CrossivaServer/AndroidTcpReceiver: journal only after an authenticated header. */
    private data class Received(val wire: ByteArray, val plaintext: ByteArray?, val inboundId: String?, val firstByteAfterStart: Boolean)

    private fun receiveOnce(cache: TcpReplayCache? = TcpReplayCache(), slow: Boolean = false): java.util.concurrent.Future<Received> =
        executor.submit(Callable {
            server.accept().use { socket ->
                val inp = socket.getInputStream()
                val first = inp.read()
                val startedBeforeFirstByte = payloadStarted.get()
                val rest = if (slow) { Thread.sleep(300); readSome(inp) } else inp.readBytes()
                val wire = byteArrayOf(first.toByte()) + rest
                var inboundId: String? = null
                val plaintext = try {
                    val stream = ByteArrayInputStream(wire)
                    val header = TcpFrameProtocol.readVerifiedHeader(stream, rootKey, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC,
                        System.currentTimeMillis(), cache)
                    inboundId = inbound.begin("android", InboundTransfers.kindFor(header.type), header.totalSize)
                    val out = ByteArrayOutputStream()
                    val received = TcpFrameProtocol.readChunks(stream, header, rootKey) { out.write(it) }
                    if (inbound.verified(inboundId, received, header.totalSize) && inbound.committing(inboundId)) inbound.completed(inboundId)
                    out.toByteArray()
                } catch (e: TcpFrameProtocol.FrameException) {
                    inboundId?.let { inbound.failed(it, InboundTransfers.failureFor(e.reason)) }
                    null
                }
                Received(wire, plaintext, inboundId, startedBeforeFirstByte)
            }
        })

    private fun readSome(inp: InputStream): ByteArray {
        val buffer = ByteArray(64 * 1024); val out = ByteArrayOutputStream()
        while (true) { val n = try { inp.read(buffer) } catch (_: Exception) { -1 }; if (n < 0) break; out.write(buffer, 0, n) }
        return out.toByteArray()
    }

    private fun await(c: PeerTransportCoordinator, id: String) = runBlocking { withTimeout(30_000) { c.await(id) } }

    @Test fun textTravelsAuthenticatedAndEncryptedEndToEnd() {
        val c = coordinator()
        val received = receiveOnce()
        val text = "clipboard secret ${random.nextInt()}"
        val sent = await(c, c.send(OutgoingItem.Text(text), peer).transferId)
        val r = received.get(30, TimeUnit.SECONDS)
        assertEquals(TransferState.COMPLETED, sent.state)
        assertTrue("payload callback fired before the first byte reached the wire", r.firstByteAfterStart)
        assertArrayEquals(text.toByteArray(), r.plaintext)
        assertFalse("plaintext never on the wire", String(r.wire, Charsets.ISO_8859_1).contains(text))
        val inboundRecord = receiverJournal.get(r.inboundId!!)!!
        assertEquals(TransferState.COMPLETED, inboundRecord.state)
        assertTrue(inboundRecord.integrityVerified)
        assertEquals(text.toByteArray().size.toLong(), inboundRecord.declaredSize)
    }

    @Test fun largeFileUsesFastChunksAndArrivesIntact() {
        val c = coordinator(preferFast = true)
        val bytes = ByteArray(9 * 1024 * 1024 + 7).also { random.nextBytes(it) }
        val received = receiveOnce()
        val item = OutgoingItem.Streamed(ContentKind.FILE, "video.mov", bytes.size.toLong(), "file:///video.mov") { ByteArrayInputStream(bytes) }
        val sent = await(c, c.send(item, peer).transferId)
        val r = received.get(30, TimeUnit.SECONDS)
        assertEquals(TransferState.COMPLETED, sent.state)
        assertArrayEquals(bytes, r.plaintext)
        assertEquals(4 * 1024 * 1024, java.nio.ByteBuffer.wrap(r.wire).getInt(16))
        assertEquals(bytes.size.toLong(), sent.bytesTransferred)
    }

    @Test fun wrongKeyIsRejectedByReceiverAndNeverJournaledInbound() {
        val c = coordinator(key = TcpTestSupport.hexOf(ByteArray(32).also { random.nextBytes(it) }))
        val received = receiveOnce()
        val sent = await(c, c.send(OutgoingItem.Text("forged"), peer).transferId)
        val r = received.get(30, TimeUnit.SECONDS)
        assertEquals(null, r.plaintext)
        assertEquals(null, r.inboundId)
        assertTrue("unauthenticated traffic never enters the receiver journal", receiverJournal.all().isEmpty())
        // Without receipts the sender only claims transmission, never verified delivery.
        assertEquals(TransferState.COMPLETED, sent.state)
        assertFalse(sent.integrityVerified)
    }

    @Test fun replayedWireIsRejectedAsReplay() {
        val cache = TcpReplayCache()
        val c = coordinator()
        val received = receiveOnce(cache)
        await(c, c.send(OutgoingItem.Text("once"), peer).transferId)
        val wire = received.get(30, TimeUnit.SECONDS).wire
        val replay = TcpTestSupport.receive(wire, rootKey, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC, System.currentTimeMillis(), cache)
        assertEquals(TcpTestSupport.Outcome.Rejected(TcpFrameProtocol.Reason.REPLAYED), replay)
        assertEquals(CrossivaError.REPLAY_REJECTED, InboundTransfers.failureFor(TcpFrameProtocol.Reason.REPLAYED))
    }

    @Test fun cancelMidStreamClosesSocketAndReceiverSeesInterruption() {
        val c = coordinator()
        val received = receiveOnce(slow = true)
        val endless = object : InputStream() { override fun read() = 7; override fun read(b: ByteArray, off: Int, len: Int): Int { java.util.Arrays.fill(b, off, off + len, 7); return len } }
        val item = OutgoingItem.Streamed(ContentKind.FILE, "huge.bin", 2L * 1024 * 1024 * 1024, "huge") { endless }
        val ticket = c.send(item, peer)
        runBlocking { withTimeout(10_000) { while (senderJournal.get(ticket.transferId)?.payloadStarted != true) kotlinx.coroutines.delay(5) } }
        c.cancel(ticket.transferId)
        val record = await(c, ticket.transferId)
        assertEquals(TransferState.CANCELLED, record.state)
        val r = received.get(30, TimeUnit.SECONDS)
        assertEquals(null, r.plaintext)
        // Depending on timing the receiver saw either no complete authenticated header (then
        // nothing is journaled at all) or a header followed by a truncated stream.
        r.inboundId?.let { id ->
            val inboundRecord = receiverJournal.get(id)!!
            assertEquals(TransferState.FAILED, inboundRecord.state)
            assertTrue(inboundRecord.failureCode == CrossivaError.INTERRUPTED || inboundRecord.failureCode == CrossivaError.INTEGRITY_FAILED)
            assertFalse(inboundRecord.integrityVerified)
        }
        assertTrue("a cancelled stream never completes at the receiver",
            receiverJournal.all().none { it.state == TransferState.COMPLETED })
    }

    @Test fun unreachablePortIsClassifiedAndRetriedWithoutPayload() {
        val closed = ServerSocket(0).also { it.close() }.localPort
        val c = PeerTransportCoordinator(senderJournal,
            trust = object : TrustPort { override fun phase() = TrustPhase.LOCAL_READY; override fun keyAvailable() = true; override fun hybridMode() = false },
            capabilities = object : CapabilityPort { override fun negotiated(peer: PeerRef) = caps },
            link = object : PeerLinkPort {
                override suspend fun resolveEndpoint(peer: PeerRef, item: OutgoingItem) = PeerEndpoint("127.0.0.1", closed)
                override suspend fun authenticate(peer: PeerRef, endpoint: PeerEndpoint) = AuthOutcome.VERIFIED
                override suspend fun send(peer: PeerRef, endpoint: PeerEndpoint, item: OutgoingItem, chunkSize: Int, listener: PayloadListener) =
                    AndroidTransferWire.send(endpoint.host, endpoint.port, hexKey, item, chunkSize, listener, connectMs = 500)
            },
            wake = object : WakePort { override suspend fun requestWake(request: WakeRequest) = false },
            policy = object : TransferPolicyPort { override fun allows(item: OutgoingItem) = true; override fun preferFast() = false },
            scope = scope, sleeper = Sleeper { })
        val record = await(c, c.send(OutgoingItem.Text("nobody"), peer).transferId)
        assertEquals(CrossivaError.PEER_UNREACHABLE, record.failureCode)
        assertEquals(RetryPolicy().maxAttempts - 1, record.retryCount)
        assertFalse(record.payloadStarted)
    }
}
