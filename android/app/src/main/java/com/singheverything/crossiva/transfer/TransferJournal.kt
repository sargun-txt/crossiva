package com.singheverything.crossiva.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaEvent
import com.singheverything.crossiva.domain.CrossivaLog
import com.singheverything.crossiva.domain.SafeValue
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Durable storage for metadata-only journal snapshots. */
interface TransferJournalStore {
    fun load(): String?
    fun save(json: String)
}

class InMemoryJournalStore(initial: String? = null) : TransferJournalStore {
    @Volatile var saved: String? = initial
    override fun load(): String? = saved
    override fun save(json: String) { saved = json }
}

/**
 * Receives structured [CrossivaEvent] lines built by [CrossivaLog.line]; production forwards them
 * to [CrossivaLog.sink]. Only [SafeValue] fields can be attached, so no content can reach it.
 */
fun interface TransferLogger { fun log(line: String) }

internal fun TransferLogger.event(event: CrossivaEvent, vararg fields: Pair<String, SafeValue>) =
    log(CrossivaLog.line(event, *fields))

/**
 * Authoritative local transfer journal. Every state change goes through [transition], which
 * enforces [TransferLifecycle]; terminal states are idempotent and can never be left.
 */
class TransferJournal(
    private val store: TransferJournalStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val logger: TransferLogger = TransferLogger { },
    private val maxRecords: Int = 200,
    private val newId: () -> String = { UUID.randomUUID().toString() }
) {
    private val lock = Any()
    private val records = LinkedHashMap<String, TransferRecord>()
    private val _snapshot = MutableStateFlow<List<TransferRecord>>(emptyList())
    val snapshot: StateFlow<List<TransferRecord>> = _snapshot.asStateFlow()

    init {
        synchronized(lock) {
            store.load()?.let { json -> runCatching { decode(json) }.getOrNull()?.forEach { records[it.transferId] = it } }
            publish(persist = false)
        }
    }

    fun get(id: String): TransferRecord? = synchronized(lock) { records[id] }
    fun all(): List<TransferRecord> = synchronized(lock) { records.values.toList() }
    fun active(): List<TransferRecord> = synchronized(lock) { records.values.filter { !it.state.isTerminal } }

    fun createOutbound(peerRef: String, kind: ContentKind, declaredSize: Long): TransferRecord =
        create(peerRef, TransferDirection.OUTBOUND, kind, declaredSize, TransferState.QUEUED)

    /** Inbound records exist only after an authenticated TCP v2 header was verified. */
    fun createInbound(peerRef: String, kind: ContentKind, declaredSize: Long): TransferRecord =
        create(peerRef, TransferDirection.INBOUND, kind, declaredSize, TransferState.RECEIVING,
            transport = DataTransport.TCP_V2)

    private fun create(peerRef: String, direction: TransferDirection, kind: ContentKind, size: Long,
                       state: TransferState, transport: DataTransport = DataTransport.NONE): TransferRecord =
        synchronized(lock) {
            val t = now()
            val record = TransferRecord(newId(), peerRef, direction, kind, size, transport, state, t, t,
                startedAtMs = if (direction == TransferDirection.INBOUND) t else null)
            records[record.transferId] = record
            logger.event(CrossivaEvent.TRANSFER_STATE, "id" to SafeValue.id(record.transferId), "old" to SafeValue.reason("none"),
                "new" to SafeValue.of(state), "reason" to SafeValue.reason("created"), "direction" to SafeValue.of(direction),
                "kind" to SafeValue.of(kind))
            prune()
            publish()
            record
        }

    /**
     * Applies a lifecycle transition. Returns the stored record, or null if the transfer is
     * unknown or the transition is illegal (which is logged and leaves the record unchanged).
     */
    fun transition(
        id: String,
        to: TransferState,
        reason: String,
        failure: CrossivaError? = null,
        integrityVerified: Boolean? = null,
        transport: DataTransport? = null
    ): TransferRecord? = synchronized(lock) {
        val current = records[id] ?: return null
        val result = TransferLifecycle.transition(current.state, to)
        if (!result.legal) {
            logger.event(CrossivaEvent.TRANSFER_STATE_REJECTED, "id" to SafeValue.id(id), "old" to SafeValue.of(current.state),
                "new" to SafeValue.of(to), "reason" to SafeValue.reason(reason))
            return null
        }
        if (!result.changed) return current
        val t = now()
        val code = when (to) {
            TransferState.FAILED -> failure ?: CrossivaError.UNKNOWN
            TransferState.CANCELLED -> CrossivaError.CANCELLED
            else -> current.failureCode
        }
        val updated = current.copy(
            state = to,
            updatedAtMs = t,
            startedAtMs = current.startedAtMs ?: if (to == TransferState.SENDING || to == TransferState.RECEIVING) t else null,
            completedAtMs = if (to.isTerminal) t else current.completedAtMs,
            failureCode = code,
            integrityVerified = integrityVerified ?: current.integrityVerified,
            transport = transport ?: current.transport
        )
        records[id] = updated
        logger.event(CrossivaEvent.TRANSFER_STATE, "id" to SafeValue.id(id), "old" to SafeValue.of(current.state),
            "new" to SafeValue.of(to), "reason" to SafeValue.reason(reason))
        when (to) {
            TransferState.FAILED -> code?.let { failed ->
                logger.event(CrossivaEvent.TRANSFER_FAILED, "id" to SafeValue.id(id), "code" to SafeValue.of(failed),
                    "retryable" to SafeValue.of(failed.retryable), "severity" to SafeValue.of(failed.severity),
                    "direction" to SafeValue.of(updated.direction), "kind" to SafeValue.of(updated.contentKind))
            }
            TransferState.COMPLETED -> logger.event(CrossivaEvent.TRANSFER_COMPLETED, "id" to SafeValue.id(id),
                "direction" to SafeValue.of(updated.direction), "kind" to SafeValue.of(updated.contentKind),
                "bytes" to SafeValue.of(updated.declaredSize), "verified" to SafeValue.of(updated.integrityVerified),
                "retries" to SafeValue.of(updated.retryCount))
            else -> Unit
        }
        publish()
        updated
    }

    fun recordRetry(id: String, failure: CrossivaError): TransferRecord? = mutate(id) {
        logger.event(CrossivaEvent.TRANSFER_RETRY, "id" to SafeValue.id(id), "attempt" to SafeValue.of(it.retryCount + 1),
            "code" to SafeValue.of(failure))
        it.copy(retryCount = it.retryCount + 1)
    }

    fun markPayloadStarted(id: String): TransferRecord? = mutate(id) { it.copy(payloadStarted = true) }

    /** Progress is kept in memory; only state changes are persisted, to avoid write storms. */
    fun recordProgress(id: String, bytes: Long): TransferRecord? = mutate(id, persist = false) {
        it.copy(bytesTransferred = bytes.coerceAtLeast(it.bytesTransferred))
    }

    private fun mutate(id: String, persist: Boolean = true, block: (TransferRecord) -> TransferRecord): TransferRecord? =
        synchronized(lock) {
            val current = records[id] ?: return null
            if (current.state.isTerminal) return current
            val updated = block(current).copy(updatedAtMs = now())
            records[id] = updated
            publish(persist)
            updated
        }

    /**
     * Called once at process start. No transfer survives a restart in flight: without negotiated
     * resumable transfer (never assumed), each is closed as `failed(interrupted)`. Terminal
     * records are untouched.
     */
    fun reconcileAfterRestart(): List<TransferRecord> = synchronized(lock) {
        val interrupted = records.values.filter { !it.state.isTerminal }.map { it.transferId }
        interrupted.forEach { id ->
            val current = records.getValue(id)
            val t = now()
            records[id] = current.copy(state = TransferState.FAILED, failureCode = CrossivaError.INTERRUPTED,
                updatedAtMs = t, completedAtMs = t)
            logger.event(CrossivaEvent.TRANSFER_STATE, "id" to SafeValue.id(id), "old" to SafeValue.of(current.state),
                "new" to SafeValue.of(TransferState.FAILED), "reason" to SafeValue.reason("restart_reconciliation"))
            logger.event(CrossivaEvent.TRANSFER_FAILED, "id" to SafeValue.id(id), "code" to SafeValue.of(CrossivaError.INTERRUPTED),
                "retryable" to SafeValue.of(false), "severity" to SafeValue.of(CrossivaError.INTERRUPTED.severity),
                "direction" to SafeValue.of(current.direction), "kind" to SafeValue.of(current.contentKind))
        }
        if (interrupted.isNotEmpty()) publish()
        interrupted.map { records.getValue(it) }
    }

    fun clearTerminal() = synchronized(lock) {
        records.entries.removeAll { it.value.state.isTerminal }
        publish()
    }

    private fun prune() {
        if (records.size <= maxRecords) return
        val removable = records.values.filter { it.state.isTerminal }.sortedBy { it.updatedAtMs }
        for (record in removable) {
            if (records.size <= maxRecords) break
            records.remove(record.transferId)
        }
    }

    private fun publish(persist: Boolean = true) {
        val list = records.values.toList()
        _snapshot.value = list
        if (persist) store.save(encode(list))
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun shortId(id: String) = id.take(8)

        fun encode(list: List<TransferRecord>): String {
            val array = JSONArray()
            list.forEach { r ->
                array.put(JSONObject().apply {
                    put("transferId", r.transferId); put("peerRef", r.peerRef)
                    put("direction", r.direction.wire); put("contentKind", r.contentKind.wire)
                    put("declaredSize", r.declaredSize); put("transport", r.transport.wire)
                    put("state", r.state.wire); put("createdAt", r.createdAtMs); put("updatedAt", r.updatedAtMs)
                    r.startedAtMs?.let { put("startedAt", it) }; r.completedAtMs?.let { put("completedAt", it) }
                    put("retryCount", r.retryCount); r.failureCode?.let { put("failureCode", it.code) }
                    put("integrityVerified", r.integrityVerified); put("resumeSupported", r.resumeSupported)
                    put("payloadStarted", r.payloadStarted); put("bytesTransferred", r.bytesTransferred)
                })
            }
            return JSONObject().put("version", SCHEMA_VERSION).put("records", array).toString()
        }

        /** Unknown versions or malformed rows are dropped rather than trusted. */
        fun decode(json: String): List<TransferRecord> {
            val root = JSONObject(json)
            if (root.optInt("version") != SCHEMA_VERSION) return emptyList()
            val array = root.getJSONArray("records")
            return (0 until array.length()).mapNotNull { i ->
                runCatching {
                    val o = array.getJSONObject(i)
                    TransferRecord(
                        transferId = o.getString("transferId"), peerRef = o.getString("peerRef"),
                        direction = TransferDirection.entries.first { it.wire == o.getString("direction") },
                        contentKind = ContentKind.fromWire(o.getString("contentKind"))!!,
                        declaredSize = o.getLong("declaredSize"),
                        transport = DataTransport.fromWire(o.getString("transport")),
                        state = TransferState.fromWire(o.getString("state"))!!,
                        createdAtMs = o.getLong("createdAt"), updatedAtMs = o.getLong("updatedAt"),
                        startedAtMs = if (o.has("startedAt")) o.getLong("startedAt") else null,
                        completedAtMs = if (o.has("completedAt")) o.getLong("completedAt") else null,
                        retryCount = o.optInt("retryCount"),
                        failureCode = if (o.has("failureCode")) CrossivaError.fromCode(o.getString("failureCode")) else null,
                        integrityVerified = o.optBoolean("integrityVerified"),
                        resumeSupported = o.optBoolean("resumeSupported"),
                        payloadStarted = o.optBoolean("payloadStarted"),
                        bytesTransferred = o.optLong("bytesTransferred")
                    )
                }.getOrNull()
            }
        }
    }
}
