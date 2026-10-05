package com.singheverything.crossiva.transfer

import java.security.SecureRandom

/**
 * Builds the payload-free `wakeRequests/{requestId}` control document (firestore.rules and the
 * `notifyPeerWake` Function enforce the same shape). It holds only control metadata: the
 * pairing, the caller, the other member of the same active pairing, the logical region, a
 * one-time request nonce and a protocol version. The server timestamp is added by the writer.
 * There is deliberately no parameter through which content, names, URIs, IPs or keys can enter.
 */
object WakeRequestPolicy {
    const val VERSION = 1L
    const val REASON = "transfer"
    val FIELDS = setOf("requestId", "pairingId", "sourceUid", "targetUid", "region", "reason", "version", "timestamp")
    private val regions = setOf("CA", "US", "IN")
    private val random = SecureRandom()

    /** A fresh 128-bit request nonce (32 lowercase hex characters); also the document ID. */
    fun newRequestId(): String = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    /**
     * The target is the other member of an active two-member pairing that contains [sourceUid];
     * null (no wake) otherwise. [pairing] is the pairings document as read by this member.
     */
    fun target(pairing: Map<String, Any?>?, pairingId: String, sourceUid: String): String? {
        if (pairing == null || pairing["pairingId"] != pairingId || pairing["status"] != "active") return null
        val members = (pairing["members"] as? List<*>)?.filterIsInstance<String>() ?: return null
        if (members.size != 2 || members.toSet().size != 2 || sourceUid !in members) return null
        return members.first { it != sourceUid }
    }

    /** Document fields without the server timestamp, or null if anything is invalid (no wake). */
    fun fields(requestId: String, pairingId: String, sourceUid: String, pairing: Map<String, Any?>?, region: String): Map<String, Any>? {
        if (!Regex("^[0-9a-f]{32}$").matches(requestId) || region !in regions) return null
        if (pairingId.isEmpty() || pairingId.length > 128 || sourceUid.isEmpty() || sourceUid.length > 128) return null
        val target = target(pairing, pairingId, sourceUid) ?: return null
        return mapOf("requestId" to requestId, "pairingId" to pairingId, "sourceUid" to sourceUid,
            "targetUid" to target, "region" to region, "reason" to REASON, "version" to VERSION)
    }
}
