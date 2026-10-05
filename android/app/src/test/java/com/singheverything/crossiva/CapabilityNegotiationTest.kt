package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File

class CapabilityNegotiationTest {
    private fun fixture(name: String): ByteArray {
        var root: File? = File(System.getProperty("user.dir")).absoluteFile
        while (root != null && !File(root, "protocol/capability-v1/$name.json").exists()) root = root.parentFile
        return File(requireNotNull(root), "protocol/capability-v1/$name.json").readBytes().let {
            if (it.lastOrNull() == '\n'.code.toByte()) it.dropLast(1).toByteArray() else it
        }
    }
    @Before fun clear() = PeerCapabilityStore.invalidate()

    @Test fun sharedBaselineParsesAndCanonicalizesByteForByte() {
        val bytes = fixture("baseline")
        assertArrayEquals(bytes, CapabilityManifest.parse(bytes).canonicalJson().toByteArray())
    }
    @Test fun safeIntersectionAndLimits() {
        val newest = CapabilityManifest.parse(fixture("baseline")); val old = CapabilityManifest.parse(fixture("text-only"))
        val result = CapabilityNegotiator.negotiate(newest, old) as CapabilityCompatibility.Compatible
        assertEquals(setOf("text", "otp"), result.value.contentTypes)
        assertFalse(result.value.supports("file")); assertFalse(result.value.supports("cloudWake"))
        assertTrue(result.value.contentTypes.all { it in newest.contentTypes && it in old.contentTypes })
    }
    @Test fun futureOptionalAcceptedButUnknownRequiredFailsClosed() {
        val local = CapabilityManifest.parse(fixture("baseline"))
        assertTrue(CapabilityNegotiator.negotiate(local, CapabilityManifest.parse(fixture("future-optional"))) is CapabilityCompatibility.Compatible)
        assertEquals("unknown_required_capability", (CapabilityNegotiator.negotiate(local,
            CapabilityManifest.parse(fixture("future-required"))) as CapabilityCompatibility.Incompatible).reason)
    }
    @Test fun plaintextAndMandatoryDowngradesFail() {
        val local = CapabilityManifest.parse(fixture("baseline"))
        for (remote in listOf(local.copy(protocolVersion = 1), local.copy(transports = setOf("bleControl")),
            local.copy(security = local.security - "replayProtection")))
            assertTrue(CapabilityNegotiator.negotiate(local, remote) is CapabilityCompatibility.Incompatible)
    }
    @Test fun authenticatedCacheIsPeerBoundAndInvalidated() {
        val local = CapabilityManifest.parse(fixture("baseline"))
        val value = (CapabilityNegotiator.negotiate(local, local) as CapabilityCompatibility.Compatible).value
        assertNull(PeerCapabilityStore.negotiatedFor("peer-a"))
        PeerCapabilityStore.acceptAuthenticated("peer-a", "1", value)
        assertNotNull(PeerCapabilityStore.negotiatedFor("peer-a")); assertNull(PeerCapabilityStore.negotiatedFor("peer-b"))
        PeerCapabilityStore.invalidate(); assertNull(PeerCapabilityStore.current())
    }
    @Test fun unsupportedTransferFailsBeforeSocketCreation() {
        PeerCapabilityStore.acceptAuthenticated("peer", "old", NegotiatedCapabilities(setOf("tcpV2"), setOf("text"), emptySet(), 1024, 1024, 0, 1))
        // The coordinator's gate reads the store; it is the only transfer capability check.
        assertEquals(com.singheverything.crossiva.domain.CrossivaError.CAPABILITY_UNSUPPORTED,
            com.singheverything.crossiva.transfer.TransferGates.capabilityGate(PeerCapabilityStore.negotiatedFor("peer"),
                com.singheverything.crossiva.transfer.ContentKind.FILE, 10))
    }
}
