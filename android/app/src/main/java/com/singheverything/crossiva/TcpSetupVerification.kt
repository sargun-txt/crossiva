package com.singheverything.crossiva

import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest

/** Setup controls use the existing authenticated CLS2 header, with no payload chunks. */
object TcpSetupVerification {
    enum class Result(val userMessage: String) {
        VERIFIED("Secure local connection established"),
        UNREACHABLE("Mac not reachable"),
        INCOMPATIBLE("Update required: this peer does not support Crossiva's secure capability protocol"),
        UNVERIFIED("Secure connection could not be verified")
    }
    private val ackReplayCache = TcpReplayCache()

    fun probeHeader(nowMs: Long, session: ByteArray = TcpFrameProtocol.newSessionId(),
                    manifest: CapabilityManifest = CapabilityManifest.local("test")) =
        TcpFrameProtocol.Header(TcpFrameProtocol.TYPE_SETUP_PROBE,
            TcpFrameProtocol.DIRECTION_ANDROID_TO_MAC, 0, TcpFrameProtocol.MIN_CHUNK_SIZE,
            nowMs, session, manifest.canonicalJson().toByteArray())

    fun validateAck(ack: TcpFrameProtocol.Header, probe: TcpFrameProtocol.Header) {
        if (ack.type != TcpFrameProtocol.TYPE_SETUP_ACK ||
            ack.direction != TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID || ack.totalSize != 0L ||
            ack.fileName.isEmpty() || ack.chunkSize != TcpFrameProtocol.MIN_CHUNK_SIZE)
            throw TcpFrameProtocol.FrameException(TcpFrameProtocol.Reason.INVALID_CONTROL_FRAME)
        if (!MessageDigest.isEqual(ack.sessionId, probe.sessionId))
            throw TcpFrameProtocol.FrameException(TcpFrameProtocol.Reason.WRONG_SETUP_SESSION)
    }

    fun verify(ip: String, port: Int, hexKey: String, timeoutMs: Int = 5000,
               peerIdentity: String = "mac", appVersion: String = "dev"): Result {
        val key = try { TcpFrameProtocol.rootKey(hexKey) } catch (_: Exception) {
            trace("stage=setup keyAvailable=false error=BAD_KEY")
            return Result.UNVERIFIED
        }
        var connected = false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                connected = true
                socket.soTimeout = timeoutMs
                socket.tcpNoDelay = true
                val local = CapabilityManifest.local(appVersion)
                val probe = probeHeader(System.currentTimeMillis(), manifest = local)
                val frame = TcpFrameProtocol.encodeHeader(probe, TcpFrameProtocol.authKey(key))
                val fingerprint = MessageDigest.getInstance("SHA-256").digest(probe.sessionId)
                    .take(8).joinToString("") { "%02x".format(it) }
                trace("stage=setup connected=true type=setup_probe frameLength=${frame.size} keyAvailable=true sessionExists=true sessionFingerprint=$fingerprint")
                socket.getOutputStream().apply { write(frame); flush() }
                trace("stage=setup writeCompleted=true responseExpected=setup_ack")
                val ack = TcpFrameProtocol.readVerifiedHeader(socket.getInputStream(), key,
                    TcpFrameProtocol.DIRECTION_MAC_TO_ANDROID, System.currentTimeMillis(), null)
                val skew = System.currentTimeMillis() - ack.timestampMs
                if (skew > TcpFrameProtocol.TIMESTAMP_WINDOW_MS || skew < -TcpFrameProtocol.TIMESTAMP_WINDOW_MS)
                    throw TcpFrameProtocol.FrameException(TcpFrameProtocol.Reason.STALE_TIMESTAMP)
                validateAck(ack, probe)
                if (!ackReplayCache.insertIfNew(ack.sessionId, System.currentTimeMillis()))
                    throw TcpFrameProtocol.FrameException(TcpFrameProtocol.Reason.REPLAYED)
                val remote = try { CapabilityManifest.parse(ack.fileName) } catch (_: Exception) {
                    trace("stage=capabilities validation=false error=malformed_manifest")
                    return Result.INCOMPATIBLE
                }
                val compatibility = CapabilityNegotiator.negotiate(local, remote)
                if (compatibility is CapabilityCompatibility.Incompatible) {
                    trace("stage=capabilities validation=false error=${compatibility.reason}")
                    return Result.INCOMPATIBLE
                }
                compatibility as CapabilityCompatibility.Compatible
                PeerCapabilityStore.acceptAuthenticated(peerIdentity, remote.appVersion, compatibility.value)
                trace("stage=setup type=setup_ack validation=true")
                Result.VERIFIED
            }
        } catch (e: Exception) {
            val reason = if (e is TcpFrameProtocol.FrameException) e.reason.name else e.javaClass.simpleName
            trace("stage=setup connected=$connected validation=false error=$reason")
            if (connected) Result.UNVERIFIED else Result.UNREACHABLE
        }
    }

    private fun trace(metadata: String) {
        runCatching {
            if (android.util.Log.isLoggable("CrossivaTCP", android.util.Log.DEBUG))
                android.util.Log.d("CrossivaTCP", metadata)
        }
    }
}
