package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TrustStateMachineTest {
    private fun sharedFixture(): String {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "protocol/trust-state-v1.json").exists()) dir = dir.parentFile
        return File(requireNotNull(dir), "protocol/trust-state-v1.json").readText()
    }

    private fun Enum<*>.sharedName(): String = name.lowercase().split('_').let { words ->
        words.first() + words.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
    }

    @Test fun vocabularyAndHappyPathMatchSharedFixture() {
        val fixture = sharedFixture()
        fun names(key: String): List<String> {
            val body = Regex("\\\"$key\\\"\\s*:\\s*\\[([^]]*)]", RegexOption.DOT_MATCHES_ALL)
                .find(fixture)!!.groupValues[1]
            return Regex("\\\"([^\\\"]+)\\\"").findAll(body).map { it.groupValues[1] }.toList()
        }
        assertEquals(TrustPhase.values().filter { it.isDurable }.map { it.sharedName() }, names("durable"))
        assertEquals(TrustPhase.values().filterNot { it.isDurable }.map { it.sharedName() }, names("transient"))

        var phase = TrustPhase.UNPAIRED
        val rows = Regex("\\[\\s*\\\"([^\\\"]+)\\\"\\s*,\\s*\\\"([^\\\"]+)\\\"\\s*,\\s*\\\"([^\\\"]+)\\\"\\s*]")
            .findAll(fixture).map { it.groupValues.drop(1) }.toList()
        assertEquals(8, rows.size)
        for ((from, event, to) in rows) {
            assertEquals(from, phase.sharedName())
            phase = TrustStateMachine.transition(
                phase,
                TrustEvent.values().first { it.sharedName().equals(event, ignoreCase = true) }
            ).to
            assertEquals(to, phase.sharedName())
        }
    }

    private fun happyPath(): List<TrustPhase> {
        var state = TrustPhase.UNPAIRED
        val states = mutableListOf(state)
        for (event in listOf(TrustEvent.START_DISCOVERY, TrustEvent.PAIR_PRESENCE, TrustEvent.PRESENT_QR,
            TrustEvent.VERIFY_PROOF, TrustEvent.COMMIT_TRUST, TrustEvent.BEGIN_LOCAL_SETUP,
            TrustEvent.VERIFY_SETUP_ACK, TrustEvent.VERIFY_BACKGROUND)) {
            state = TrustStateMachine.transition(state, event).to; states += state
        }
        return states
    }

    @Test fun normalPairLocalAndBackgroundFlow() = assertEquals(TrustPhase.values().dropLast(1), happyPath())
    @Test fun allTransportSignalsNeverElevateAnyState() {
        val signals = listOf(TrustEvent.BLE_CONNECTED, TrustEvent.BLE_DISCONNECTED, TrustEvent.TCP_ACCEPTED,
            TrustEvent.TCP_UNAVAILABLE, TrustEvent.FIRESTORE_UNAVAILABLE, TrustEvent.FCM_UNAVAILABLE,
            TrustEvent.NETWORK_LOST)
        for (phase in TrustPhase.values()) for (event in signals)
            assertEquals("$phase + $event", phase, TrustStateMachine.transition(phase, event).to)
    }
    @Test fun invalidProofAndAckFailClosed() {
        assertEquals(TrustPhase.QR_PRESENTED, TrustStateMachine.transition(TrustPhase.QR_PRESENTED, TrustEvent.INVALID_PROOF).to)
        assertEquals(TrustPhase.LOCAL_SETUP_PENDING, TrustStateMachine.transition(TrustPhase.LOCAL_SETUP_PENDING, TrustEvent.INVALID_SETUP_ACK).to)
        assertEquals(TrustPhase.TRUSTED, TrustStateMachine.transition(TrustPhase.TRUSTED, TrustEvent.VERIFY_SETUP_ACK).to)
    }
    @Test fun duplicateAndRaceEventsAreIdempotent() {
        for ((phase, event) in listOf(
            TrustPhase.PAIRING_REQUESTED to TrustEvent.PAIR_PRESENCE,
            TrustPhase.QR_PRESENTED to TrustEvent.PRESENT_QR,
            TrustPhase.PROOF_VERIFIED to TrustEvent.VERIFY_PROOF,
            TrustPhase.LOCAL_READY to TrustEvent.VERIFY_SETUP_ACK))
            assertEquals(phase, TrustStateMachine.transition(phase, event).to)
    }
    @Test fun revocationRequiresFreshPairingAndWinsRaces() {
        for (phase in listOf(TrustPhase.PROOF_VERIFIED, TrustPhase.TRUSTED, TrustPhase.LOCAL_SETUP_PENDING,
            TrustPhase.LOCAL_READY, TrustPhase.BACKGROUND_READY)) {
            val revoked = TrustStateMachine.transition(phase, TrustEvent.REVOKE).to
            assertEquals(TrustPhase.REVOKED, revoked)
            for (event in TrustEvent.values().filter { it != TrustEvent.RESET })
                assertFalse(TrustStateMachine.transition(revoked, event).to.isTrusted)
            assertEquals(TrustPhase.UNPAIRED, TrustStateMachine.transition(revoked, TrustEvent.RESET).to)
        }
    }
    @Test fun restartRestoresOnlyDurableConsistentStates() {
        for (phase in TrustPhase.values()) {
            val restored = TrustStateMachine.restoresSafely(phase, true, true, true)
            if (phase.isDurable) assertEquals(phase, restored) else assertEquals(TrustPhase.REVOKED, restored)
        }
        for (phase in listOf(TrustPhase.PROOF_VERIFIED, TrustPhase.TRUSTED, TrustPhase.LOCAL_READY, TrustPhase.BACKGROUND_READY)) {
            assertEquals(TrustPhase.REVOKED, TrustStateMachine.restoresSafely(phase, false, true, true))
            assertEquals(TrustPhase.REVOKED, TrustStateMachine.restoresSafely(phase, true, false, true))
            assertEquals(TrustPhase.REVOKED, TrustStateMachine.restoresSafely(phase, true, true, false))
        }
    }
    @Test fun readinessInvariantsHoldForEveryTransition() {
        for (phase in TrustPhase.values()) for (event in TrustEvent.values()) {
            val next = TrustStateMachine.transition(phase, event).to
            if (next == TrustPhase.LOCAL_READY || next == TrustPhase.BACKGROUND_READY) assertTrue(next.isTrusted)
            if (next == TrustPhase.BACKGROUND_READY) assertTrue(next.isLocalReady)
        }
    }
    @Test fun timeoutNetworkAndServiceFailuresPreserveTrustWithoutReadinessElevation() {
        for (event in listOf(TrustEvent.TCP_UNAVAILABLE, TrustEvent.NETWORK_LOST,
            TrustEvent.FIRESTORE_UNAVAILABLE, TrustEvent.FCM_UNAVAILABLE)) {
            assertEquals(TrustPhase.TRUSTED, TrustStateMachine.transition(TrustPhase.TRUSTED, event).to)
            assertEquals(TrustPhase.LOCAL_READY, TrustStateMachine.transition(TrustPhase.LOCAL_READY, event).to)
        }
    }
}
