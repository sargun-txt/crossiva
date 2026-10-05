package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.TrustPhase
import com.singheverything.crossiva.domain.CrossivaError
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Start gates evaluated before any payload socket is opened. Negotiated capabilities are the
 * only authority for content support and limits; this object merely reads them.
 */
object TransferGates {
    /** Byte size above which a file additionally needs the negotiated `largeFile` capability. */
    const val IN_MEMORY_TOTAL_LIMIT = 128L * 1024 * 1024

    /** Trust, key and local policy: checked first, before connecting anywhere. */
    fun preflight(phase: TrustPhase, keyAvailable: Boolean, policyAllowed: Boolean): CrossivaError? = when {
        phase == TrustPhase.REVOKED -> CrossivaError.PEER_REVOKED
        !phase.isTrusted -> CrossivaError.PEER_UNTRUSTED
        !keyAvailable -> CrossivaError.KEY_UNAVAILABLE
        !policyAllowed -> CrossivaError.POLICY_BLOCKED
        else -> null
    }

    /** Capabilities required for [kind] at [size]. OTP travels as an authenticated text frame. */
    fun requiredCapabilities(kind: ContentKind, size: Long): Set<String> = when (kind) {
        ContentKind.TEXT -> setOf("text")
        ContentKind.OTP -> setOf("otp", "text")
        ContentKind.IMAGE -> setOf("image")
        ContentKind.FILE -> if (size > IN_MEMORY_TOTAL_LIMIT) setOf("largeFile") else setOf("file")
    }

    /** Capability and limit gate against the authenticated negotiation result. */
    fun capabilityGate(caps: NegotiatedCapabilities?, kind: ContentKind, size: Long): CrossivaError? {
        if (caps == null) return CrossivaError.NOT_NEGOTIATED
        if ("tcpV2" !in caps.transports) return CrossivaError.PROTOCOL_INCOMPATIBLE
        if (!requiredCapabilities(kind, size).all { caps.supports(it) }) return CrossivaError.CAPABILITY_UNSUPPORTED
        val limit = if (kind == ContentKind.FILE) caps.maxFileSize else caps.maxFrameSize
        if (size < 0 || size > limit) return CrossivaError.PAYLOAD_TOO_LARGE
        return null
    }

    /** Combined gate, in the order the coordinator applies it. */
    fun evaluate(phase: TrustPhase, caps: NegotiatedCapabilities?, kind: ContentKind, size: Long,
                 keyAvailable: Boolean, policyAllowed: Boolean): CrossivaError? =
        preflight(phase, keyAvailable, policyAllowed) ?: capabilityGate(caps, kind, size)

    /**
     * Cloud wake may only be requested for a peer that reached `backgroundReady` (which already
     * required negotiated cloud/background wake) in hybrid mode. If capabilities are known
     * they must still include both wake features. A wake never carries content.
     */
    fun wakePermitted(phase: TrustPhase, hybrid: Boolean, caps: NegotiatedCapabilities?): Boolean =
        phase == TrustPhase.BACKGROUND_READY && hybrid &&
            (caps == null || (caps.supports("cloudWake") && caps.supports("backgroundWake")))
}

/** Automatic chunk selection. Every chunk size uses the same authenticated encrypted frame. */
object ChunkPolicy {
    const val STANDARD = 1_048_576
    const val FAST = 4 * 1_048_576
    const val LARGE_TRANSFER_THRESHOLD = 50L * 1024 * 1024

    fun select(kind: ContentKind, size: Long, negotiatedMaxChunk: Int, preferFast: Boolean): Int {
        val fastEligible = kind == ContentKind.FILE && (preferFast || size >= LARGE_TRANSFER_THRESHOLD)
        return if (fastEligible && negotiatedMaxChunk >= FAST) FAST else minOf(STANDARD, negotiatedMaxChunk)
    }
}

/** Bounded exponential backoff; deterministic (no jitter) so simulations are reproducible. */
data class RetryPolicy(
    val maxAttempts: Int = 3,
    val baseBackoffMs: Long = 500,
    val multiplier: Long = 2,
    val maxBackoffMs: Long = 4_000,
    val wakeWaitMs: Long = 15_000,
    val endpointPollMs: Long = 750,
    val dedupeWindowMs: Long = 1_500
) {
    /** Delay before attempt [attempt] (1-based retry number). */
    fun backoffMs(attempt: Int): Long {
        var delay = baseBackoffMs
        repeat((attempt - 1).coerceAtLeast(0)) { delay = minOf(delay * multiplier, maxBackoffMs) }
        return minOf(delay, maxBackoffMs)
    }

    /** Automatic retry is allowed only before payload bytes were written and within budget. */
    fun shouldRetry(failure: CrossivaError, attemptsMade: Int, payloadStarted: Boolean): Boolean =
        failure.retryable && !payloadStarted && attemptsMade < maxAttempts
}

/**
 * In-memory duplicate suppression for accidental re-triggers (double tap, delayed callback,
 * repeated network callbacks). Keys are keyed hashes under a per-process random key, are
 * never persisted, and expire after the window, so distinct later user sends are not merged.
 */
class DedupeGuard(private val windowMs: Long, private val now: () -> Long) {
    private val processKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val recent = LinkedHashMap<String, Pair<String, Long>>()

    fun key(kind: ContentKind, identity: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(processKey, "HmacSHA256"))
        mac.update(kind.wire.toByteArray())
        mac.update(0)
        return mac.doFinal(identity).joinToString("") { "%02x".format(it) }
    }

    /** The transfer ID already holding [key] inside the window, if any. */
    @Synchronized
    fun existing(key: String): String? {
        val t = now()
        recent.entries.removeAll { t - it.value.second > windowMs }
        return recent[key]?.first
    }

    @Synchronized
    fun bind(key: String, transferId: String) {
        recent[key] = transferId to now()
    }

    @Synchronized
    fun release(key: String, transferId: String) {
        if (recent[key]?.first == transferId) recent.remove(key)
    }

    @Synchronized
    fun clear() = recent.clear()
}
