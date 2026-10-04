package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TcpSetupVerificationTest {
    private val key = ByteArray(32) { (it + 1).toByte() }
    private val hexKey = TcpTestSupport.hexOf(key)
    private val now = 1_800_000_000_000L
    private fun ack(probe: TcpFrameProtocol.Header, session: ByteArray = probe.sessionId,
                    timestamp: Long = probe.timestampMs, direction: Byte = TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID,
                    manifest: CapabilityManifest = CapabilityManifest.local("test-mac").copy(platform = "macos")) =
        TcpFrameProtocol.Header(TcpFrameProtocol.TYPE_SETUP_ACK, direction, 0,
            TcpFrameProtocol.MIN_CHUNK_SIZE, timestamp, session,
            manifest.canonicalJson().toByteArray())
    private fun wire(h: TcpFrameProtocol.Header) = TcpFrameProtocol.encodeHeader(h, TcpFrameProtocol.authKey(key))
    private fun read(bytes: ByteArray, direction: Byte, cache: TcpReplayCache? = null, at: Long = now) =
        TcpFrameProtocol.readVerifiedHeader(ByteArrayInputStream(bytes), key, direction, at, cache)
    private fun reject(reason: TcpFrameProtocol.Reason, action: () -> Unit) {
        try { action(); fail("expected $reason") } catch (e: TcpFrameProtocol.FrameException) {
            assertEquals(reason, e.reason)
        }
    }
    private fun exchange(handler: (Socket) -> Unit): TcpSetupVerification.Result {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val task = executor.submit(Callable { server.accept().use { handler(it) } })
                val result = TcpSetupVerification.verify("127.0.0.1", server.localPort, hexKey, 200)
                task.get(3, TimeUnit.SECONDS)
                return result
            } finally { executor.shutdownNow() }
        }
    }
    private fun receiveProbe(socket: Socket) = TcpFrameProtocol.readVerifiedHeader(
        socket.getInputStream(), key, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC,
        System.currentTimeMillis(), TcpReplayCache())

    @Test fun validProbeAndAckUseSameExchangeWithNoPayload() {
        val probe = TcpSetupVerification.probeHeader(now)
        val accepted = read(wire(probe), TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC, TcpReplayCache())
        val receivedAck = read(wire(ack(accepted)), TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID)
        TcpSetupVerification.validateAck(receivedAck, probe)
        assertTrue(wire(probe).size > 78)
        assertTrue(wire(receivedAck).size > 78)
        assertEquals(0L, TcpFrameProtocol.chunkCount(probe))
        assertArrayEquals(probe.sessionId, receivedAck.sessionId)
    }
    @Test fun badProbeHmacRejected() {
        val bytes = wire(TcpSetupVerification.probeHeader(now)).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        reject(TcpFrameProtocol.Reason.BAD_MAC) { read(bytes, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC) }
    }
    @Test fun replayedProbeRejected() {
        val bytes = wire(TcpSetupVerification.probeHeader(now)); val cache = TcpReplayCache()
        read(bytes, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC, cache)
        reject(TcpFrameProtocol.Reason.REPLAYED) { read(bytes, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC, cache) }
    }
    @Test fun staleProbeRejected() {
        val bytes = wire(TcpSetupVerification.probeHeader(now - TcpFrameProtocol.TIMESTAMP_WINDOW_MS - 1))
        reject(TcpFrameProtocol.Reason.STALE_TIMESTAMP) { read(bytes, TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC) }
    }
    @Test fun wrongDirectionAndReflectedProbeRejected() {
        val probe = TcpSetupVerification.probeHeader(now)
        reject(TcpFrameProtocol.Reason.WRONG_DIRECTION) { read(wire(probe), TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID) }
        reject(TcpFrameProtocol.Reason.WRONG_DIRECTION) {
            read(wire(ack(probe, direction = TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC)), TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC)
        }
    }
    @Test fun zeroAndTruncatedFramesRejected() {
        val bytes = wire(TcpSetupVerification.probeHeader(now))
        for (size in listOf(0, 4, 45, 46, 77)) reject(TcpFrameProtocol.Reason.MALFORMED_HEADER) {
            read(bytes.copyOf(size), TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC)
        }
    }
    @Test fun wrongSessionAckRejectedDespiteValidHmac() {
        val probe = TcpSetupVerification.probeHeader(now)
        val received = read(wire(ack(probe, session = TcpFrameProtocol.newSessionId())), TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID)
        reject(TcpFrameProtocol.Reason.WRONG_SETUP_SESSION) { TcpSetupVerification.validateAck(received, probe) }
    }
    @Test fun controlPayloadAndFilenameRejected() {
        val probe = TcpSetupVerification.probeHeader(now)
        val malformed = TcpFrameProtocol.Header(probe.type, probe.direction, 1, probe.chunkSize, now, probe.sessionId, ByteArray(0))
        reject(TcpFrameProtocol.Reason.INVALID_CONTROL_FRAME) { read(wire(malformed), probe.direction) }
        val unnamed = TcpFrameProtocol.Header(probe.type, probe.direction, 0, probe.chunkSize, now, probe.sessionId, ByteArray(0))
        reject(TcpFrameProtocol.Reason.INVALID_CONTROL_FRAME) { read(wire(unnamed), probe.direction) }
    }
    @Test fun realSocketValidExchangeAdvancesSetup() {
        assertEquals(TcpSetupVerification.Result.VERIFIED, exchange { socket ->
            val probe = receiveProbe(socket)
            socket.getOutputStream().apply { write(wire(ack(probe))); flush() }
        })
        assertEquals("Secure local connection established", TcpSetupVerification.Result.VERIFIED.userMessage)
    }
    @Test fun missingAckTimeoutDoesNotAdvanceSetup() {
        assertEquals(TcpSetupVerification.Result.UNVERIFIED, exchange { socket ->
            receiveProbe(socket)
            Thread.sleep(350)
        })
    }
    @Test fun socketAcceptedThenClosedIsNotSetupSuccess() {
        assertEquals(TcpSetupVerification.Result.UNVERIFIED, exchange { socket -> receiveProbe(socket) })
    }
    @Test fun forgedAckDoesNotAdvanceSetup() {
        assertEquals(TcpSetupVerification.Result.UNVERIFIED, exchange { socket ->
            val bytes = wire(ack(receiveProbe(socket))).also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            socket.getOutputStream().apply { write(bytes); flush() }
        })
        assertEquals("Secure connection could not be verified", TcpSetupVerification.Result.UNVERIFIED.userMessage)
    }
    @Test fun unreachableSocketUsesDistinctError() {
        val port = ServerSocket(0).use { it.localPort }
        assertEquals(TcpSetupVerification.Result.UNREACHABLE, TcpSetupVerification.verify("127.0.0.1", port, hexKey, 200))
        assertEquals("Mac not reachable", TcpSetupVerification.Result.UNREACHABLE.userMessage)
    }
    @Test fun realSocketWrongSessionAndStaleAckRejected() {
        assertEquals(TcpSetupVerification.Result.UNVERIFIED, exchange { socket ->
            val probe = receiveProbe(socket)
            socket.getOutputStream().apply { write(wire(ack(probe, session = TcpFrameProtocol.newSessionId()))); flush() }
        })
        assertEquals(TcpSetupVerification.Result.UNVERIFIED, exchange { socket ->
            val probe = receiveProbe(socket)
            socket.getOutputStream().apply { write(wire(ack(probe, timestamp = probe.timestampMs - TcpFrameProtocol.TIMESTAMP_WINDOW_MS - 1))); flush() }
        })
    }
    @Test fun crossPlatformSetupFixturesMatchExactly() {
        val v = TcpTestSupport.loadVectors("tcp-v2-setup-test-vectors.properties")
        val manifest = CapabilityManifest.parse(TcpTestSupport.hex(v.getValue("manifest")))
        val probe = TcpSetupVerification.probeHeader(v.getValue("timestampMs").toLong(), TcpTestSupport.hex(v.getValue("sessionId")), manifest)
        assertArrayEquals(TcpTestSupport.hex(v.getValue("probe")), wire(probe))
        assertArrayEquals(TcpTestSupport.hex(v.getValue("ack")), wire(ack(probe, manifest = manifest)))
    }
}
