package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Test

class PairingPresenceHandshakeTest {
    @Test fun connectInitiatesExactPresenceButNeedsWriteCompletion() {
        val flow = PairingPresenceHandshake()
        var sent: ByteArray? = null
        assertTrue(flow.begin { sent = it; true })
        assertArrayEquals("{\"type\":\"pair\"}".toByteArray(), sent)
        assertFalse(flow.begin { fail("Duplicate write"); true })
        assertTrue(flow.complete(0))
        assertFalse(flow.complete(0))
    }
    @Test fun rejectedInitiationCannotAdvanceToQr() {
        val flow = PairingPresenceHandshake()
        assertFalse(flow.begin { false })
        assertFalse(flow.complete(0))
    }
    @Test fun failedTransportResponseCannotAdvanceToQr() {
        val flow = PairingPresenceHandshake()
        assertTrue(flow.begin { true })
        assertFalse(flow.complete(133))
    }
    @Test fun noPresenceWriteMeansNoCompletion() {
        assertFalse(PairingPresenceHandshake().complete(0))
    }
}
