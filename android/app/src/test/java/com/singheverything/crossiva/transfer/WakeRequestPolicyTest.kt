package com.singheverything.crossiva.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeRequestPolicyTest {
    private val id = "0123456789abcdef0123456789abcdef"
    private fun pairing(vararg overrides: Pair<String, Any?>) =
        mapOf<String, Any?>("pairingId" to "P", "status" to "active", "members" to listOf("A", "M")) + overrides

    @Test fun buildsControlMetadataForTheOtherMember() {
        val fields = WakeRequestPolicy.fields(id, "P", "A", pairing(), "IN")!!
        assertEquals(mapOf("requestId" to id, "pairingId" to "P", "sourceUid" to "A", "targetUid" to "M",
            "region" to "IN", "reason" to "transfer", "version" to 1L), fields)
        assertEquals("A", WakeRequestPolicy.fields(id, "P", "M", pairing(), "CA")!!["targetUid"])
    }

    @Test fun neverWakesOutsideAnActiveTwoMemberPairing() {
        for (p in listOf(null, pairing("status" to "pending"), pairing("status" to null), pairing("pairingId" to "Q"),
                pairing("members" to listOf("A")), pairing("members" to listOf("A", "A")),
                pairing("members" to listOf("A", "M", "S")), pairing("members" to listOf("S", "M")),
                pairing("members" to "A,M"))) {
            assertNull(p.toString(), WakeRequestPolicy.fields(id, "P", "A", p, "US"))
        }
    }

    @Test fun rejectsUnknownRegionsAndMalformedIds() {
        for (region in listOf("", "EU", "us", "XX")) assertNull(region, WakeRequestPolicy.fields(id, "P", "A", pairing(), region))
        for (bad in listOf("", "w1", id.uppercase(), id + "0", "g".repeat(32)))
            assertNull(bad, WakeRequestPolicy.fields(bad, "P", "A", pairing(), "US"))
        assertNull(WakeRequestPolicy.fields(id, "x".repeat(129), "A", pairing("pairingId" to "x".repeat(129)), "US"))
    }

    @Test fun requestIdsAreFreshNonces() {
        val ids = (1..200).map { WakeRequestPolicy.newRequestId() }.toSet()
        assertEquals(200, ids.size)
        ids.forEach { assertTrue(it, Regex("^[0-9a-f]{32}$").matches(it)) }
        assertNotEquals(WakeRequestPolicy.newRequestId(), WakeRequestPolicy.newRequestId())
    }
}
