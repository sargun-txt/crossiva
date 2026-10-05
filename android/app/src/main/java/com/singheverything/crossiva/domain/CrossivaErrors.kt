package com.singheverything.crossiva.domain

import com.google.firebase.FirebaseException
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.FirebaseTooManyRequestsException
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.firestore.FirebaseFirestoreException
import com.singheverything.crossiva.BleControlProtocol
import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TcpSetupVerification
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import javax.crypto.AEADBadTagException

/** A Firebase project/region that does not match the pairing's region. Carries no identifiers. */
class CloudRegionException(val condition: Condition) : IllegalStateException(condition.name) {
    enum class Condition {
        PROJECT_MISMATCH, UNKNOWN_REGION, REGION_CHANGED, WRONG_APP, ISSUER_MISMATCH, MISSING_CONFIG, CLIENT_MISMATCH
    }
}

/**
 * Maps low-level errors (sockets, POSIX, files, crypto, TCP v2 frames, BLE v2 envelopes, setup
 * verification, Firestore, Firebase Auth, FCM, region checks) into [CrossivaError]. The tables
 * mirror `protocol/crossiva-errors-v1.json` `mappings`. Exception messages are inspected only for
 * platform error names (errno, FCM codes) and are never logged or surfaced.
 */
object CrossivaErrors {

    fun from(t: Throwable): CrossivaError = when (t) {
        is CrossivaException -> t.error
        is java.util.concurrent.CancellationException -> CrossivaError.CANCELLED
        is TcpFrameProtocol.FrameException -> frame(t.reason)
        is BleControlProtocol.BleException -> ble(t.reason)
        is CloudRegionException -> region(t.condition)
        is FirebaseFirestoreException -> firestore(t.code.name) ?: CrossivaError.CLOUD_UNAVAILABLE
        is FirebaseNetworkException, is FirebaseTooManyRequestsException -> CrossivaError.CLOUD_UNAVAILABLE
        is FirebaseAuthException -> firebaseAuth(t.errorCode)
        is FirebaseException -> CrossivaError.CLOUD_UNAVAILABLE
        is AEADBadTagException -> CrossivaError.INTEGRITY_FAILED
        is InvalidKeyException, is GeneralSecurityException -> CrossivaError.KEY_UNAVAILABLE
        is SocketTimeoutException -> CrossivaError.CONNECTION_TIMEOUT
        is ConnectException, is NoRouteToHostException, is PortUnreachableException, is UnknownHostException ->
            posixIn(t.message) ?: CrossivaError.PEER_UNREACHABLE
        is SocketException -> posixIn(t.message) ?: CrossivaError.CONNECTION_CLOSED
        is EOFException -> CrossivaError.CONNECTION_CLOSED
        is FileNotFoundException, is NoSuchFileException, is AccessDeniedException,
        is FileAlreadyExistsException -> CrossivaError.IO_FAILED
        // FCM token APIs report failures as IOException("SERVICE_NOT_AVAILABLE") and similar.
        is IOException -> fcmClient(t.message) ?: posixIn(t.message) ?: CrossivaError.CONNECTION_CLOSED
        is SecurityException -> CrossivaError.IO_FAILED
        else -> CrossivaError.UNKNOWN
    }

    /** Safe detail token for journals and events: the exception's simple class name only. */
    fun detail(t: Throwable): String = (t as? CrossivaException)?.detail ?: t.javaClass.simpleName.ifEmpty { "error" }

