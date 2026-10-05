package com.singheverything.crossiva

import com.singheverything.crossiva.domain.CrossivaEvent
import com.singheverything.crossiva.domain.CrossivaLog
import com.singheverything.crossiva.domain.SafeValue
import org.json.JSONArray
import org.json.JSONObject

data class CapabilityManifest(
    val schemaVersion: Int = 1,
    val appVersion: String,
    val platform: String,
    val protocolVersion: Int = 2,
    val transports: Set<String>,
    val contentTypes: Set<String>,
    val features: Set<String>,
    val maxFrameSize: Long,
    val maxChunkSize: Int,
    val maxFileSize: Long,
    val maxConcurrentTransfers: Int,
    val security: Set<String>,
    val requiredCapabilities: Set<String>
) {
    fun canonicalJson(): String {
        fun quote(value: String) = JSONObject.quote(value)
        fun array(values: Set<String>) = values.sorted().joinToString(",", "[", "]") { quote(it) }
        return "{" +
            "\"appVersion\":${quote(appVersion)}," +
            "\"contentTypes\":${array(contentTypes)}," +
            "\"features\":${array(features)}," +
            "\"limits\":{\"maxChunkSize\":$maxChunkSize,\"maxConcurrentTransfers\":$maxConcurrentTransfers," +
            "\"maxFileSize\":$maxFileSize,\"maxFrameSize\":$maxFrameSize}," +
            "\"platform\":${quote(platform)},\"protocolVersion\":$protocolVersion," +
            "\"requiredCapabilities\":${array(requiredCapabilities)},\"schemaVersion\":$schemaVersion," +
            "\"security\":${array(security)},\"transports\":${array(transports)}}"
    }

    companion object {
        val mandatory = setOf("security.authenticatedSetup", "security.bleV2Required",
            "security.replayProtection", "security.tcpV2Required")
        fun local(appVersion: String) = CapabilityManifest(1, appVersion, "android", 2,
            setOf("bleControl", "cloudWake", "tcpV2"), setOf("file", "image", "largeFile", "otp", "text"),
            setOf("backgroundWake", "clipboardHistory", "semanticOtp", "transferReceipts"),
            TcpFrameProtocol.MAX_IN_MEMORY_TOTAL_SIZE, TcpFrameProtocol.MAX_CHUNK_SIZE,
            TcpFrameProtocol.MAX_TOTAL_SIZE, 1,
            setOf("authenticatedSetup", "bleV2Required", "replayProtection", "tcpV2Required"), mandatory)

        fun parse(bytes: ByteArray): CapabilityManifest {
            require(bytes.isNotEmpty() && bytes.size <= TcpFrameProtocol.MAX_NAME_LENGTH)
            val o = JSONObject(bytes.toString(Charsets.UTF_8)); val limits = o.getJSONObject("limits")
            fun set(key: String) = o.getJSONArray(key).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
            return CapabilityManifest(o.getInt("schemaVersion"), o.getString("appVersion"), o.getString("platform"),
                o.getInt("protocolVersion"), set("transports"), set("contentTypes"), set("features"),
                limits.getLong("maxFrameSize"), limits.getInt("maxChunkSize"), limits.getLong("maxFileSize"),
                limits.getInt("maxConcurrentTransfers"), set("security"), set("requiredCapabilities"))
        }
    }
}

data class NegotiatedCapabilities(
    val transports: Set<String>, val contentTypes: Set<String>, val features: Set<String>,
    val maxFrameSize: Long, val maxChunkSize: Int, val maxFileSize: Long, val maxConcurrentTransfers: Int
) {
    fun supports(name: String) = name in transports || name in contentTypes || name in features
}

sealed class CapabilityCompatibility {
    data class Compatible(val value: NegotiatedCapabilities) : CapabilityCompatibility()
    data class Incompatible(val reason: String) : CapabilityCompatibility()
}

object CapabilityNegotiator {
    private val knownRequired = CapabilityManifest.mandatory
    fun negotiate(local: CapabilityManifest, remote: CapabilityManifest): CapabilityCompatibility {
        if (local.protocolVersion != 2 || remote.protocolVersion != 2) return CapabilityCompatibility.Incompatible("protocol_update_required")
        if ((local.requiredCapabilities + remote.requiredCapabilities).any { it !in knownRequired })
            return CapabilityCompatibility.Incompatible("unknown_required_capability")
        if (!local.requiredCapabilities.all { requirement(it, remote) } ||
            !remote.requiredCapabilities.all { requirement(it, local) })
            return CapabilityCompatibility.Incompatible("mandatory_security_mismatch")
        return CapabilityCompatibility.Compatible(NegotiatedCapabilities(
            local.transports intersect remote.transports, local.contentTypes intersect remote.contentTypes,
            local.features intersect remote.features, minOf(local.maxFrameSize, remote.maxFrameSize),
            minOf(local.maxChunkSize, remote.maxChunkSize), minOf(local.maxFileSize, remote.maxFileSize),
            minOf(local.maxConcurrentTransfers, remote.maxConcurrentTransfers)))
    }
    private fun requirement(name: String, manifest: CapabilityManifest): Boolean = when (name) {
        "security.tcpV2Required" -> "tcpV2Required" in manifest.security && "tcpV2" in manifest.transports
        "security.bleV2Required" -> "bleV2Required" in manifest.security && "bleControl" in manifest.transports
        "security.replayProtection" -> "replayProtection" in manifest.security
        "security.authenticatedSetup" -> "authenticatedSetup" in manifest.security
        else -> false
    }
}

object PeerCapabilityStore {
    @Volatile private var entry: Triple<String, String, NegotiatedCapabilities>? = null
    fun acceptAuthenticated(peerId: String, remoteAppVersion: String, value: NegotiatedCapabilities) {
        entry = Triple(peerId, remoteAppVersion, value)
        // Capability flags and limits only; never the peer identity or app version string.
        CrossivaLog.emit(CrossivaEvent.CAPABILITY_NEGOTIATED,
            "tcpV2" to SafeValue.of(value.supports("tcpV2")), "otp" to SafeValue.of(value.supports("otp")),
            "largeFile" to SafeValue.of(value.supports("largeFile")), "cloudWake" to SafeValue.of(value.supports("cloudWake")),
            "maxChunk" to SafeValue.of(value.maxChunkSize), "maxFile" to SafeValue.of(value.maxFileSize))
    }
    fun negotiatedFor(peerId: String): NegotiatedCapabilities? = entry?.takeIf { it.first == peerId }?.third
    fun current(): NegotiatedCapabilities? = entry?.third
    fun invalidate() { entry = null }
}
