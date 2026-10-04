package com.singheverything.crossiva

/** Never treat an unavailable/unauthenticated advertisement as a TCP endpoint. */
internal object MacEndpointPolicy {
    enum class Outcome { WAITING_FOR_ENDPOINT, UNREACHABLE, READY }
    fun onboardingOutcome(endpoint: Pair<String, Int>?, reachable: Boolean): Outcome = when {
        endpoint == null -> Outcome.WAITING_FOR_ENDPOINT
        reachable -> Outcome.READY
        else -> Outcome.UNREACHABLE
    }
    fun fromAuthenticatedResult(result: AndroidBleInbound.Result): Pair<String, Int>? {
        val msg = (result as? AndroidBleInbound.Result.Accepted)?.message ?: return null
        if (msg.type != BleControlProtocol.Type.DEVICE_INFO) return null
        val ip = msg.string(BleControlProtocol.Field.IP)?.takeIf { it.isNotBlank() } ?: return null
        val port = msg.uint(BleControlProtocol.Field.PORT)?.toInt()?.takeIf { it in 1..65535 } ?: return null
        return ip to port
    }
}
