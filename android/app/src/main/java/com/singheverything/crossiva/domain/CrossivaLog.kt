package com.singheverything.crossiva.domain

/**
 * Structured, safe observability events (see CROSSIVA_OBSERVABILITY.md).
 *
 * An event line is `NAME key=value …`. Values can only be built through [SafeValue], which
 * accepts enum constants, numbers, booleans, truncated random transfer IDs and short code-defined
 * reason tokens. There is no way to attach free text, so clipboard text, OTPs, file names, keys,
 * HMACs, frames, tokens or pairing/peer identifiers cannot reach a log line through this API.
 */
enum class CrossivaEvent {
    TRUST_STATE,
    CAPABILITY_NEGOTIATED,
    TRANSPORT_SELECTED,
    TCP_AUTH_OK,
    TCP_AUTH_REJECTED,
    TRANSFER_STATE,
    TRANSFER_STATE_REJECTED,
    TRANSFER_RETRY,
    TRANSFER_COMPLETED,
    TRANSFER_FAILED,
    TRANSFER_DUPLICATE_SUPPRESSED,
    WAKE_REQUESTED,
    WAKE_RECEIVED,
    CLOUD_ERROR,
    CRASH_REPORTED
}

/** Enums that render with their stable wire name instead of the Kotlin constant name. */
interface LogToken { val logToken: String }

/** A value that is safe to log by construction. */
class SafeValue private constructor(internal val rendered: String) {
    override fun toString() = rendered

    companion object {
        private val idPattern = Regex("^[0-9a-fA-F-]{8,64}$")
        private val reasonPattern = Regex("^[A-Za-z][A-Za-z0-9_]{0,47}$")

        fun of(value: Enum<*>): SafeValue = SafeValue((value as? LogToken)?.logToken ?: value.name.lowercase())
        fun of(value: CrossivaError): SafeValue = SafeValue(value.code)
        fun of(value: Long): SafeValue = SafeValue(value.toString())
        fun of(value: Int): SafeValue = SafeValue(value.toString())
        fun of(value: Boolean): SafeValue = SafeValue(value.toString())

        /** First 8 characters of a random (non-secret) transfer ID; anything else is refused. */
        fun id(transferId: String): SafeValue =
            SafeValue(if (idPattern.matches(transferId)) transferId.take(8) else "invalid")

        /** A short code-defined token such as `setup_timeout`; anything else is redacted. */
        fun reason(token: String): SafeValue = SafeValue(if (reasonPattern.matches(token)) token else "redacted")
    }
}

object CrossivaLog {
    private val keyPattern = Regex("^[a-z][a-zA-Z0-9]{0,23}$")

    /** Where event lines go. Replaced in tests; production writes to logcat at INFO. */
    @Volatile var sink: (String) -> Unit = { line -> runCatching { android.util.Log.i("CrossivaEvent", line) } }

    fun line(event: CrossivaEvent, vararg fields: Pair<String, SafeValue>): String = buildString {
        append(event.name)
        for ((key, value) in fields) {
            if (!keyPattern.matches(key)) continue
            append(' ').append(key).append('=').append(value.rendered)
        }
    }

    fun emit(event: CrossivaEvent, vararg fields: Pair<String, SafeValue>) {
        val rendered = line(event, *fields)
        runCatching { sink(rendered) }
    }

    /** Cloud control-plane failure: operation token plus mapped domain code, never the exception text. */
    fun cloudError(operation: String, error: Throwable) {
        val code = CrossivaErrors.from(error)
        emit(CrossivaEvent.CLOUD_ERROR, "op" to SafeValue.reason(operation), "code" to SafeValue.of(code),
            "type" to SafeValue.reason(CrossivaErrors.detail(error)))
    }
}
