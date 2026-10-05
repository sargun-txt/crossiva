package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaException

import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TrustPhase
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import kotlin.random.Random

class TransferJournalTest {
    private var time = 1_000L
    private val logs = mutableListOf<String>()
    private fun journal(store: TransferJournalStore = InMemoryJournalStore(), max: Int = 200) =
        TransferJournal(store, now = { time++ }, logger = { logs += it }, maxRecords = max)

    @Test fun outboundAndInboundStartInTheirInitialStates() {
        val j = journal()
        assertEquals(TransferState.QUEUED, j.createOutbound("peer", ContentKind.TEXT, 3).state)
        val inbound = j.createInbound("peer", ContentKind.FILE, 10)
        assertEquals(TransferState.RECEIVING, inbound.state)
        assertEquals(DataTransport.TCP_V2, inbound.transport)
        assertNotNull(inbound.startedAtMs)
    }

    @Test fun illegalRegressionsAreRejectedAndTerminalIsIdempotent() {
        val j = journal()
        val id = j.createOutbound("peer", ContentKind.TEXT, 1).transferId
        for (s in listOf(TransferState.VALIDATING, TransferState.CONNECTING, TransferState.NEGOTIATING,
                TransferState.SENDING, TransferState.VERIFYING, TransferState.COMPLETED)) assertNotNull(j.transition(id, s, "t"))
        val completedAt = j.get(id)!!.completedAtMs
        assertNotNull("repeat terminal is a no-op", j.transition(id, TransferState.COMPLETED, "again"))
        assertEquals(completedAt, j.get(id)!!.completedAtMs)
        assertNull(j.transition(id, TransferState.SENDING, "regress"))
        assertNull(j.transition(id, TransferState.FAILED, "regress"))
        assertNull(j.transition(id, TransferState.CANCELLED, "regress"))
        assertEquals(TransferState.COMPLETED, j.get(id)!!.state)
        assertTrue(logs.any { it.startsWith("TRANSFER_STATE_REJECTED") })

        val f = j.createOutbound("peer", ContentKind.TEXT, 1).transferId
        j.transition(f, TransferState.FAILED, "x", CrossivaError.PEER_UNREACHABLE)
        assertNull(j.transition(f, TransferState.VERIFYING, "regress"))
        val c = j.createOutbound("peer", ContentKind.TEXT, 1).transferId
        j.transition(c, TransferState.CANCELLED, "x")
        assertNull(j.transition(c, TransferState.COMPLETED, "regress"))
        assertEquals(CrossivaError.CANCELLED, j.get(c)!!.failureCode)
        assertEquals(CrossivaError.UNKNOWN, journal().let { jj ->
            val x = jj.createOutbound("p", ContentKind.TEXT, 1).transferId; jj.transition(x, TransferState.FAILED, "no code")!!.failureCode })
    }

    @Test fun persistenceRoundTripsMetadataOnly() {
        val store = InMemoryJournalStore()
        val j = journal(store)
        val id = j.createOutbound("abcd1234", ContentKind.OTP, 6).transferId
        j.transition(id, TransferState.VALIDATING, "t"); j.recordRetry(id, CrossivaError.CONNECTION_TIMEOUT)
        val restored = journal(store).get(id)!!
        assertEquals(TransferState.VALIDATING, restored.state)
        assertEquals(1, restored.retryCount)
        assertEquals(ContentKind.OTP, restored.contentKind)
        val allowed = setOf("transferId", "peerRef", "direction", "contentKind", "declaredSize", "transport", "state",
            "createdAt", "updatedAt", "startedAt", "completedAt", "retryCount", "failureCode", "integrityVerified",
            "resumeSupported", "payloadStarted", "bytesTransferred")
        val records = JSONObject(store.saved!!).getJSONArray("records")
        for (i in 0 until records.length()) assertTrue(allowed.containsAll(records.getJSONObject(i).keys().asSequence().toSet()))
    }

