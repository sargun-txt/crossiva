package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Test

class MacEndpointPolicyTest {
    private val root = ByteArray(32) { (it + 1).toByte() }
    private fun receive(port: Int, key: ByteArray = root): AndroidBleInbound.Result {
        val now = System.currentTimeMillis()
        val envelope = BleControlProtocol.encode(
            BleControlProtocol.Type.DEVICE_INFO,
            mapOf(BleControlProtocol.Field.NAME to BleControlProtocol.utf8("Mac"),
                  BleControlProtocol.Field.IP to BleControlProtocol.utf8("192.168.1.150"),
                  BleControlProtocol.Field.PORT to BleControlProtocol.u16(port)),
            BleControlProtocol.newMessageId(), now, BleControlProtocol.authKey(key))
        return AndroidBleInbound().process(envelope, root, now, AndroidBleInbound.DEVICE_INFO_TYPES)
    }
    @Test fun authenticatedDynamicEndpointReplacesStalePort() {
        var cached = "192.168.1.150" to 8765
        MacEndpointPolicy.fromAuthenticatedResult(receive(63423))?.let { cached = it }
        assertEquals("192.168.1.150" to 63423, cached)
    }
    @Test fun invalidOrUnauthenticatedEndpointCannotReplaceOrBeProbed() {
        assertNull(MacEndpointPolicy.fromAuthenticatedResult(receive(0)))
        assertNull(MacEndpointPolicy.fromAuthenticatedResult(receive(63423, ByteArray(32))))
        assertEquals(MacEndpointPolicy.Outcome.WAITING_FOR_ENDPOINT,
            MacEndpointPolicy.onboardingOutcome(null, false))
    }
    @Test fun onlyReadyEndpointCanProduceReachabilityFailure() {
        val ready = MacEndpointPolicy.fromAuthenticatedResult(receive(49152))
        assertEquals(MacEndpointPolicy.Outcome.UNREACHABLE, MacEndpointPolicy.onboardingOutcome(ready, false))
        assertEquals(MacEndpointPolicy.Outcome.READY, MacEndpointPolicy.onboardingOutcome(ready, true))
    }
}