    /** TCP v2 codec failures. On the sender a short/long source is a local read error. */
    fun frame(reason: TcpFrameProtocol.Reason, sender: Boolean = false): CrossivaError = when (reason) {
        TcpFrameProtocol.Reason.LEGACY_PROTOCOL, TcpFrameProtocol.Reason.BAD_MAGIC,
        TcpFrameProtocol.Reason.MALFORMED_HEADER, TcpFrameProtocol.Reason.UNSUPPORTED_VERSION,
        TcpFrameProtocol.Reason.UNKNOWN_TYPE, TcpFrameProtocol.Reason.BAD_RESERVED,
        TcpFrameProtocol.Reason.INVALID_TOTAL_SIZE, TcpFrameProtocol.Reason.INVALID_CHUNK_SIZE,
        TcpFrameProtocol.Reason.INVALID_NAME_LENGTH, TcpFrameProtocol.Reason.INVALID_SESSION_ID,
        TcpFrameProtocol.Reason.INVALID_CONTROL_FRAME -> CrossivaError.PROTOCOL_INCOMPATIBLE
        TcpFrameProtocol.Reason.BAD_MAC, TcpFrameProtocol.Reason.WRONG_DIRECTION,
        TcpFrameProtocol.Reason.STALE_TIMESTAMP, TcpFrameProtocol.Reason.BAD_KEY -> CrossivaError.AUTHENTICATION_FAILED
        TcpFrameProtocol.Reason.WRONG_SETUP_SESSION -> CrossivaError.SESSION_MISMATCH
        TcpFrameProtocol.Reason.REPLAYED -> CrossivaError.REPLAY_REJECTED
        TcpFrameProtocol.Reason.CHUNK_LENGTH_MISMATCH, TcpFrameProtocol.Reason.CHUNK_INDEX_OUT_OF_RANGE,
        TcpFrameProtocol.Reason.CHUNK_AUTHENTICATION_FAILED -> CrossivaError.INTEGRITY_FAILED
        TcpFrameProtocol.Reason.SOURCE_SIZE_MISMATCH -> if (sender) CrossivaError.IO_FAILED else CrossivaError.INTEGRITY_FAILED
        TcpFrameProtocol.Reason.INCOMPLETE -> CrossivaError.INTERRUPTED
    }

    /** BLE v2 (CLB2) envelope rejections. BLE is control plane only; these never carry payload. */
    fun ble(reason: BleControlProtocol.Reason): CrossivaError = when (reason) {
        BleControlProtocol.Reason.BAD_MAGIC, BleControlProtocol.Reason.UNSUPPORTED_VERSION,
        BleControlProtocol.Reason.MALFORMED_ENVELOPE, BleControlProtocol.Reason.UNKNOWN_TYPE,
        BleControlProtocol.Reason.BAD_RESERVED, BleControlProtocol.Reason.INVALID_LENGTH,
        BleControlProtocol.Reason.INVALID_MESSAGE_ID, BleControlProtocol.Reason.MALFORMED_PAYLOAD,
        BleControlProtocol.Reason.UNEXPECTED_FIELD, BleControlProtocol.Reason.MISSING_FIELD,
        BleControlProtocol.Reason.INVALID_VALUE, BleControlProtocol.Reason.UNEXPECTED_TYPE -> CrossivaError.PROTOCOL_INCOMPATIBLE
        BleControlProtocol.Reason.WRONG_DIRECTION, BleControlProtocol.Reason.BAD_MAC,
        BleControlProtocol.Reason.STALE_TIMESTAMP -> CrossivaError.AUTHENTICATION_FAILED
        BleControlProtocol.Reason.REPLAYED -> CrossivaError.REPLAY_REJECTED
        BleControlProtocol.Reason.NOT_PAIRED -> CrossivaError.PEER_UNTRUSTED
    }

    /** Authenticated setup_probe/setup_ack outcome; null when verified. */
    fun setup(result: TcpSetupVerification.Result): CrossivaError? = when (result) {
        TcpSetupVerification.Result.VERIFIED -> null
        TcpSetupVerification.Result.UNREACHABLE -> CrossivaError.PEER_UNREACHABLE
        TcpSetupVerification.Result.UNVERIFIED -> CrossivaError.AUTHENTICATION_FAILED
        TcpSetupVerification.Result.INCOMPATIBLE -> CrossivaError.PROTOCOL_INCOMPATIBLE
    }