    @Test fun malformedOrFutureJournalIsIgnoredNotTrusted() {
        assertTrue(journal(InMemoryJournalStore("{not json")).all().isEmpty())
        assertTrue(journal(InMemoryJournalStore("{\"version\":2,\"records\":[]}")).all().isEmpty())
        val mixed = "{\"version\":1,\"records\":[{\"transferId\":\"x\"},{\"transferId\":\"y\",\"peerRef\":\"p\",\"direction\":\"outbound\",\"contentKind\":\"text\",\"declaredSize\":1,\"transport\":\"tcpV2\",\"state\":\"completed\",\"createdAt\":1,\"updatedAt\":2}]}"
        assertEquals(listOf("y"), journal(InMemoryJournalStore(mixed)).all().map { it.transferId })
    }

    @Test fun pruningKeepsActiveTransfersAndDropsOldestTerminal() {
        val j = journal(max = 5)
        val active = j.createOutbound("p", ContentKind.FILE, 1).transferId
        repeat(10) { val id = j.createOutbound("p", ContentKind.TEXT, 1).transferId; j.transition(id, TransferState.CANCELLED, "x") }
        assertTrue(j.all().size <= 6)
        assertNotNull(j.get(active))
    }

    @Test fun inboundCompletionRequiresVerificationAndCommit() {
        val j = journal(); val inbound = InboundTransfers(j)
        val id = inbound.begin("peer", ContentKind.FILE, 100)
        assertFalse("cannot complete straight from receiving", inbound.completed(id))
        assertTrue(inbound.verified(id, 100, 100)); assertTrue(inbound.committing(id)); assertTrue(inbound.completed(id))
        val record = j.get(id)!!
        assertTrue(record.integrityVerified)
        inbound.cancelled(id); inbound.failed(id, CrossivaError.IO_FAILED)
        assertEquals(TransferState.COMPLETED, j.get(id)!!.state)

        val short = inbound.begin("peer", ContentKind.FILE, 100)
        assertFalse(inbound.verified(short, 99, 100))
        assertEquals(CrossivaError.INTERRUPTED, j.get(short)!!.failureCode)
        assertFalse(j.get(short)!!.integrityVerified)

        val committing = inbound.begin("peer", ContentKind.FILE, 1)
        inbound.verified(committing, 1, 1); inbound.committing(committing)
        assertNull("commit cannot be half-cancelled", j.transition(committing, TransferState.CANCELLED, "x"))
    }

    @Test fun frameReasonsMapForEveryCodecError() {
        TcpFrameProtocol.Reason.entries.forEach { assertNotNull(InboundTransfers.failureFor(it)) }
        assertEquals(CrossivaError.AUTHENTICATION_FAILED, InboundTransfers.failureFor(TcpFrameProtocol.Reason.BAD_MAC))
        assertEquals(CrossivaError.REPLAY_REJECTED, InboundTransfers.failureFor(TcpFrameProtocol.Reason.REPLAYED))
        assertEquals(CrossivaError.INTEGRITY_FAILED, InboundTransfers.failureFor(TcpFrameProtocol.Reason.CHUNK_AUTHENTICATION_FAILED))
        assertEquals(ContentKind.IMAGE, InboundTransfers.kindFor(TcpFrameProtocol.TYPE_IMAGE))
        assertEquals(ContentKind.OTP, InboundTransfers.kindFor(TcpFrameProtocol.TYPE_TEXT, isOtp = true))
    }

    // ── Property tests ───────────────────────────────────────────────────────

