package com.singheverything.crossiva.domain

/**
 * The Crossiva domain error model (shared fixture `protocol/crossiva-errors-v1.json`).
 *
 * Every platform, BLE, Firebase, file and coordinator error is mapped into exactly one code by
 * [CrossivaErrors]. UI and business logic consume these values, never raw exceptions. [code] is a
 * stable machine identifier: it is persisted in the transfer journal and must never be renamed
 * or reused. None of the fields carries content, identifiers or key material.
 */
enum class CrossivaError(
    val code: String,
    val domain: ErrorDomain,
    /** Whether the coordinator may retry automatically (only ever before payload bytes left). */
    val retryable: Boolean,
    val severity: ErrorSeverity,
    val category: UserCategory,
    val recovery: RecoveryAction
) {
    // trust
    PEER_UNTRUSTED("peer_untrusted", ErrorDomain.TRUST, false, ErrorSeverity.ERROR, UserCategory.PAIRING, RecoveryAction.PAIR_AGAIN),
    PEER_REVOKED("peer_revoked", ErrorDomain.TRUST, false, ErrorSeverity.ERROR, UserCategory.PAIRING, RecoveryAction.PAIR_AGAIN),
    KEY_UNAVAILABLE("key_unavailable", ErrorDomain.TRUST, false, ErrorSeverity.ERROR, UserCategory.PAIRING, RecoveryAction.PAIR_AGAIN),
    // policy
    POLICY_BLOCKED("policy_blocked", ErrorDomain.POLICY, false, ErrorSeverity.INFO, UserCategory.SETTINGS, RecoveryAction.CHANGE_SETTINGS),
    // capability
    NOT_NEGOTIATED("not_negotiated", ErrorDomain.CAPABILITY, true, ErrorSeverity.WARNING, UserCategory.CONNECTION, RecoveryAction.RETRY),
    CAPABILITY_UNSUPPORTED("capability_unsupported", ErrorDomain.CAPABILITY, false, ErrorSeverity.WARNING, UserCategory.COMPATIBILITY, RecoveryAction.UPDATE_APPS),
    PAYLOAD_TOO_LARGE("payload_too_large", ErrorDomain.CAPABILITY, false, ErrorSeverity.WARNING, UserCategory.COMPATIBILITY, RecoveryAction.SEND_SMALLER),
    PROTOCOL_INCOMPATIBLE("protocol_incompatible", ErrorDomain.CAPABILITY, false, ErrorSeverity.ERROR, UserCategory.COMPATIBILITY, RecoveryAction.UPDATE_APPS),
    // transport
    PEER_UNREACHABLE("peer_unreachable", ErrorDomain.TRANSPORT, true, ErrorSeverity.WARNING, UserCategory.CONNECTION, RecoveryAction.CHECK_CONNECTION),
    WAKE_FAILED("wake_failed", ErrorDomain.TRANSPORT, true, ErrorSeverity.WARNING, UserCategory.CONNECTION, RecoveryAction.CHECK_CONNECTION),
    CONNECTION_TIMEOUT("connection_timeout", ErrorDomain.TRANSPORT, true, ErrorSeverity.WARNING, UserCategory.CONNECTION, RecoveryAction.RETRY),
    CONNECTION_CLOSED("connection_closed", ErrorDomain.TRANSPORT, true, ErrorSeverity.WARNING, UserCategory.CONNECTION, RecoveryAction.RETRY),
    AUTHENTICATION_FAILED("authentication_failed", ErrorDomain.TRANSPORT, false, ErrorSeverity.CRITICAL, UserCategory.SECURITY, RecoveryAction.PAIR_AGAIN),
    REPLAY_REJECTED("replay_rejected", ErrorDomain.TRANSPORT, false, ErrorSeverity.CRITICAL, UserCategory.SECURITY, RecoveryAction.RETRY),
    SESSION_MISMATCH("session_mismatch", ErrorDomain.TRANSPORT, false, ErrorSeverity.CRITICAL, UserCategory.SECURITY, RecoveryAction.RETRY),
    // transfer
    INTEGRITY_FAILED("integrity_failed", ErrorDomain.TRANSFER, false, ErrorSeverity.CRITICAL, UserCategory.SECURITY, RecoveryAction.RETRY),
    IO_FAILED("io_failed", ErrorDomain.TRANSFER, false, ErrorSeverity.ERROR, UserCategory.STORAGE, RecoveryAction.CHECK_STORAGE),
    INTERRUPTED("interrupted", ErrorDomain.TRANSFER, false, ErrorSeverity.WARNING, UserCategory.TRANSFER, RecoveryAction.RETRY),
    CANCELLED("cancelled", ErrorDomain.TRANSFER, false, ErrorSeverity.INFO, UserCategory.CANCELLED, RecoveryAction.NONE),
    DUPLICATE_SUPPRESSED("duplicate_suppressed", ErrorDomain.TRANSFER, false, ErrorSeverity.INFO, UserCategory.TRANSFER, RecoveryAction.NONE),
    // cloud (control plane only)
    CLOUD_UNAVAILABLE("cloud_unavailable", ErrorDomain.CLOUD, true, ErrorSeverity.WARNING, UserCategory.CLOUD, RecoveryAction.CHECK_CONNECTION),
    CLOUD_PERMISSION_DENIED("cloud_permission_denied", ErrorDomain.CLOUD, false, ErrorSeverity.ERROR, UserCategory.CLOUD, RecoveryAction.PAIR_AGAIN),
    CLOUD_REJECTED("cloud_rejected", ErrorDomain.CLOUD, false, ErrorSeverity.ERROR, UserCategory.CLOUD, RecoveryAction.UPDATE_APPS),
    TOKEN_INVALID("token_invalid", ErrorDomain.CLOUD, false, ErrorSeverity.ERROR, UserCategory.CLOUD, RecoveryAction.SIGN_IN),
    REGION_MISMATCH("region_mismatch", ErrorDomain.CLOUD, false, ErrorSeverity.ERROR, UserCategory.CLOUD, RecoveryAction.PAIR_AGAIN),
    // internal
    UNKNOWN("unknown", ErrorDomain.INTERNAL, false, ErrorSeverity.ERROR, UserCategory.TRANSFER, RecoveryAction.RETRY);

    companion object {
        /** Codes renamed before release; decoded to their successor, never written. */
        private val retired = mapOf("transient_disconnect" to CONNECTION_CLOSED)

        fun fromCode(code: String): CrossivaError? = entries.firstOrNull { it.code == code } ?: retired[code]
    }
}

