package com.singheverything.crossiva

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OTPNotificationContentPolicyTest {
    @Test fun latestMessagingStyleTextPrecedesOtherFields() {
        val body = OTPNotificationContentPolicy.selectBody(listOf(
            OTPNotificationContentPolicy.Message("Your OTP is 012345.", 20)),
            bigText = "Your OTP is 999999.", text = "Your OTP is 111111.")
        assertEquals("android.messages.latest.text", body.field)
        assertEquals("012345", HelperUtils.extractOTP(body.text))
    }
    @Test fun newestMessagingStyleMessageSelectedRegardlessOfArrayOrder() {
        val body = OTPNotificationContentPolicy.selectBody(listOf(
            OTPNotificationContentPolicy.Message("Your OTP is 34566.", 30),
            OTPNotificationContentPolicy.Message("Your OTP is 454545.", 10)))
        assertEquals("34566", HelperUtils.extractOTP(body.text))
    }
    @Test fun equalTimestampMessagesUseLatestArrayEntry() {
        val body = OTPNotificationContentPolicy.selectBody(listOf(
            OTPNotificationContentPolicy.Message("Your OTP is 34566.", 30),
            OTPNotificationContentPolicy.Message("Your OTP is 012345.", 30)))
        assertEquals("012345", HelperUtils.extractOTP(body.text))
    }
    @Test fun numericSenderExcludedWithMessagingStyleBody() {
        val content = OTPNotificationContentPolicy.sourceContent("com.google.android.apps.messaging",
            "75471", "", "", listOf(OTPNotificationContentPolicy.Message("Your OTP is 11111.", 1)))
        assertEquals("11111", HelperUtils.extractOTP(content))
    }
    @Test fun latestTextLineIsLastFallback() {
        val body = OTPNotificationContentPolicy.selectBody(textLines = listOf("Your OTP is 34566.", "Your OTP is 012345."))
        assertEquals("android.textLines.latest", body.field)
        assertEquals("012345", HelperUtils.extractOTP(body.text))
    }
    @Test fun newestMessageWithoutTextNeverReusesOlderMessageOtp() {
        val body = OTPNotificationContentPolicy.selectBody(listOf(
            OTPNotificationContentPolicy.Message("Your OTP is 34566.", 1),
            OTPNotificationContentPolicy.Message(null, 2)))
        assertEquals("none", body.field)
        assertNull(HelperUtils.extractOTP(body.text))
    }
    @Test fun bodyWithoutOtpDoesNotUseNumericSender() {
        val content = OTPNotificationContentPolicy.sourceContent("com.google.android.apps.messaging",
            "242226", "Your parcel has arrived.", "")
        assertNull(HelperUtils.extractOTP(content))
    }
    @Test fun numericSmsSenderNeverReplacesSyntheticBodyOtp() {
        for (sender in listOf("75471", "242226")) {
            for (otp in listOf("11111", "222222", "34566", "454545", "012345", "111111", "999999", "1234", "12345678")) {
                val content = OTPNotificationContentPolicy.sourceContent(
                    "com.google.android.apps.messaging", sender, "Your OTP is $otp.", "")
                assertEquals(otp, HelperUtils.extractOTP(content))
            }
        }
    }
    @Test fun missingBodyDoesNotFallBackToNumericSender() {
        val content = OTPNotificationContentPolicy.sourceContent("com.google.android.apps.messaging", "75471", "", "")
        assertNull(HelperUtils.extractOTP(content))
    }
    @Test fun expandedBodySupersedesCompactBody() {
        val content = OTPNotificationContentPolicy.sourceContent("com.samsung.android.messaging",
            "242226", "OTP message preview", "Your OTP is 012345.")
        assertEquals("012345", HelperUtils.extractOTP(content))
    }
    @Test fun emailBodyPrecedesNumericSubject() {
        val content = OTPNotificationContentPolicy.sourceContent("com.google.android.gm",
            "75471", "Your OTP is 34566.", "")
        assertEquals("34566", HelperUtils.extractOTP(content))
    }
}