    private val posixTable = mapOf(
        "ECONNREFUSED" to CrossivaError.PEER_UNREACHABLE, "EHOSTUNREACH" to CrossivaError.PEER_UNREACHABLE,
        "ENETUNREACH" to CrossivaError.PEER_UNREACHABLE, "EHOSTDOWN" to CrossivaError.PEER_UNREACHABLE,
        "ENETDOWN" to CrossivaError.PEER_UNREACHABLE, "EADDRNOTAVAIL" to CrossivaError.PEER_UNREACHABLE,
        "ETIMEDOUT" to CrossivaError.CONNECTION_TIMEOUT,
        "ECONNRESET" to CrossivaError.CONNECTION_CLOSED, "EPIPE" to CrossivaError.CONNECTION_CLOSED,
        "ENOTCONN" to CrossivaError.CONNECTION_CLOSED, "ECONNABORTED" to CrossivaError.CONNECTION_CLOSED,
        "ECANCELED" to CrossivaError.CANCELLED,
        "ENOSPC" to CrossivaError.IO_FAILED, "EDQUOT" to CrossivaError.IO_FAILED, "EACCES" to CrossivaError.IO_FAILED,
        "EPERM" to CrossivaError.IO_FAILED, "EROFS" to CrossivaError.IO_FAILED, "EIO" to CrossivaError.IO_FAILED,
        "ENOENT" to CrossivaError.IO_FAILED, "EEXIST" to CrossivaError.IO_FAILED, "EFBIG" to CrossivaError.IO_FAILED
    )

    fun posix(name: String): CrossivaError? = posixTable[name]

    /** Android's libcore reports errno names inside messages, e.g. "recvfrom failed: ECONNRESET (...)". */
    private fun posixIn(message: String?): CrossivaError? =
        message?.let { m -> Regex("""\bE[A-Z]{2,14}\b""").findAll(m).firstNotNullOfOrNull { posixTable[it.value] } }

    /** Firestore status codes (gRPC names); null for OK. */
    fun firestore(name: String): CrossivaError? = when (name) {
        "OK" -> null
        "CANCELLED" -> CrossivaError.CANCELLED
        "PERMISSION_DENIED" -> CrossivaError.CLOUD_PERMISSION_DENIED
        "UNAUTHENTICATED" -> CrossivaError.TOKEN_INVALID
        "INVALID_ARGUMENT", "NOT_FOUND", "ALREADY_EXISTS", "FAILED_PRECONDITION", "OUT_OF_RANGE",
        "UNIMPLEMENTED" -> CrossivaError.CLOUD_REJECTED
        else -> CrossivaError.CLOUD_UNAVAILABLE // UNKNOWN, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, ABORTED, INTERNAL, UNAVAILABLE, DATA_LOSS
    }

    /** Firebase Auth error codes (Android `ERROR_*` strings). Any other auth failure is an unusable identity. */
    fun firebaseAuth(errorCode: String): CrossivaError = when (errorCode) {
        "ERROR_NETWORK_REQUEST_FAILED", "ERROR_TOO_MANY_REQUESTS", "ERROR_INTERNAL_ERROR" -> CrossivaError.CLOUD_UNAVAILABLE
        "ERROR_APP_NOT_AUTHORIZED", "ERROR_INVALID_API_KEY" -> CrossivaError.REGION_MISMATCH
        else -> CrossivaError.TOKEN_INVALID // USER_TOKEN_EXPIRED, INVALID_USER_TOKEN, USER_DISABLED, USER_NOT_FOUND, …
    }

    /** FCM client token failures (FirebaseMessaging reports these as IOException messages). */
    fun fcmClient(message: String?): CrossivaError? = when (message?.trim()) {
        "SERVICE_NOT_AVAILABLE", "INTERNAL_SERVER_ERROR", "TOO_MANY_REGISTRATIONS", "MISSING_INSTANCEID_SERVICE",
        "PHONE_REGISTRATION_ERROR" -> CrossivaError.CLOUD_UNAVAILABLE
        "AUTHENTICATION_FAILED" -> CrossivaError.TOKEN_INVALID
        "INVALID_SENDER" -> CrossivaError.REGION_MISMATCH
        else -> null
    }

    fun region(condition: CloudRegionException.Condition): CrossivaError = CrossivaError.REGION_MISMATCH
}