enum class ErrorDomain(val wire: String) {
    TRUST("trust"), POLICY("policy"), CAPABILITY("capability"), TRANSPORT("transport"),
    TRANSFER("transfer"), CLOUD("cloud"), INTERNAL("internal")
}

enum class ErrorSeverity(val wire: String) { INFO("info"), WARNING("warning"), ERROR("error"), CRITICAL("critical") }

/** Safe, user-facing grouping. UI picks copy from this, never from exception text. */
enum class UserCategory(val wire: String) {
    PAIRING("pairing"), SETTINGS("settings"), COMPATIBILITY("compatibility"), CONNECTION("connection"),
    SECURITY("security"), STORAGE("storage"), TRANSFER("transfer"), CANCELLED("cancelled"), CLOUD("cloud")
}

/** What the user can safely do next. */
enum class RecoveryAction(val wire: String) {
    NONE("none"), RETRY("retry"), PAIR_AGAIN("pair_again"), UPDATE_APPS("update_apps"),
    CHECK_CONNECTION("check_connection"), CHANGE_SETTINGS("change_settings"), SEND_SMALLER("send_smaller"),
    CHECK_STORAGE("check_storage"), SIGN_IN("sign_in")
}

/**
 * A domain failure raised by ports and mappers. [detail] is a short code-defined token (for
 * example `setup_timeout`), never exception text, content or identifiers.
 */
class CrossivaException(val error: CrossivaError, val detail: String = error.code) : Exception(detail)