    @Test fun propertyRandomTransitionWalksNeverLeaveTerminalOrSkipVerification() {
        val random = Random(20261004)
        repeat(500) {
            val j = journal()
            val id = if (random.nextBoolean()) j.createOutbound("p", ContentKind.TEXT, 1).transferId
                else j.createInbound("p", ContentKind.FILE, 1).transferId
            val history = mutableListOf(j.get(id)!!.state)
            repeat(40) {
                val target = TransferState.entries.random(random)
                val before = j.get(id)!!.state
                val result = j.transition(id, target, "fuzz", CrossivaError.UNKNOWN)
                val after = j.get(id)!!.state
                if (before.isTerminal) assertEquals(before, after)
                if (result == null) assertEquals(before, after) else assertTrue(TransferLifecycle.transition(before, target).legal)
                if (after != history.last()) history += after
            }
            val completedAt = history.indexOf(TransferState.COMPLETED)
            if (completedAt > 0) assertTrue(history[completedAt - 1] == TransferState.VERIFYING || history[completedAt - 1] == TransferState.COMMITTING)
            assertTrue(history.dropWhile { !it.isTerminal }.size <= 1)
            if (history.contains(TransferState.SENDING)) assertTrue(history.indexOf(TransferState.NEGOTIATING) in 0 until history.indexOf(TransferState.SENDING))
        }
    }

    @Test fun propertyRandomFaultRunsPreserveSecurityInvariants() {
        val random = Random(7)
        val faults = listOf(CrossivaError.CONNECTION_CLOSED, CrossivaError.CONNECTION_TIMEOUT, CrossivaError.AUTHENTICATION_FAILED,
            CrossivaError.REPLAY_REJECTED, CrossivaError.INTEGRITY_FAILED, CrossivaError.IO_FAILED, CrossivaError.PEER_UNREACHABLE)
        repeat(60) { run ->
            val phase = listOf(TrustPhase.LOCAL_READY, TrustPhase.BACKGROUND_READY, TrustPhase.TRUSTED, TrustPhase.REVOKED, TrustPhase.UNPAIRED).random(random)
            val s = TransferSimulation(phase = phase, hybrid = random.nextBoolean(),
                initialCaps = if (random.nextBoolean()) TransferSimulation.baselineCaps() else null)
            try {
                repeat(random.nextInt(0, 3)) {
                    val fault = faults.random(random); val afterStart = random.nextBoolean()
                    s.sendScript += { l -> if (afterStart) l.onPayloadStarted(); throw CrossivaException(fault) }
                }
                if (random.nextInt(4) == 0) s.resolveScript += { null }
                if (random.nextInt(5) == 0) s.authScript += { AuthOutcome.UNVERIFIED }
                val item: OutgoingItem = when (random.nextInt(4)) {
                    0 -> OutgoingItem.Text("run-$run"); 1 -> OutgoingItem.Otp("123456")
                    2 -> OutgoingItem.Streamed(ContentKind.IMAGE, "i.jpg", 10, "img-$run") { ByteArrayInputStream(ByteArray(0)) }
                    else -> OutgoingItem.Streamed(ContentKind.FILE, "f.bin", random.nextLong(1, 300_000_000), "f-$run") { ByteArrayInputStream(ByteArray(0)) }
                }
                val record = s.awaitTerminal(s.send(item).transferId)
                val sends = s.events.filter { it.startsWith("send ") }
                // Payload is never sent before authenticated negotiation, nor for an untrusted peer.
                assertTrue(sends.all { it.contains("negotiated=true") && it.contains("trusted=true") })
                if (!phase.isTrusted) assertTrue(sends.isEmpty())
                // Completed implies a fully flushed payload; nothing completes twice.
                if (record.state == TransferState.COMPLETED) {
                    assertTrue(record.payloadStarted); assertEquals(DataTransport.TCP_V2, record.transport)
                    assertEquals(1, s.events.count { it == "payload_flushed" })
                }
                assertEquals(1, s.logs.count { it.startsWith("TRANSFER_STATE id=${record.transferId.take(8)} ") && it.contains("new=${record.state.wire} ") })
                // Once payload bytes left, there is never a second automatic send.
                val firstStart = s.events.indexOf("payload_started")
                if (firstStart >= 0) assertTrue(s.events.drop(firstStart + 1).none { it.startsWith("send ") })
                assertTrue(record.retryCount < s.retry.maxAttempts)
            } finally { s.close() }
        }
    }
}
