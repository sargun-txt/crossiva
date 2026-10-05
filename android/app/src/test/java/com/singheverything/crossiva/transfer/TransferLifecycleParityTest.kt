package com.singheverything.crossiva.transfer

import com.singheverything.crossiva.NegotiatedCapabilities
import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TrustPhase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Asserts the Kotlin lifecycle/policy against the cross-platform fixture also used by Swift. */
class TransferLifecycleParityTest {
    companion object {
        fun fixture(): JSONObject {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            while (dir != null && !File(dir, "protocol/transfer-lifecycle-v1.json").exists()) dir = dir.parentFile
            return JSONObject(File(requireNotNull(dir), "protocol/transfer-lifecycle-v1.json").readText())
        }

        fun strings(array: JSONArray) = (0 until array.length()).map { array.getString(it) }

        fun phase(shared: String): TrustPhase = TrustPhase.entries.first { p ->
            p.name.lowercase().split('_').let { w -> w.first() + w.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } } == shared
        }

        fun caps(fx: JSONObject, name: Any?): NegotiatedCapabilities? {
            if (name == null || name == JSONObject.NULL) return null
            val sets = fx.getJSONObject("capabilitySets")
            val raw = sets.get(name as String)
            val o = if (raw is String) fx.getJSONObject(raw) else raw as JSONObject
            return NegotiatedCapabilities(strings(o.getJSONArray("transports")).toSet(),
                strings(o.getJSONArray("contentTypes")).toSet(), strings(o.getJSONArray("features")).toSet(),
                o.getLong("maxFrameSize"), o.getInt("maxChunkSize"), o.getLong("maxFileSize"), o.getInt("maxConcurrentTransfers"))
        }
    }

    private val fx = fixture()

    @Test fun statesAndTerminalSetMatch() {
        assertEquals(1, fx.getInt("version"))
        assertEquals(strings(fx.getJSONArray("states")), TransferState.entries.map { it.wire })
        assertEquals(strings(fx.getJSONArray("terminal")).toSet(), TransferState.entries.filter { it.isTerminal }.map { it.wire }.toSet())
        assertEquals(fx.getString("initialOutbound"), TransferState.QUEUED.wire)
        assertEquals(fx.getString("initialInbound"), TransferState.RECEIVING.wire)
    }

    @Test fun everyLegalAndIllegalTransitionMatchesFixture() {
        val transitions = fx.getJSONObject("transitions")
        var legal = 0; var illegal = 0
        for (from in TransferState.entries) {
            val allowed = strings(transitions.getJSONArray(from.wire)).toSet()
            for (to in TransferState.entries) {
                if (from == to) continue
                val expected = to.wire in allowed
                assertEquals("${from.wire} -> ${to.wire}", expected, TransferLifecycle.isLegal(from, to))
                assertEquals(expected, TransferLifecycle.transition(from, to).legal)
                if (expected) legal++ else illegal++
            }
        }
        assertTrue(legal > 20 && illegal > 100)
    }

    @Test fun terminalStatesAreIdempotentAndFinal() {
        for (terminal in TransferState.entries.filter { it.isTerminal }) {
            val same = TransferLifecycle.transition(terminal, terminal)
            assertTrue(same.legal); assertFalse(same.changed)
            for (to in TransferState.entries.filter { it != terminal })
                assertFalse("${terminal.wire} must not leave to ${to.wire}", TransferLifecycle.transition(terminal, to).legal)
        }
        val examples = fx.getJSONArray("illegalExamples")
        for (i in 0 until examples.length()) {
            val pair = examples.getJSONArray(i)
            assertFalse(TransferLifecycle.isLegal(TransferState.fromWire(pair.getString(0))!!, TransferState.fromWire(pair.getString(1))!!))
        }
    }

    @Test fun retryEdgesMatch() {
        val edges = fx.getJSONArray("retryEdges")
        val shared = (0 until edges.length()).map { edges.getJSONArray(it).let { e -> e.getString(0) to e.getString(1) } }.toSet()
        assertEquals(shared, TransferLifecycle.retryEdges.map { it.first.wire to it.second.wire }.toSet())
        TransferLifecycle.retryEdges.forEach { assertTrue(TransferLifecycle.isLegal(it.first, it.second)) }
    }

    @Test fun failureTaxonomyMatches() {
        val failures = fx.getJSONObject("failures")
        assertEquals(failures.keys().asSequence().toSet(), TransferFailure.entries.map { it.wire }.toSet())
        for (f in TransferFailure.entries)
            assertEquals(f.wire, failures.getJSONObject(f.wire).getBoolean("retryable"), f.retryable)
    }

    @Test fun retryPolicyMatches() {
        val p = fx.getJSONObject("retryPolicy"); val policy = RetryPolicy()
        assertEquals(p.getInt("maxAttempts"), policy.maxAttempts)
        assertEquals(p.getLong("baseBackoffMs"), policy.baseBackoffMs)
        assertEquals(p.getLong("maxBackoffMs"), policy.maxBackoffMs)
        assertEquals(p.getLong("wakeWaitMs"), policy.wakeWaitMs)
        assertEquals(p.getLong("endpointPollMs"), policy.endpointPollMs)
        assertEquals(p.getLong("dedupeWindowMs"), policy.dedupeWindowMs)
        val schedule = p.getJSONArray("backoffScheduleMs")
        for (i in 0 until schedule.length()) assertEquals(schedule.getLong(i), policy.backoffMs(i + 1))
        assertTrue((1..20).all { policy.backoffMs(it) <= policy.maxBackoffMs })
        assertFalse("payload started is never auto-retried", policy.shouldRetry(TransferFailure.PEER_UNREACHABLE, 1, true))
        assertFalse("budget is bounded", policy.shouldRetry(TransferFailure.PEER_UNREACHABLE, policy.maxAttempts, false))
        assertFalse("non-retryable failure", policy.shouldRetry(TransferFailure.AUTHENTICATION_FAILED, 1, false))
        assertTrue(policy.shouldRetry(TransferFailure.CONNECTION_TIMEOUT, 1, false))
    }

    @Test fun gateCasesMatch() {
        val cases = fx.getJSONArray("gateCases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val result = TransferGates.evaluate(phase(c.getString("phase")), caps(fx, c.opt("caps")),
                ContentKind.fromWire(c.getString("kind"))!!, c.getLong("size"), c.getBoolean("key"), c.getBoolean("policy"))
            assertEquals(c.getString("name"), c.getString("expect"), result?.wire ?: "ok")
        }
        assertEquals(fx.getLong("inMemoryTotalLimit"), TransferGates.IN_MEMORY_TOTAL_LIMIT)
    }

    @Test fun kindCapabilityMappingMatches() {
        val kinds = fx.getJSONObject("kinds")
        for (kind in ContentKind.entries) {
            val k = kinds.getJSONObject(kind.wire)
            assertEquals(strings(k.getJSONArray("capabilities")).toSet(), TransferGates.requiredCapabilities(kind, 1))
            if (k.has("largeCapabilities"))
                assertEquals(strings(k.getJSONArray("largeCapabilities")).toSet(),
                    TransferGates.requiredCapabilities(kind, TransferGates.IN_MEMORY_TOTAL_LIMIT + 1))
        }
    }

    @Test fun wakeCasesMatch() {
        val cases = fx.getJSONArray("wakeCases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.getString("name"), c.getBoolean("expect"),
                TransferGates.wakePermitted(phase(c.getString("phase")), c.getBoolean("hybrid"), caps(fx, c.opt("caps"))))
        }
    }

    @Test fun chunkSelectionMatches() {
        assertEquals(fx.getInt("standardChunkSize"), ChunkPolicy.STANDARD)
        assertEquals(fx.getInt("fastChunkSize"), ChunkPolicy.FAST)
        assertEquals(fx.getLong("largeTransferThreshold"), ChunkPolicy.LARGE_TRANSFER_THRESHOLD)
        val cases = fx.getJSONArray("chunkSelection")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.toString(), c.getInt("expect"), ChunkPolicy.select(ContentKind.fromWire(c.getString("kind"))!!,
                c.getLong("size"), c.getInt("maxChunkSize"), c.getBoolean("preferFast")))
        }
        // Every selected chunk is a valid TCP v2 chunk size.
        listOf(ChunkPolicy.STANDARD, ChunkPolicy.FAST).forEach {
            assertTrue(it >= TcpFrameProtocol.MIN_CHUNK_SIZE && it <= TcpFrameProtocol.MAX_CHUNK_SIZE)
        }
    }

    @Test fun frameErrorMappingMatches() {
        val mapping = fx.getJSONObject("frameErrorMapping")
        for (reason in TcpFrameProtocol.Reason.entries) {
            val shared = reason.name.lowercase().split('_').let { w -> w.first() + w.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }
            assertEquals(reason.name, mapping.getString(shared), InboundTransfers.failureFor(reason).wire)
        }
    }

    @Test fun dataPlaneIsTcpV2Only() {
        assertEquals(listOf("tcpV2"), strings(fx.getJSONArray("dataPlaneTransports")))
        assertEquals(setOf(DataTransport.NONE, DataTransport.TCP_V2), DataTransport.entries.toSet())
        val forbidden = strings(fx.getJSONArray("forbiddenDataPlane"))
        assertTrue(DataTransport.entries.none { it.wire in forbidden })
        assertNull(TransferGates.capabilityGate(caps(fx, "baseline"), ContentKind.TEXT, 1))
    }
}
