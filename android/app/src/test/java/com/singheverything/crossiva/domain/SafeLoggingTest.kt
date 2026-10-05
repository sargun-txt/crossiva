package com.singheverything.crossiva.domain

import com.singheverything.crossiva.CapabilityCompatibility
import com.singheverything.crossiva.CapabilityManifest
import com.singheverything.crossiva.CapabilityNegotiator
import com.singheverything.crossiva.PeerCapabilityStore
import com.singheverything.crossiva.TrustPhase
import com.singheverything.crossiva.transfer.ContentKind
import com.singheverything.crossiva.transfer.InboundTransfers
import com.singheverything.crossiva.transfer.OutgoingItem
import com.singheverything.crossiva.transfer.PeerRef
import com.singheverything.crossiva.transfer.TransferSimulation
import com.singheverything.crossiva.transfer.TransferState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Collections

/**
 * Feeds known secret-like values through every event producer and asserts that no captured log
 * line contains any of them (or any recognisable fragment of them).
 */
class SafeLoggingTest {
    private val sink = Collections.synchronizedList(mutableListOf<String>())
    private var previousSink: (String) -> Unit = {}

    companion object {
        const val CLIPBOARD = "SECRET-CLIPBOARD-correct horse battery staple"
        const val OTP = "482913"
        const val FILE_NAME = "Tax-Return-SECRET-2025.pdf"
        const val PEER_ID = "pairing-SECRET-7f3a9c"
        const val PAIRING_KEY = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        const val HMAC = "deadbeefcafebabe0011223344556677deadbeefcafebabe0011223344556677"
        const val FCM_TOKEN = "fcm-SECRET-token:APA91bHun4MxP5egoKMwt2KZFBaFUH-1RYqx"
        const val UID = "uid-SECRET-Q2xpcHN5bmM"
        val secrets = listOf(CLIPBOARD, "correct horse", OTP, FILE_NAME, "Tax-Return", PEER_ID, PAIRING_KEY,
            PAIRING_KEY.take(16), HMAC, HMAC.take(16), FCM_TOKEN, "APA91", UID, "SECRET")
    }

    @Before fun capture() { previousSink = CrossivaLog.sink; CrossivaLog.sink = { sink += it } }
    @After fun restore() { CrossivaLog.sink = previousSink }

    private fun assertNoSecrets(lines: Collection<String>) {
        assertTrue("expected log lines to inspect", lines.isNotEmpty())
        for (line in lines) for (secret in secrets)
            assertFalse("log leaked \"$secret\": $line", line.contains(secret, ignoreCase = true))
        // Every line is a structured event: NAME then key=value tokens without spaces in values.
        for (line in lines) assertTrue(line, Regex("^[A-Z_]+( [a-z][a-zA-Z0-9]*=[^ ]+)*$").matches(line))
    }

    @Test fun safeValuesRejectFreeText() {
        assertEquals("redacted", SafeValue.reason(CLIPBOARD).toString())
        assertEquals("redacted", SafeValue.reason(OTP).toString())
        assertEquals("redacted", SafeValue.reason(FILE_NAME).toString())
        assertEquals("redacted", SafeValue.reason(FCM_TOKEN).toString())
        assertEquals("invalid", SafeValue.id(PEER_ID).toString())
        assertEquals("invalid", SafeValue.id(FILE_NAME).toString())
        assertEquals("1234abcd", SafeValue.id("1234abcd-0000-4000-8000-000000000000").toString())
        assertEquals(8, SafeValue.id(PAIRING_KEY).toString().length) // a hex string is truncated, never whole
        val line = CrossivaLog.line(CrossivaEvent.TRANSFER_STATE, "id" to SafeValue.of(1), "bad key" to SafeValue.of(true),
            CLIPBOARD to SafeValue.of(false))
        assertEquals("TRANSFER_STATE id=1", line)
    }

