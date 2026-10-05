package com.singheverything.crossiva

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

/**
 * TCP v2 wire writer for the local Wi-Fi data plane (Android → Mac).
 *
 * Every connection carries one transfer in protocol v2 (see [TcpFrameProtocol]):
 * an HMAC-authenticated header followed by AES-256-GCM chunks whose AAD binds them to the
 * session, type, total size and chunk index.
 *
 * `totalSize` in the header is always the plaintext/application byte count — never the
 * encrypted size — so it does not depend on chunk size or GCM overhead.
 *
 * Only `PeerTransportCoordinator`'s wire layer (`AndroidTransferWire`) may call
 * [sendAuthenticated]; trust, capability and size gates are enforced there before any socket
 * is opened. `DataPlaneInvariantTest` fails the build if anything else does.
 */
object CrossivaSender {

    /** Socket buffers for the standard (1 MiB) and fast (4 MiB) chunk sizes; the frame is identical. */
    private const val STANDARD_SOCKET_BUFFER = 2 * 1024 * 1024
    private const val FAST_SOCKET_BUFFER = 4 * 1024 * 1024
    private const val FAST_CHUNK_SIZE = 4 * 1_048_576

    // ── Probe ─────────────────────────────────────────────────────────────────

    private fun traceTcp(metadata: String) {
        runCatching {
            if (android.util.Log.isLoggable("CrossivaTCP", android.util.Log.DEBUG))
                android.util.Log.d("CrossivaTCP", metadata)
        }
    }

    /**
     * Tries to open a TCP connection to [ip]:[port] within [timeoutMs] and closes it without
     * writing anything. Returns `true` if the Mac's server is reachable (same LAN / hotspot).
     * Reachability is never trust: a payload still needs the authenticated exchange.
     */
    fun probeTcp(ip: String, port: Int, timeoutMs: Int = 500): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, port), timeoutMs)
                traceTcp("stage=probe connected=true frameLength=0 sessionExists=false responseExpected=false")
                true
            }
        } catch (e: Exception) {
            traceTcp("stage=probe connected=false failureClass=${e.javaClass.simpleName}")
            false
        }
    }

    // ── Authenticated transfer ────────────────────────────────────────────────

    /**
     * Coordinator entry point: one authenticated TCP v2 transfer with an explicit chunk size.
     * [onPayloadStarted] runs after the socket connects and immediately before the first
     * authenticated byte is written (it may throw to abort); [onBytes] reports plaintext bytes
     * sent. Errors propagate unchanged; the caller maps them into the domain model.
     */
    suspend fun sendAuthenticated(
        ip: String,
        port: Int,
        type: Byte,
        fileName: String?,
        totalSize: Long,
        chunkSize: Int,
        hexKey: String,
        source: () -> java.io.InputStream,
        onPayloadStarted: () -> Unit,
        onBytes: (Long) -> Unit,
        connectMs: Int = 3_000
    ) = withContext(Dispatchers.IO) {
        val bufferSize = if (chunkSize >= FAST_CHUNK_SIZE) FAST_SOCKET_BUFFER else STANDARD_SOCKET_BUFFER
        val rootKey = TcpFrameProtocol.rootKey(hexKey)
        val header = TcpFrameProtocol.Header(
            type        = type,
            direction   = TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC,
            totalSize   = totalSize,
            chunkSize   = chunkSize,
            timestampMs = System.currentTimeMillis(),
            sessionId   = TcpFrameProtocol.newSessionId(),
            fileName    = fileName?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        )

        Socket().use { socket ->
            socket.tcpNoDelay = true // Disable Nagle's algorithm
            socket.sendBufferSize = bufferSize
            socket.receiveBufferSize = bufferSize
            socket.connect(InetSocketAddress(ip, port), connectMs)
            traceTcp("stage=transfer connected=true keyAvailable=true sessionExists=true frameLength=${TcpFrameProtocol.FIXED_PREFIX_LENGTH + header.fileName.size + TcpFrameProtocol.MAC_LENGTH} responseExpected=false")
            socket.soTimeout = 30_000  // 30 s read/write timeout

            val out = java.io.BufferedOutputStream(socket.getOutputStream(), chunkSize)
            try {
                source().use { input ->
                    onPayloadStarted()
                    TcpFrameProtocol.writeTransfer(out, rootKey, header, input, isActive = { isActive }, onProgress = onBytes)
                }
                traceTcp("stage=transfer writeCompleted=true")
            } catch (e: TcpFrameProtocol.FrameException) {
                traceTcp("stage=transfer writeCompleted=false error=${e.reason}")
                throw e
            } catch (e: Exception) {
                traceTcp("stage=transfer writeCompleted=false error=${e.javaClass.simpleName}")
                throw e
            }
        }
    }
}
