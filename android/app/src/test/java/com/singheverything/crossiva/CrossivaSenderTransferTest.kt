package com.singheverything.crossiva

import com.singheverything.crossiva.TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC
import com.singheverything.crossiva.TcpTestSupport.Outcome
import com.singheverything.crossiva.transfer.ChunkPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs the real [CrossivaSender] wire writer over loopback and checks the captured bytes the way
 * the Mac receiver does (protocol v2: verified header, then session-bound chunks). Gates live in
 * the coordinator; this covers only what goes on the wire.
 */
class CrossivaSenderTransferTest {
    private val random = SecureRandom()
    private val rootKey = ByteArray(32).also { random.nextBytes(it) }
    private val hexKey = TcpTestSupport.hexOf(rootKey)
    private val payload = ByteArray(9 * 1_048_576 + 123).also { random.nextBytes(it) }

    /** Runs [send] against a loopback server and returns every byte the server saw. */
    private fun capture(send: suspend (port: Int) -> Unit): ByteArray {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            try {
                val received = executor.submit(Callable { server.accept().use { it.getInputStream().readBytes() } })
                runBlocking { send(server.localPort) }
                return received.get(30, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private fun send(type: Byte, name: String?, bytes: ByteArray, chunkSize: Int, onStarted: () -> Unit = {}) = capture { port ->
        CrossivaSender.sendAuthenticated("127.0.0.1", port, type, name, bytes.size.toLong(), chunkSize, hexKey,
            source = { ByteArrayInputStream(bytes) }, onPayloadStarted = onStarted, onBytes = {})
    }

    @Test
    fun reachabilityProbeConnectsButDoesNotSendAnAuthenticatedFrame() {
        val wire = capture { port ->
            assertTrue(CrossivaSender.probeTcp("127.0.0.1", port, 3000))
        }
        assertEquals(0, wire.size)
        assertEquals(Outcome.Rejected(TcpFrameProtocol.Reason.MALFORMED_HEADER), receiveAtMac(wire))
    }

    private fun receiveAtMac(wire: ByteArray) =
        TcpTestSupport.receive(wire, rootKey, DIRECTION_ANDROID_TO_MAC, System.currentTimeMillis())

    private fun declaredTotalSize(wire: ByteArray) = ByteBuffer.wrap(wire).getLong(8)

    private fun containsPlaintext(wire: ByteArray, plaintext: ByteArray): Boolean =
        String(wire, Charsets.ISO_8859_1).contains(String(plaintext, 0, minOf(64, plaintext.size), Charsets.ISO_8859_1))

    private fun assertEncryptedFileTransfer(chunkSize: Int) {
        val wire = send(TcpFrameProtocol.TYPE_FILE, "video.mp4", payload, chunkSize)
        assertEquals("authenticated v2 frame", TcpFrameProtocol.VERSION, wire[4])
        assertEquals("frame type", TcpFrameProtocol.TYPE_FILE, wire[5])
        assertNotEquals("retired plaintext frame emitted", TcpFrameProtocol.RETIRED_PLAINTEXT_TYPE, wire[5])
        assertTrue("plaintext visible on the wire", !containsPlaintext(wire, payload))
        assertEquals(payload.size.toLong(), declaredTotalSize(wire))
        assertEquals(TcpTestSupport.success(TcpFrameProtocol.TYPE_FILE, "video.mp4", payload), receiveAtMac(wire))
    }

    @Test
    fun standardChunkFileTransferIsEncrypted() = assertEncryptedFileTransfer(ChunkPolicy.STANDARD)

    @Test
    fun fastChunkFileTransferIsEncrypted() = assertEncryptedFileTransfer(ChunkPolicy.FAST)

    @Test
    fun chunkSizeDoesNotChangeDeclaredTotalSize() {
        assertEquals(declaredTotalSize(send(TcpFrameProtocol.TYPE_FILE, "v", payload, ChunkPolicy.STANDARD)),
            declaredTotalSize(send(TcpFrameProtocol.TYPE_FILE, "v", payload, ChunkPolicy.FAST)))
    }

    @Test
    fun coordinatorChunkSizesAreValidEncryptedFrames() {
        for (size in listOf(ChunkPolicy.STANDARD, ChunkPolicy.FAST)) {
            assertTrue(size in TcpFrameProtocol.MIN_CHUNK_SIZE..TcpFrameProtocol.MAX_CHUNK_SIZE)
        }
    }

    /** Regression: the old sender declared ciphertext length, so the Mac never completed. */
    @Test
    fun textDeclaresPlaintextSizeAndCompletes() {
        val text = "clipboard ".repeat(600).toByteArray()
        val wire = send(TcpFrameProtocol.TYPE_TEXT, null, text, ChunkPolicy.STANDARD)
        assertEquals(text.size.toLong(), declaredTotalSize(wire))
        assertTrue("plaintext visible on the wire", !containsPlaintext(wire, text))
        assertEquals(TcpTestSupport.success(TcpFrameProtocol.TYPE_TEXT, "", text), receiveAtMac(wire))
    }

    @Test
    fun imageDeclaresPlaintextSizeAndCompletes() {
        val image = ByteArray(70_000).also { random.nextBytes(it) }
        val wire = send(TcpFrameProtocol.TYPE_IMAGE, null, image, ChunkPolicy.STANDARD)
        assertEquals(image.size.toLong(), declaredTotalSize(wire))
        assertEquals(TcpTestSupport.success(TcpFrameProtocol.TYPE_IMAGE, "", image), receiveAtMac(wire))
    }

    @Test
    fun throwingPayloadStartedWritesNothing() {
        val wire = capture { port ->
            runCatching {
                CrossivaSender.sendAuthenticated("127.0.0.1", port, TcpFrameProtocol.TYPE_TEXT, null, 5, ChunkPolicy.STANDARD,
                    hexKey, source = { ByteArrayInputStream("hello".toByteArray()) },
                    onPayloadStarted = { throw IllegalStateException("revoked") }, onBytes = {})
            }
        }
        assertEquals("no header or payload byte after an aborted start", 0, wire.size)
    }

    @Test
    fun tamperedChunkIsRejected() {
        val wire = send(TcpFrameProtocol.TYPE_FILE, "video.mp4", payload, ChunkPolicy.FAST)
        wire[wire.size - 1] = (wire[wire.size - 1].toInt() xor 0x01).toByte()
        assertEquals(Outcome.Rejected(TcpFrameProtocol.Reason.CHUNK_AUTHENTICATION_FAILED), receiveAtMac(wire))
    }
}
