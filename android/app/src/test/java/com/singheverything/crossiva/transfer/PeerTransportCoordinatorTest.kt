package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaException

import com.singheverything.crossiva.TrustPhase
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PeerTransportCoordinatorTest {
    private val sims = mutableListOf<TransferSimulation>()
    private fun sim(factory: () -> TransferSimulation = { TransferSimulation() }, configure: TransferSimulation.() -> Unit = {}) =
        factory().also { sims += it; it.configure() }

    @After fun tearDown() = sims.forEach { it.close() }

    private fun file(size: Long, name: String = "report.pdf", identity: String = "content://doc/1") =
        OutgoingItem.Streamed(ContentKind.FILE, name, size, identity) { ByteArrayInputStream(ByteArray(0)) }

    private fun image(size: Long = 2048) =
        OutgoingItem.Streamed(ContentKind.IMAGE, "photo.jpg", size, "file:///cache/img1") { ByteArrayInputStream(ByteArray(0)) }

    private fun TransferSimulation.sendCount() = events.count { it.startsWith("send ") }

    private fun states(sim: TransferSimulation, id: String): List<String> =
        sim.logs.filter { it.startsWith("TRANSFER_STATE id=${id.take(8)} ") }.map { it.substringAfter(" new=").substringBefore(' ') }

    // ── Functional ───────────────────────────────────────────────────────────

    @Test fun textTransferCompletesOverTcpV2() {
        val s = sim()
        val ticket = s.send(OutgoingItem.Text("hello"))
        val record = s.awaitTerminal(ticket.transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        assertEquals(DataTransport.TCP_V2, record.transport)
        assertEquals(listOf("queued", "validating", "connecting", "negotiating", "sending", "verifying", "completed"), states(s, ticket.transferId))
        assertFalse("sender without receipts never claims verified integrity", record.integrityVerified)
        assertTrue(record.payloadStarted)
        assertEquals(5L, record.declaredSize)
    }

    @Test fun otpImageFileAndLargeFileComplete() {
        val s = sim()
        for (item in listOf(OutgoingItem.Otp("482913"), image(), file(1_048_576), file(512L * 1024 * 1024, identity = "content://doc/large"))) {
            val record = s.awaitTerminal(s.send(item).transferId)
            assertEquals(item.kind.wire, TransferState.COMPLETED, record.state)
            assertEquals(item.kind, record.contentKind)
        }
        assertTrue("large file uses automatic 4 MiB chunks", s.events.any { it.startsWith("send kind=file chunk=4194304") })
        assertTrue("small file uses standard chunks", s.events.any { it.startsWith("send kind=file chunk=1048576") })
        assertTrue("otp uses standard chunks", s.events.any { it.startsWith("send kind=otp chunk=1048576") })
    }

    @Test fun unsupportedCapabilityFailsBeforeAnyConnection() {
        val s = sim { capsByPeer[TransferSimulation.peer.peerId] = TransferSimulation.textOnlyCaps() }
        val record = s.awaitTerminal(s.send(file(10)).transferId)
        assertEquals(TransferState.FAILED, record.state)
        assertEquals(CrossivaError.CAPABILITY_UNSUPPORTED, record.failureCode)
        assertTrue("no resolve, wake or send for a known-unsupported item", s.events.isEmpty())
    }

    @Test fun oversizePayloadFailsWithoutSending() {
        val s = sim { capsByPeer[TransferSimulation.peer.peerId] = TransferSimulation.textOnlyCaps() }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x".repeat(2048))).transferId)
        assertEquals(CrossivaError.PAYLOAD_TOO_LARGE, record.failureCode)
        assertEquals(0, s.sendCount())
    }

    @Test fun missingCapabilitiesTriggerAuthenticatedSetupBeforePayload() {
        val s = sim(factory = { TransferSimulation(initialCaps = null) })
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("after restart")).transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        val order = s.events.toList()
        assertTrue(order.indexOf("authenticate") < order.indexOf("negotiated"))
        assertTrue(order.indexOf("negotiated") < order.indexOfFirst { it.startsWith("send ") })
        assertTrue(states(s, record.transferId).containsAll(listOf("authenticating", "negotiating")))
    }

    @Test fun peerWakeRequiredThenLocalPathUsed() {
        val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) {
            defaultResolve = { null }
            wakeMakesReachableAfterMs = 1_500
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("wake me")).transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        assertEquals(1, s.wakes.size)
        assertEquals(WakeRequest(TransferSimulation.peer.journalRef, WakeReason.TRANSFER), s.wakes.single())
        assertTrue(states(s, record.transferId).containsAll(listOf("wakingPeer", "connecting", "sending")))
        assertTrue(s.events.indexOf("wake") < s.events.indexOfFirst { it.startsWith("send ") })
    }

    @Test fun peerNeverReachableFailsClearlyAfterBoundedRetries() {
        val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) { defaultResolve = { null } }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("nobody home")).transferId)
        assertEquals(TransferState.FAILED, record.state)
        assertEquals(CrossivaError.PEER_UNREACHABLE, record.failureCode)
        assertEquals(s.retry.maxAttempts - 1, record.retryCount)
        assertEquals(0, s.sendCount())
        assertTrue("wake attempts are bounded", s.wakes.size <= s.retry.maxAttempts)
    }

    @Test fun localOnlyPeerIsNeverWoken() {
        val s = sim { defaultResolve = { null } }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("local")).transferId)
        assertEquals(CrossivaError.PEER_UNREACHABLE, record.failureCode)
        assertTrue(s.wakes.isEmpty())
    }

    @Test fun transientFailureBeforePayloadIsRetriedOnce() {
        val s = sim { sendScript += { _ -> throw CrossivaException(CrossivaError.CONNECTION_CLOSED) } }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("retry me")).transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        assertEquals(1, record.retryCount)
        assertEquals(2, s.sendCount())
        assertEquals(1, s.events.count { it == "payload_flushed" })
    }

    @Test fun rawPlatformErrorsFromPortsAreMappedAndRetriedLikeDomainErrors() {
        // Pre-payload: a raw socket error is classified (ECONNREFUSED → peer_unreachable) and retried.
        val s = sim { repeat(3) { sendScript += { _ -> throw java.net.ConnectException("connect failed: ECONNREFUSED") } } }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("raw")).transferId)
        assertEquals(CrossivaError.PEER_UNREACHABLE, record.failureCode)
        assertEquals(3, s.sendCount())
        assertEquals(2, record.retryCount)
        // After payload start: a raw I/O fault is an interruption, never resent.
        s.sendScript += { l -> l.onPayloadStarted(); throw java.io.IOException("recvfrom failed: ECONNRESET") }
        val interrupted = s.awaitTerminal(s.send(file(5_000_000, identity = "content://doc/raw")).transferId)
        assertEquals(CrossivaError.INTERRUPTED, interrupted.failureCode)
        assertEquals(4, s.sendCount())
        // Unknown runtime errors are contained as `unknown` and never retried.
        s.sendScript += { _ -> throw IllegalStateException("bug") }
        val unknown = s.awaitTerminal(s.send(OutgoingItem.Text("bug")).transferId)
        assertEquals(CrossivaError.UNKNOWN, unknown.failureCode)
        assertEquals(5, s.sendCount())
    }

    @Test fun securityFailuresAreNeverRetried() {
        for (error in CrossivaError.entries.filter { it.category == com.singheverything.crossiva.domain.UserCategory.SECURITY }) {
            val s = sim { sendScript += { _ -> throw CrossivaException(error) } }
            val record = s.awaitTerminal(s.send(OutgoingItem.Text("sec-${error.code}")).transferId)
            assertEquals(error, record.failureCode)
            assertEquals(error.code, 1, s.sendCount())
        }
    }

    @Test fun failureAfterPayloadStartIsInterruptedAndNeverAutoResent() {
        val s = sim { sendScript += { l -> l.onPayloadStarted(); throw CrossivaException(CrossivaError.CONNECTION_CLOSED) } }
        val record = s.awaitTerminal(s.send(file(10_000_000)).transferId)
        assertEquals(CrossivaError.INTERRUPTED, record.failureCode)
        assertEquals(1, s.sendCount())
        assertEquals(0, record.retryCount)
    }

    @Test fun duplicateUiTriggerIsSuppressedButDistinctSendsAreNot() {
        val s = sim()
        val a = s.send(OutgoingItem.Text("same"))
        val b = s.send(OutgoingItem.Text("same"))
        val c = s.send(OutgoingItem.Text("different"))
        assertTrue(b.duplicate); assertEquals(a.transferId, b.transferId)
        assertFalse(c.duplicate)
        s.awaitTerminal(a.transferId); s.awaitTerminal(c.transferId)
        assertEquals(2, s.sendCount())
        // After the window, the same content is a new, legitimate user send.
        s.clock.addAndGet(s.retry.dedupeWindowMs + 1)
        val d = s.send(OutgoingItem.Text("same"))
        assertFalse(d.duplicate)
        assertEquals(TransferState.COMPLETED, s.awaitTerminal(d.transferId).state)
    }

    @Test fun failedSendCanBeRetriedImmediatelyAsNewTransfer() {
        val s = sim { capsByPeer[TransferSimulation.peer.peerId] = TransferSimulation.textOnlyCaps() }
        val first = s.awaitTerminal(s.send(OutgoingItem.Text("x".repeat(4096))).transferId)
        assertEquals(TransferState.FAILED, first.state)
        val again = s.send(OutgoingItem.Text("x".repeat(4096)))
        assertFalse("explicit retry after failure is not a duplicate", again.duplicate)
        assertNotEquals(first.transferId, again.transferId)
    }

    @Test fun cancellationInEveryActivePhaseIsTerminalAndStopsWork() {
        // queued (waiting behind another transfer)
        run {
            val gate = TransferSimulation.Gate()
            val s = sim { sendScript += { l -> l.onPayloadStarted(); gate.pass() } }
            val first = s.send(OutgoingItem.Text("blocking"))
            val queued = s.send(OutgoingItem.Text("queued"))
            s.waitUntil { s.events.contains("payload_started") }
            s.coordinator.cancel(queued.transferId)
            assertEquals(TransferState.CANCELLED, s.awaitTerminal(queued.transferId).state)
            gate.open()
            assertEquals(TransferState.COMPLETED, s.awaitTerminal(first.transferId).state)
            assertEquals(1, s.sendCount())
        }
        // waking
        run {
            val gate = TransferSimulation.Gate()
            val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) {
                defaultResolve = { null }; wakeResult = { gate.pass(); true }
            }
            val t = s.send(OutgoingItem.Text("wake"))
            s.waitUntil { s.events.contains("wake") }
            s.coordinator.cancel(t.transferId)
            assertEquals(TransferState.CANCELLED, s.awaitTerminal(t.transferId).state)
            gate.open()
            Thread.sleep(30)
            assertEquals("wake callback after cancellation changes nothing", TransferState.CANCELLED, s.journal.get(t.transferId)!!.state)
            assertEquals(0, s.sendCount())
        }
        // connecting
        run {
            val gate = TransferSimulation.Gate()
            val s = sim { resolveScript += { gate.pass(); TransferSimulation.endpoint } }
            val t = s.send(OutgoingItem.Text("connect"))
            s.waitUntil { s.events.contains("resolve") }
            s.coordinator.cancel(t.transferId)
            assertEquals(TransferState.CANCELLED, s.awaitTerminal(t.transferId).state)
            gate.open(); Thread.sleep(30)
            assertEquals(0, s.sendCount())
        }
        // sending
        run {
            val s = sim { sendScript += { l -> l.onPayloadStarted(); delay(60_000) } }
            val t = s.send(file(10_000))
            s.waitUntil { s.events.contains("payload_started") }
            s.coordinator.cancel(t.transferId)
            val record = s.awaitTerminal(t.transferId)
            assertEquals(TransferState.CANCELLED, record.state)
            assertEquals(CrossivaError.CANCELLED, record.failureCode)
            assertFalse(s.events.contains("payload_flushed"))
        }
    }

    @Test fun cancelIsIdempotentAndDoesNotTouchOtherTransfers() {
        val s = sim()
        val done = s.awaitTerminal(s.send(OutgoingItem.Text("done")).transferId)
        s.coordinator.cancel(done.transferId)
        s.coordinator.cancel(done.transferId)
        assertEquals(TransferState.COMPLETED, s.journal.get(done.transferId)!!.state)
        s.coordinator.cancel("unknown-id")
        assertEquals(1, s.journal.all().size)
    }

    @Test fun appRestartReconcilesInFlightTransfersAsInterrupted() {
        val store = InMemoryJournalStore()
        val s = sim(factory = { TransferSimulation(store = store) })
        val completed = s.awaitTerminal(s.send(OutgoingItem.Text("finished")).transferId)
        s.sendScript += { l -> l.onPayloadStarted(); delay(60_000) }
        val inflight = s.send(file(10_000_000))
        s.waitUntil { s.events.count { it == "payload_started" } == 2 }
        // Process death: only what was already persisted survives (no cancellation handler runs).
        val persistedAtDeath = store.saved
        s.close()

        val restarted = TransferJournal(InMemoryJournalStore(persistedAtDeath), now = { 2_000_000_000_000 })
        assertEquals(TransferState.SENDING, restarted.get(inflight.transferId)!!.state)
        val reconciled = restarted.reconcileAfterRestart()
        assertEquals(listOf(inflight.transferId), reconciled.map { it.transferId })
        assertEquals(CrossivaError.INTERRUPTED, restarted.get(inflight.transferId)!!.failureCode)
        assertEquals(TransferState.COMPLETED, restarted.get(completed.transferId)!!.state)
        assertTrue("reconciliation is idempotent", restarted.reconcileAfterRestart().isEmpty())
        assertFalse("never auto-resumed", restarted.get(inflight.transferId)!!.resumeSupported)
    }

    // ── Security ─────────────────────────────────────────────────────────────

    @Test fun revokedOrUntrustedPeerNeverStartsTransfer() {
        for (phase in listOf(TrustPhase.REVOKED, TrustPhase.UNPAIRED, TrustPhase.PROOF_VERIFIED, TrustPhase.QR_PRESENTED, TrustPhase.DISCOVERABLE)) {
            val s = sim(factory = { TransferSimulation(phase = phase, hybrid = true) })
            val record = s.awaitTerminal(s.send(OutgoingItem.Text("secret")).transferId)
            assertEquals(phase.name, if (phase == TrustPhase.REVOKED) CrossivaError.PEER_REVOKED else CrossivaError.PEER_UNTRUSTED, record.failureCode)
            assertTrue(phase.name, s.events.isEmpty())
            assertTrue(s.wakes.isEmpty())
        }
    }

    @Test fun missingKeyOrPolicyBlockFailsClosed() {
        val noKey = sim { keyAvailable = false }
        assertEquals(CrossivaError.KEY_UNAVAILABLE, noKey.awaitTerminal(noKey.send(OutgoingItem.Text("a")).transferId).failureCode)
        val blocked = sim { policyAllowed = false }
        assertEquals(CrossivaError.POLICY_BLOCKED, blocked.awaitTerminal(blocked.send(OutgoingItem.Text("a")).transferId).failureCode)
        assertEquals(0, noKey.events.size + blocked.events.size)
    }

    @Test fun unauthenticatedOrForgedSetupNeverSendsPayloadAndIsNotRetried() {
        for ((outcome, failure) in listOf(AuthOutcome.UNVERIFIED to CrossivaError.AUTHENTICATION_FAILED,
                AuthOutcome.INCOMPATIBLE to CrossivaError.PROTOCOL_INCOMPATIBLE)) {
            val s = sim(factory = { TransferSimulation(initialCaps = null) }) { authScript += { outcome } }
            val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
            assertEquals(failure, record.failureCode)
            assertEquals(0, s.sendCount())
            assertEquals(1, s.events.count { it == "authenticate" })
        }
    }

    @Test fun badHmacReplayStaleAndIntegrityFailuresAreNonRetryable() {
        for (failure in listOf(CrossivaError.AUTHENTICATION_FAILED, CrossivaError.REPLAY_REJECTED,
                CrossivaError.INTEGRITY_FAILED, CrossivaError.PROTOCOL_INCOMPATIBLE)) {
            val s = sim { sendScript += { _ -> throw CrossivaException(failure) } }
            val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
            assertEquals(failure, record.failureCode)
            assertEquals(1, s.sendCount())
            assertEquals(0, record.retryCount)
        }
    }

    @Test fun capabilitiesForAnotherPeerAreNotAuthority() {
        val s = sim(factory = { TransferSimulation(initialCaps = null) }) {
            capsByPeer["some-other-peer"] = TransferSimulation.baselineCaps()
            authScript += { AuthOutcome.UNVERIFIED }
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(CrossivaError.AUTHENTICATION_FAILED, record.failureCode)
        assertEquals(0, s.sendCount())
    }

    @Test fun capabilityMismatchDiscoveredDuringSetupBlocksPayload() {
        val s = sim(factory = { TransferSimulation(initialCaps = null) }) { capsGrantedOnAuth = TransferSimulation.textOnlyCaps() }
        val record = s.awaitTerminal(s.send(image()).transferId)
        assertEquals(CrossivaError.CAPABILITY_UNSUPPORTED, record.failureCode)
        assertEquals(0, s.sendCount())
    }

    @Test fun setupThatGrantsNoCapabilitiesIsNotNegotiated() {
        val s = sim(factory = { TransferSimulation(initialCaps = null) }) { capsGrantedOnAuth = null }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(CrossivaError.NOT_NEGOTIATED, record.failureCode)
        assertEquals(0, s.sendCount())
    }

    @Test fun noCloudPayloadFallbackAndWakeCarriesNoContent() {
        val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) { defaultResolve = { null } }
        val secret = "my-clipboard-secret-123456"
        val record = s.awaitTerminal(s.send(OutgoingItem.Text(secret)).transferId)
        assertEquals(CrossivaError.PEER_UNREACHABLE, record.failureCode)
        assertTrue(s.wakes.isNotEmpty())
        assertTrue("wake requests carry only a peer digest and a reason",
            s.wakes.all { it.toString().contains(TransferSimulation.peer.journalRef) && !it.toString().contains(secret) })
        assertEquals(setOf("peerRef", "reason"), WakeRequest::class.java.declaredFields
            .filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet())
        assertTrue(s.logs.none { it.contains(secret) || it.contains(TransferSimulation.peer.peerId) })
        assertFalse((s.journalStore as InMemoryJournalStore).saved!!.contains(secret))
        assertEquals(0, s.sendCount())
    }

    @Test fun stepTimeoutIsBoundedAndLateSuccessIsIgnored() {
        val s = sim(factory = { TransferSimulation(initialCaps = null, stepTimeoutMs = 100) }) {
            authScript += { delay(400); AuthOutcome.VERIFIED }
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("slow")).transferId)
        assertEquals("retry after timeout succeeds with a fresh setup", TransferState.COMPLETED, record.state)
        assertEquals(1, record.retryCount)
        assertEquals(2, s.events.count { it == "authenticate" })
        Thread.sleep(450)
        assertEquals(TransferState.COMPLETED, s.journal.get(record.transferId)!!.state)
    }

    // ── Races ────────────────────────────────────────────────────────────────

    @Test fun twoStartsInTheSameMillisecondProduceOneTransfer() {
        val s = sim()
        val barrier = CyclicBarrier(8)
        val pool = Executors.newFixedThreadPool(8)
        val tickets = java.util.Collections.synchronizedList(mutableListOf<SendTicket>())
        repeat(8) { pool.submit { barrier.await(); tickets += s.send(OutgoingItem.Text("racy")) } }
        pool.shutdown(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, tickets.map { it.transferId }.toSet().size)
        assertEquals(7, tickets.count { it.duplicate })
        s.awaitTerminal(tickets.first().transferId)
        assertEquals(1, s.sendCount())
        assertEquals(1, s.journal.all().size)
    }

    @Test fun concurrentDistinctSendsAreSerializedNotDropped() {
        val s = sim()
        val ids = (1..5).map { s.send(OutgoingItem.Text("item-$it")).transferId }
        ids.forEach { assertEquals(TransferState.COMPLETED, s.awaitTerminal(it).state) }
        assertEquals(5, s.sendCount())
        // Serialized: each flush happens before the next send starts.
        val sends = s.events.filter { it.startsWith("send ") || it == "payload_flushed" }
        sends.chunked(2).forEach { assertTrue(it[0].startsWith("send ")); assertEquals("payload_flushed", it[1]) }
    }

    @Test fun revokeWhileSendingAbortsWithDeterministicFailure() {
        val started = CountDownLatch(1)
        val s = sim { sendScript += { l -> l.onPayloadStarted(); started.countDown(); delay(60_000) } }
        val t = s.send(file(50_000_000))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        s.phase = TrustPhase.REVOKED
        s.coordinator.onTrustChanged(TrustPhase.REVOKED)
        val record = s.awaitTerminal(t.transferId)
        assertEquals(TransferState.FAILED, record.state)
        assertEquals(CrossivaError.PEER_REVOKED, record.failureCode)
        Thread.sleep(30)
        assertEquals("cancellation callback did not overwrite the failure", CrossivaError.PEER_REVOKED, s.journal.get(t.transferId)!!.failureCode)
        // A new send after revocation never reaches the link.
        val after = s.awaitTerminal(s.send(OutgoingItem.Text("post-revoke")).transferId)
        assertEquals(CrossivaError.PEER_REVOKED, after.failureCode)
        assertEquals(1, s.sendCount())
    }

    @Test fun revokeBetweenNegotiationAndPayloadPreventsPayload() {
        val s = sim(factory = { TransferSimulation(initialCaps = null) })
        s.authScript += { s.phase = TrustPhase.REVOKED; AuthOutcome.VERIFIED }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(CrossivaError.PEER_REVOKED, record.failureCode)
        assertEquals(0, s.sendCount())
    }

    @Test fun retryRacingTheOriginalCallbackCannotCompleteTwice() {
        // First attempt fails before payload; its late progress callback arrives after the retry.
        var staleListener: PayloadListener? = null
        val s = sim {
            sendScript += { l -> staleListener = l; throw CrossivaException(CrossivaError.CONNECTION_CLOSED) }
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        staleListener!!.onProgress(999)
        assertEquals(TransferState.COMPLETED, s.journal.get(record.transferId)!!.state)
        assertNull("terminal transition again is a no-op", s.journal.transition(record.transferId, TransferState.SENDING, "stale"))
        assertEquals(1, s.logs.count { it.startsWith("TRANSFER_STATE id=${record.transferId.take(8)} ") && it.contains("new=completed") })
    }

    @Test fun networkChangeDuringSendBeforeAndAfterPayload() {
        val before = sim { sendScript += { _ -> throw CrossivaException(CrossivaError.CONNECTION_TIMEOUT) } }
        assertEquals(TransferState.COMPLETED, before.awaitTerminal(before.send(OutgoingItem.Text("a")).transferId).state)
        val after = sim { sendScript += { l -> l.onPayloadStarted(); throw CrossivaException(CrossivaError.CONNECTION_TIMEOUT) } }
        assertEquals(CrossivaError.INTERRUPTED, after.awaitTerminal(after.send(OutgoingItem.Text("a")).transferId).failureCode)
    }

    @Test fun wakeCallbackRacingLocalDiscoveryUsesWhicheverArrivesFirst() {
        val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) {
            // First resolve misses; BLE discovers the endpoint on the first poll after the wake.
            resolveScript += { null }
            wakeResult = { true }
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(TransferState.COMPLETED, record.state)
        assertEquals(1, s.wakes.size)
        assertEquals(1, s.sendCount())
    }

    @Test fun wakeFailureIsRetryableButBounded() {
        val s = sim(factory = { TransferSimulation(phase = TrustPhase.BACKGROUND_READY, hybrid = true) }) {
            defaultResolve = { null }; wakeResult = { false }
        }
        val record = s.awaitTerminal(s.send(OutgoingItem.Text("x")).transferId)
        assertEquals(CrossivaError.WAKE_FAILED, record.failureCode)
        assertEquals(s.retry.maxAttempts, s.wakes.size)
    }

    @Test fun foregroundBackgroundTrustSignalsWithoutRevocationDoNotAbort() {
        val gate = TransferSimulation.Gate()
        val s = sim { sendScript += { l -> l.onPayloadStarted(); gate.pass() } }
        val t = s.send(OutgoingItem.Text("x"))
        s.waitUntil { s.events.contains("payload_started") }
        s.coordinator.onTrustChanged(TrustPhase.LOCAL_READY)
        s.coordinator.onTrustChanged(TrustPhase.BACKGROUND_READY)
        gate.open()
        assertEquals(TransferState.COMPLETED, s.awaitTerminal(t.transferId).state)
    }
}
