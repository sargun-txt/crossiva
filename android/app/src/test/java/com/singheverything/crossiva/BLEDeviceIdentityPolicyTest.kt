package com.singheverything.crossiva

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BLEDeviceIdentityPolicyTest {
    @Test fun publicIdentityUtf8DecodesToSystemName() {
        val name = "Sargundeep’s MacBook Pro"
        assertEquals(name, BLEDeviceIdentityPolicy.decodeName(name.toByteArray(Charsets.UTF_8)))
    }
    @Test fun emptyMalformedAndControlIdentityValuesRejected() {
        assertNull(BLEDeviceIdentityPolicy.decodeName(byteArrayOf()))
        assertNull(BLEDeviceIdentityPolicy.decodeName(byteArrayOf(0xff.toByte())))
        assertNull(BLEDeviceIdentityPolicy.decodeName("Mac\u0000".toByteArray()))
    }
    @Test fun failedGattReadUsesAdvertisedMachineName() {
        assertEquals("Sargundeeps-MacBook-Pro", BLEDeviceIdentityPolicy.displayName(null, "Sargundeeps-MacBook-Pro"))
    }
    @Test fun decodedGattNameTakesPrecedenceOverTruncatedAdvertisement() {
        assertEquals("Sargundeeps-MacBook-Pro", BLEDeviceIdentityPolicy.displayName("Sargundeeps-MacBook-Pro", "Sargundeeps"))
    }
    @Test fun emptyGattNameDoesNotHideAdvertisement() {
        assertEquals("Sargundeeps-MacBook-Pro", BLEDeviceIdentityPolicy.displayName(" ", "Sargundeeps-MacBook-Pro"))
    }
}
