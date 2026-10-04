package com.singheverything.crossiva

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OTPNotificationSourceTest {
    @Test fun crossivaAndLegacyNotificationsAreRejectedBeforeExtraction() {
        for (source in listOf("com.singheverything.crossiva", "com.bunty.clipsync", "com.OP.ClipSync"))
            assertFalse(source, EmailOTPListenerService.acceptsNotificationSource(source))
    }
    @Test fun originalEmailAndSmsNotificationSourcesRemainAllowed() {
        for (source in listOf("com.google.android.gm", "com.google.android.apps.messaging"))
            assertTrue(source, EmailOTPListenerService.acceptsNotificationSource(source))
    }
}
