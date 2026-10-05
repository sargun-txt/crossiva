package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.BleControlProtocol
import com.singheverything.crossiva.WakeupPing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level guards for the transport architecture: payloads only travel over authenticated
 * TCP v2 opened by the coordinator. Firebase may carry control documents (wake requests) and the
 * temporary OTP-only encrypted relay, never clipboard/text/image/file payloads; BLE carries no
 * outbound payload; logs never interpolate content, identifiers or secrets.
 */
class DataPlaneInvariantTest {
    private val mainSources: List<File> by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "app/src/main/java").exists() && !File(dir, "src/main/java").exists()) dir = dir.parentFile
        val root = listOf(File(dir, "app/src/main/java"), File(dir, "src/main/java")).first { it.exists() }
        root.walkTopDown().filter { it.extension == "kt" }.toList()
    }

    private fun source(name: String) = mainSources.single { it.name == name }.readText()

    private fun violations(pattern: Regex) = mainSources.flatMap { file ->
        pattern.findAll(file.readText()).map { "${file.name}: ${it.value.take(120)}" }.toList()
    }

    /** Files whose text matches [pattern]. */
    private fun filesMatching(pattern: Regex) = mainSources.filter { pattern.containsMatchIn(it.readText()) }.map { it.name }.toSet()

    // ── Data plane: coordinator only ─────────────────────────────────────────

    @Test fun sendersNeverBypassTheCoordinator() {
        // Only the coordinator's wire layer may open authenticated payload streams.
        assertEquals(setOf("CrossivaTransfers.kt"), filesMatching(Regex("""CrossivaSender\.sendAuthenticated\(""")))
        assertEquals(setOf("CrossivaTransfers.kt"), filesMatching(Regex("""AndroidTransferWire\.send\(""")))
        // The frame writer is called only by the sender; nothing else writes TCP v2 payload frames.
        assertEquals(setOf("CrossivaSender.kt", "TcpFrameProtocol.kt"), filesMatching(Regex("""\bwriteTransfer\(""")))
        // The AndroidTransferWire.send call sits inside the coordinator's PeerLinkPort implementation.
        val transfers = source("CrossivaTransfers.kt")
        val link = transfers.substringAfter("private class AndroidPeerLink").substringBefore("internal object AndroidTransferWire")
        assertTrue(link.contains("AndroidTransferWire.send("))
    }

    @Test fun legacySendHelpersAreGone() {
        val sender = source("CrossivaSender.kt")
        for (helper in listOf("sendText", "sendImage", "sendFile", "sendImageFile", "sendFileStream", "TransferProfile"))
            assertFalse("legacy helper $helper still present", Regex("""\b$helper\b""").containsMatchIn(sender))
        val publicFunctions = Regex("""^\s{4}(?:suspend\s+)?fun\s+(\w+)""", RegexOption.MULTILINE).findAll(sender).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("probeTcp", "sendAuthenticated"), publicFunctions)
        val legacyEntryPoints = Regex("""\b(trySendWithRoute|sendViaTcp|approveCloudTransfer|PendingCloudApproval|uploadClipboard|sendClipboard)\b""")
        assertTrue(violations(legacyEntryPoints).toString(), violations(legacyEntryPoints).isEmpty())
    }

    @Test fun onlyAllowlistedFilesOpenClientSockets() {
        // Payload sender, authenticated setup exchange, and the diagnostic no-data ping.
        assertEquals(setOf("CrossivaSender.kt", "TcpSetupVerification.kt", "ConnectionDiagnostics.kt"),
            filesMatching(Regex("""\bSocket\(\)""")))
    }

    // ── Firebase: control plane plus the OTP-only exception ──────────────────

    @Test fun firestoreWritesAreControlPlaneOrTheOtpRelay() {
        val write = Regex("""collection\("(\w+)"\)\s*(?:\.document\([^)]*\))?\s*\.(add|set|update)\(""")
        val written = mainSources.flatMap { f -> write.findAll(f.readText()).map { f.name to it.groupValues[1] }.toList() }
        val collections = written.map { it.second }.toSet()
        assertEquals("unexpected Firestore write targets: $written",
            setOf("pairings", "wakeRequests", "notifications"), collections)
        // Every collection the app touches is known; fcmTokens is written only via a captured reference.
        val referenced = mainSources.flatMap { f -> Regex("""collection\("(\w+)"\)""").findAll(f.readText()).map { it.groupValues[1] }.toList() }.toSet()
        assertEquals(setOf("pairings", "fcmTokens", "wakeRequests", "notifications", "clipboardItems", "fileTransfers"), referenced)
        assertEquals(setOf("FCMTokenManager.kt"), filesMatching(Regex("""collection\("fcmTokens"\)""")))
        assertEquals("the OTP relay is the only notifications writer",
            listOf("OTPNotificationService.kt"), written.filter { it.second == "notifications" }.map { it.first })
        assertEquals(listOf("CrossivaTransfers.kt"), written.filter { it.second == "wakeRequests" }.map { it.first })
    }

    @Test fun noFirestoreClipboardOrFilePayloadWrites() {
        val writes = violations(Regex("""collection\("(clipboardItems|fileTransfers)"\)[\s\S]{0,200}?\.(add|set|update)\(""", RegexOption.MULTILINE))
        assertTrue("clipboard/file payloads must never be written to Firestore: $writes", writes.isEmpty())
        // Firebase Storage is not a payload path either.
        assertTrue(violations(Regex("""FirebaseStorage|putBytes\(|putFile\(""")).isEmpty())
    }

    @Test fun wakeRequestsCarryOnlyControlFields() {
        // The only wake writer builds its document from WakeRequestPolicy plus a server timestamp.
        val writer = source("CrossivaTransfers.kt")
        val block = writer.substringAfter("private class AndroidCloudWake").substringBefore("\n}\n")
        assertTrue(block.contains("WakeRequestPolicy.fields("))
        assertTrue(block.contains(""".set(fields + ("timestamp" to com.google.firebase.firestore.FieldValue.serverTimestamp()))"""))
        assertEquals(setOf("requestId", "pairingId", "sourceUid", "targetUid", "region", "reason", "version", "timestamp"),
            WakeRequestPolicy.FIELDS)
        val fields = WakeRequestPolicy.fields("0123456789abcdef0123456789abcdef", "P", "A",
            mapOf("pairingId" to "P", "status" to "active", "members" to listOf("A", "M")), "US")!!
        assertEquals(WakeRequestPolicy.FIELDS - "timestamp", fields.keys)
    }

    @Test fun otpRelayIsRestrictedToOtpSources() {
        // Only OTP detectors (and the legacy debug button that sends a fixed test OTP) may call the relay.
        assertEquals(setOf("OTPListeningService.kt", "EmailOTPListenerService.kt", "Homescreen.kt", "OTPNotificationService.kt"),
            filesMatching(Regex("""\bnotifyOTPDetected\(""")))
        // The relay document has exactly the OTP fields and only ever ciphertext.
        val relay = source("OTPNotificationService.kt")
        val upload = relay.substringAfter("upload(\n            mapOf(").substringBefore(")\n        )")
        val keys = Regex(""""([A-Za-z]+)"\s+to""").findAll(upload).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("type", "encryptedOTP", "pairingId", "sourceUid", "sourceDeviceId", "sourceDeviceName"), keys)
        assertTrue(upload.contains(""""type"             to "OTP_NOTIFICATION""""))
        assertTrue("OTP shape is checked before anything else", relay.contains("if (!isRelayableOtp(otpCode)) return OtpPublishResult.NOT_AN_OTP"))
        // Clipboard, share and file paths never reach the relay.
        for (name in listOf("ClipboardAccessibilityService.kt", "ShareTransferService.kt", "LocalSyncManager.kt", "CrossivaTransfers.kt"))
            assertFalse(name, source(name).contains("OTPNotificationService"))
    }

    // ── BLE: control plane only ──────────────────────────────────────────────

    @Test fun noOutboundBlePayloads() {
        val direct = violations(Regex("""directPayload\s*=\s*(?!null)[A-Za-z_]"""))
        assertTrue("outbound BLE payloads are forbidden: $direct", direct.isEmpty())
        // Content-bearing fields are only ever decoded, never encoded by Android.
        val encodes = violations(Regex("""\[BleControlProtocol\.Field\.(DIRECT_PAYLOAD|CONTENT)\]\s*="""))
        assertTrue("Android must not encode BLE content fields: $encodes", encodes.isEmpty())
    }

    @Test fun outboundBlePingHasNoContentField() {
        assertFalse(WakeupPing::class.java.declaredFields.any { it.name.contains("payload", ignoreCase = true) && it.name != "payloadSize" && it.name != "payloadType" })
        val fields = WakeupPing(localIp = "192.0.2.1", payloadSize = 42, payloadType = "text", battery = 50,
            network = "net", deviceName = "phone").toFields().keys
        assertFalse(BleControlProtocol.Field.DIRECT_PAYLOAD in fields)
        assertFalse(BleControlProtocol.Field.CONTENT in fields)
        assertFalse(BleControlProtocol.Field.FILE_NAME in fields)
    }

    // ── Logs ─────────────────────────────────────────────────────────────────

    @Test fun logCallsNeverInterpolateSensitiveValues() {
        val call = Regex("""(?:Log\.[dievw]|android\.util\.Log\.[dievw]|Crashlytics[^\n]*\.log)\(([^\n]*)""")
        val interpolation = Regex("""\$\{([^}]*)}|\$([A-Za-z_][A-Za-z0-9_]*)""")
        val sensitive = Regex("""(?i)(text|content|otp|token|secret|key|filename|path|uri|password|hmac|message|clipboard|payload|plaintext|body|title|\buid\b|pairingid)""")
        val safeSuffix = Regex("""(\.length|\.size|\.count\(\)|\.isNotEmpty\(\)|\.isEmpty\(\)|\.javaClass\.simpleName|\.reason)$""")
        val safeWrappers = Regex("""^(fingerprint|hash|CrossivaErrors\.detail)\(""")
        val leaks = mainSources.flatMap { file ->
            call.findAll(file.readText()).flatMap { c ->
                interpolation.findAll(c.groupValues[1]).map { (it.groupValues[1].ifEmpty { it.groupValues[2] }).trim() }
                    .map { it.replace(Regex("""\b(app|application)?[cC]ontext\b"""), "ctx") }
                    .filter { expr -> sensitive.containsMatchIn(expr) && !safeSuffix.containsMatchIn(expr) && !safeWrappers.containsMatchIn(expr) }
                    .map { "${file.name}: $it" }
            }.toList()
        }
        assertTrue("sensitive values interpolated into logs: $leaks", leaks.isEmpty())
    }

    @Test fun transferAndCloudCodeLogsOnlyThroughStructuredEvents() {
        for (name in listOf("CrossivaTransfers.kt", "PeerTransportCoordinator.kt", "TransferJournal.kt", "InboundTransfers.kt",
                "CloudAuth.kt", "FCMTokenManager.kt"))
            assertFalse("$name must log through CrossivaLog", Regex("""\bLog\.[diew]\(""").containsMatchIn(source(name)))
    }
}