    @Test fun coordinatorLifecycleWithSecretInputsLogsNoSecrets() {
        val sim = TransferSimulation()
        val peer = PeerRef(PEER_ID)
        sim.capsByPeer[PEER_ID] = TransferSimulation.baselineCaps()
        try {
            // Success paths for every content kind.
            val ids = listOf(
                sim.coordinator.send(OutgoingItem.Text(CLIPBOARD), peer).transferId,
                sim.coordinator.send(OutgoingItem.Otp(OTP), peer).transferId,
                sim.coordinator.send(OutgoingItem.Streamed(ContentKind.FILE, FILE_NAME, 10, "content://docs/$FILE_NAME") {
                    ByteArrayInputStream(ByteArray(10)) }, peer).transferId)
            ids.forEach { assertEquals(TransferState.COMPLETED, sim.awaitTerminal(it).state) }
            // Duplicate suppression, then failures carrying secret-laden exception messages.
            sim.coordinator.send(OutgoingItem.Text(CLIPBOARD), peer)
            sim.sendScript += { throw IOException("ECONNRESET while sending $CLIPBOARD to $PEER_ID with $PAIRING_KEY") }
            sim.sendScript += { throw IOException("again $HMAC") }
            sim.sendScript += { throw IOException("and again $FCM_TOKEN") }
            val failed = sim.coordinator.send(OutgoingItem.Text("$CLIPBOARD 2"), peer).transferId
            assertEquals(TransferState.FAILED, sim.awaitTerminal(failed).state)
            sim.sendScript += { throw RuntimeException("unexpected $OTP $FILE_NAME $UID") }
            val unknown = sim.coordinator.send(OutgoingItem.Otp("$OTP 9"), peer).transferId
            assertEquals(CrossivaError.UNKNOWN, sim.awaitTerminal(unknown).failureCode)
            // Revocation and restart reconciliation.
            sim.phase = TrustPhase.REVOKED
            sim.coordinator.onTrustChanged(TrustPhase.REVOKED)
            sim.journal.reconcileAfterRestart()
            val lines = sim.logs.toList()
            assertNoSecrets(lines)
            for (event in listOf("TRANSFER_STATE", "TRANSFER_COMPLETED", "TRANSFER_FAILED", "TRANSPORT_SELECTED",
                    "TRANSFER_DUPLICATE_SUPPRESSED", "TRANSFER_RETRY"))
                assertTrue("missing $event", lines.any { it.startsWith("$event ") })
            // The persisted journal is metadata only as well.
            assertNoSecrets(listOf("JOURNAL x=" + (sim.journalStore as com.singheverything.crossiva.transfer.InMemoryJournalStore).saved!!.replace(' ', '_')))
        } finally {
            sim.close()
        }
    }

    @Test fun wakeRequestEventCarriesNoIdentity() {
        val sim = TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true)
        val peer = PeerRef(PEER_ID)
        sim.capsByPeer[PEER_ID] = TransferSimulation.baselineCaps()
        sim.defaultResolve = { null }
        sim.wakeResult = { false }
        try {
            val id = sim.coordinator.send(OutgoingItem.Text(CLIPBOARD), peer).transferId
            sim.awaitTerminal(id)
            assertTrue(sim.logs.any { it.startsWith("WAKE_REQUESTED ") })
            assertNoSecrets(sim.logs.toList())
            sim.wakes.forEach { assertFalse(it.toString().contains(PEER_ID)) }
        } finally {
            sim.close()
        }
    }

    @Test fun inboundJournalLogsNoSecrets() {
        val sim = TransferSimulation()
        try {
            val inbound = InboundTransfers(sim.journal)
            val id = inbound.begin(PeerRef(PEER_ID).journalRef, ContentKind.FILE, 42)
            inbound.progress(id, 42); inbound.verified(id, 42, 42); inbound.committing(id); inbound.completed(id)
            val bad = inbound.begin(PeerRef(PEER_ID).journalRef, ContentKind.TEXT, 5)
            inbound.failed(bad, CrossivaError.INTEGRITY_FAILED, CLIPBOARD)
            assertNoSecrets(sim.logs.toList())
            assertTrue(sim.logs.any { it.contains("reason=redacted") })
        } finally {
            sim.close()
        }
    }

    @Test fun cloudErrorsLogOnlyOperationAndCode() {
        CrossivaLog.cloudError("fcm_token_write", CloudRegionException(CloudRegionException.Condition.PROJECT_MISMATCH))
        CrossivaLog.cloudError("fcm_register", IOException("AUTHENTICATION_FAILED token=$FCM_TOKEN uid=$UID path=pairings/$PEER_ID"))
        CrossivaLog.cloudError("otp_relay", IOException("SERVICE_NOT_AVAILABLE"))
        CrossivaLog.cloudError(FCM_TOKEN, RuntimeException(OTP))
        assertNoSecrets(sink.toList())
        assertTrue(sink.toString(), sink.any { it == "CLOUD_ERROR op=fcm_token_write code=region_mismatch type=CloudRegionException" })
        assertTrue(sink.toString(), sink.any { it == "CLOUD_ERROR op=otp_relay code=cloud_unavailable type=IOException" })
        assertTrue(sink.any { it.contains("op=redacted") })
    }

    @Test fun capabilityNegotiationEventCarriesNoIdentityOrVersion() {
        val local = CapabilityManifest.local("9.9.9-SECRET")
        val value = (CapabilityNegotiator.negotiate(local, local) as CapabilityCompatibility.Compatible).value
        PeerCapabilityStore.acceptAuthenticated(PEER_ID, "9.9.9-SECRET", value)
        PeerCapabilityStore.invalidate()
        assertNoSecrets(sink.toList())
        assertTrue(sink.toString(), sink.any { it.startsWith("CAPABILITY_NEGOTIATED tcpV2=true") })
    }
}
