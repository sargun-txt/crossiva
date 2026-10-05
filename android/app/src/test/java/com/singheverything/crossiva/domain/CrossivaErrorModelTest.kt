package com.singheverything.crossiva.domain

import com.singheverything.crossiva.BleControlProtocol
import com.singheverything.crossiva.TcpFrameProtocol
import com.singheverything.crossiva.TcpSetupVerification
import com.singheverything.crossiva.transfer.AndroidTransferWire
import com.singheverything.crossiva.transfer.RetryPolicy
import com.singheverything.crossiva.transfer.TransferJournal
import com.singheverything.crossiva.transfer.TransferRecord
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.security.InvalidKeyException
import javax.crypto.AEADBadTagException

/** Asserts the Kotlin domain error model and every low-level mapping against the shared fixture. */
class CrossivaErrorModelTest {
    private val fx: JSONObject by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "protocol/crossiva-errors-v1.json").exists()) dir = dir.parentFile
        JSONObject(File(requireNotNull(dir), "protocol/crossiva-errors-v1.json").readText())
    }
    private val mappings get() = fx.getJSONObject("mappings")
    private fun table(name: String): Map<String, String?> = mappings.getJSONObject(name).let { o ->
        o.keys().asSequence().associateWith { k -> if (o.isNull(k)) null else o.getString(k) }
    }
    private fun camel(enumName: String) = enumName.lowercase().split('_')
        .let { w -> w.first() + w.drop(1).joinToString("") { it.replaceFirstChar(Char::uppercaseChar) } }
    private fun code(name: String) = requireNotNull(CrossivaError.fromCode(name)) { "unknown code $name" }

    @Test fun everyCodeAndAttributeMatchesTheFixture() {
        val errors = fx.getJSONObject("errors")
        assertEquals(errors.keys().asSequence().toSet(), CrossivaError.entries.map { it.code }.toSet())
        for (e in CrossivaError.entries) {
            val o = errors.getJSONObject(e.code)
            assertEquals(e.code, o.getString("domain"), e.domain.wire)
            assertEquals(e.code, o.getBoolean("retryable"), e.retryable)
            assertEquals(e.code, o.getString("severity"), e.severity.wire)
            assertEquals(e.code, o.getString("category"), e.category.wire)
            assertEquals(e.code, o.getString("recovery"), e.recovery.wire)
        }
    }

    @Test fun attributeVocabulariesMatch() {
        fun list(name: String) = fx.getJSONArray(name).let { a -> (0 until a.length()).map(a::getString).toSet() }
        assertEquals(list("domains"), ErrorDomain.entries.map { it.wire }.toSet())
        assertEquals(list("severities"), ErrorSeverity.entries.map { it.wire }.toSet())
        assertEquals(list("categories"), UserCategory.entries.map { it.wire }.toSet())
        assertEquals(list("recoveries"), RecoveryAction.entries.map { it.wire }.toSet())
    }

    @Test fun codesAreStableLowerSnakeCaseAndUnique() {
        val codes = CrossivaError.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        codes.forEach { assertTrue(it, Regex("^[a-z]+(_[a-z]+)*$").matches(it)) }
    }

    @Test fun retiredCodesDecodeToTheirSuccessorButAreNeverWritten() {
        val retired = fx.getJSONObject("retiredCodes").let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
        for ((old, successor) in retired) {
            assertEquals(code(successor), CrossivaError.fromCode(old))
            assertTrue(CrossivaError.entries.none { it.code == old })
        }
        // A journal row written before the rename is read back as its successor.
        val record = TransferJournal.decode(TransferJournal.encode(listOf(sampleRecord())).replace("\"io_failed\"", "\"transient_disconnect\""))
        assertEquals(CrossivaError.CONNECTION_CLOSED, record.single().failureCode)
    }

    private fun sampleRecord() = TransferRecord("0f0e0d0c-aaaa-bbbb-cccc-000000000001", "00ff",
        com.singheverything.crossiva.transfer.TransferDirection.OUTBOUND, com.singheverything.crossiva.transfer.ContentKind.TEXT,
        3, com.singheverything.crossiva.transfer.DataTransport.NONE, com.singheverything.crossiva.transfer.TransferState.FAILED,
        1, 2, failureCode = CrossivaError.IO_FAILED)

    @Test fun journalFailureCodesExcludeNonFailures() {
        val a = fx.getJSONArray("journalFailureCodes")
        val journal = (0 until a.length()).map(a::getString).toSet()
        assertFalse(CrossivaError.DUPLICATE_SUPPRESSED.code in journal)
        assertEquals(CrossivaError.entries.map { it.code }.toSet() - CrossivaError.DUPLICATE_SUPPRESSED.code, journal)
    }

    @Test fun retryabilityClassificationIsExact() {
        val expected = setOf(CrossivaError.NOT_NEGOTIATED, CrossivaError.PEER_UNREACHABLE, CrossivaError.WAKE_FAILED,
            CrossivaError.CONNECTION_TIMEOUT, CrossivaError.CONNECTION_CLOSED, CrossivaError.CLOUD_UNAVAILABLE)
        assertEquals(expected, CrossivaError.entries.filter { it.retryable }.toSet())
        val policy = RetryPolicy()
        for (e in CrossivaError.entries) {
            assertEquals(e.code, e.retryable, policy.shouldRetry(e, 1, payloadStarted = false))
            assertFalse("never retried once payload started: ${e.code}", policy.shouldRetry(e, 1, payloadStarted = true))
            assertFalse("bounded: ${e.code}", policy.shouldRetry(e, policy.maxAttempts, payloadStarted = false))
        }
        // Security failures are never retryable.
        CrossivaError.entries.filter { it.category == UserCategory.SECURITY || it.severity == ErrorSeverity.CRITICAL }
            .forEach { assertFalse(it.code, it.retryable) }
    }

    @Test fun everyCodeHasSafeUserCopy() {
        val copies = CrossivaError.entries.associateWith { CrossivaErrorCopy.message(it) }
        copies.forEach { (e, text) ->
            assertTrue(e.code, text.isNotBlank())
            assertFalse("copy must not expose a machine code: ${e.code}", text.contains("_"))
            assertFalse("copy must not expose exception text", text.contains("Exception"))
        }
        assertEquals("Transfer failed", CrossivaErrorCopy.message(null))
    }

    @Test fun tcpFrameReasonsMapPerFixture() {
        val frame = table("frame")
        assertEquals(frame.keys, TcpFrameProtocol.Reason.entries.map { camel(it.name) }.toSet())
        val overrides = table("frameSenderOverrides")
        for (reason in TcpFrameProtocol.Reason.entries) {
            val key = camel(reason.name)
            assertEquals(key, code(frame.getValue(key)!!), CrossivaErrors.frame(reason))
            assertEquals(key, code(frame.getValue(key)!!), CrossivaErrors.from(TcpFrameProtocol.FrameException(reason)))
            assertEquals("sender $key", code((overrides[key] ?: frame[key])!!), CrossivaErrors.frame(reason, sender = true))
            assertEquals("wire $key", code((overrides[key] ?: frame[key])!!),
                AndroidTransferWire.mapFailure(TcpFrameProtocol.FrameException(reason)).error)
        }
    }

    @Test fun bleEnvelopeReasonsMapPerFixture() {
        val ble = table("ble")
        assertEquals(ble.keys, BleControlProtocol.Reason.entries.map { camel(it.name) }.toSet())
        for (reason in BleControlProtocol.Reason.entries) {
            val expected = code(ble.getValue(camel(reason.name))!!)
            assertEquals(reason.name, expected, CrossivaErrors.ble(reason))
            assertEquals(reason.name, expected, CrossivaErrors.from(BleControlProtocol.BleException(reason)))
        }
    }

    @Test fun setupOutcomesMapPerFixture() {
        val setup = table("setupOutcome")
        for (result in TcpSetupVerification.Result.entries) {
            val expected = setup[camel(result.name)]?.let(::code)
            assertEquals(result.name, expected, CrossivaErrors.setup(result))
        }
    }

    @Test fun posixErrnoNamesMapPerFixture() {
        for ((errno, expected) in table("posix")) {
            assertEquals(errno, code(expected!!), CrossivaErrors.posix(errno))
            // libcore embeds errno names in socket messages.
            assertEquals(errno, code(expected), CrossivaErrors.from(SocketException("recvfrom failed: $errno (detail)")))
        }
    }

    @Test fun socketConditionsMapPerFixture() {
        val native = mapOf(
            "refused" to ConnectException("failed to connect: ECONNREFUSED (Connection refused)"),
            "noRoute" to NoRouteToHostException("Host unreachable"),
            "unknownHost" to UnknownHostException("host"),
            "timeout" to SocketTimeoutException("connect timed out"),
            "reset" to SocketException("Connection reset"),
            "endOfStream" to EOFException(),
            "closed" to SocketException("Socket closed"),
            "cancelled" to kotlinx.coroutines.CancellationException("cancelled"))
        val socket = table("socket")
        assertEquals(socket.keys, native.keys)
        for ((condition, t) in native) assertEquals(condition, code(socket.getValue(condition)!!), CrossivaErrors.from(t))
    }

    @Test fun fileConditionsMapPerFixture() {
        val native = mapOf(
            "notFound" to FileNotFoundException("/private/secret.pdf (No such file or directory)"),
            "permissionDenied" to AccessDeniedException("/private/secret.pdf"),
            "noSpace" to IOException("write failed: ENOSPC (No space left on device)"),
            "readOnly" to IOException("open failed: EROFS (Read-only file system)"),
            "exists" to FileAlreadyExistsException("/private/secret.pdf"),
            "securityDenied" to SecurityException("Permission Denial: reading content://x"))
        val file = table("file")
        assertEquals(file.keys, native.keys)
        for ((condition, t) in native) assertEquals(condition, code(file.getValue(condition)!!), CrossivaErrors.from(t))
        assertEquals(CrossivaError.IO_FAILED, CrossivaErrors.from(NoSuchFileException("x")))
    }

    @Test fun cryptoConditionsMapPerFixture() {
        val crypto = table("crypto")
        assertEquals(code(crypto.getValue("badTag")!!), CrossivaErrors.from(AEADBadTagException("tag")))
        assertEquals(code(crypto.getValue("invalidKey")!!), CrossivaErrors.from(InvalidKeyException("k")))
        assertEquals(code(crypto.getValue("malformedKey")!!), AndroidTransferWire.mapFailure(IllegalArgumentException("hex")).error)
    }

    @Test fun firestoreStatusCodesMapPerFixture() {
        // Firebase exception types cannot be constructed on the JVM test runtime (their constructors
        // call Android stubs); CrossivaErrors.from routes FirebaseFirestoreException.code.name here.
        val firestore = table("firestore")
        val grpc = mappings.getJSONObject("firestoreGrpcNumbers").let { o -> o.keys().asSequence().map(o::getString).toSet() }
        assertEquals(grpc + "OK", firestore.keys)
        for ((name, expected) in firestore) assertEquals(name, expected?.let(::code), CrossivaErrors.firestore(name))
        assertEquals(CrossivaError.CLOUD_UNAVAILABLE, CrossivaErrors.firestore("SOME_FUTURE_CODE"))
    }

    @Test fun firebaseAuthConditionsMapPerFixture() {
        val android = mapOf(
            "network" to "ERROR_NETWORK_REQUEST_FAILED", "tooManyRequests" to "ERROR_TOO_MANY_REQUESTS",
            "internal" to "ERROR_INTERNAL_ERROR", "userTokenExpired" to "ERROR_USER_TOKEN_EXPIRED",
            "invalidUserToken" to "ERROR_INVALID_USER_TOKEN", "userDisabled" to "ERROR_USER_DISABLED",
            "userNotFound" to "ERROR_USER_NOT_FOUND", "appNotAuthorized" to "ERROR_APP_NOT_AUTHORIZED",
            "invalidApiKey" to "ERROR_INVALID_API_KEY")
        val auth = table("firebaseAuth")
        assertEquals(auth.keys, android.keys)
        for ((condition, errorCode) in android) assertEquals(condition, code(auth.getValue(condition)!!), CrossivaErrors.firebaseAuth(errorCode))
    }

    @Test fun firebaseExceptionTypesAreRoutedBeforeGenericFallbacks() {
        // Source order matters: Firestore/Auth/Network before the generic FirebaseException branch.
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "app/src/main/java").exists()) dir = dir.parentFile
        val src = File(dir, "app/src/main/java/com/singheverything/crossiva/domain/CrossivaErrors.kt").readText()
        val order = listOf("is FirebaseFirestoreException ->", "is FirebaseNetworkException", "is FirebaseAuthException ->", "is FirebaseException ->")
            .map { src.indexOf(it) }
        assertTrue(order.toString(), order.all { it > 0 } && order == order.sorted())
        assertTrue(src.contains("firestore(t.code.name)"))
        assertTrue(src.contains("firebaseAuth(t.errorCode)"))
    }

    @Test fun fcmClientErrorsMapPerFixture() {
        for ((message, expected) in table("fcmClient")) {
            assertEquals(message, code(expected!!), CrossivaErrors.fcmClient(message))
            assertEquals(message, code(expected), CrossivaErrors.from(IOException(message)))
        }
    }

    @Test fun regionConditionsMapPerFixture() {
        val region = table("region")
        assertEquals(region.keys, CloudRegionException.Condition.entries.map { camel(it.name) }.toSet())
        for (c in CloudRegionException.Condition.entries)
            assertEquals(c.name, code(region.getValue(camel(c.name))!!), CrossivaErrors.from(CloudRegionException(c)))
    }

    @Test fun domainExceptionsPassThroughAndUnknownsAreContained() {
        for (e in CrossivaError.entries) assertEquals(e, CrossivaErrors.from(CrossivaException(e, "detail")))
        assertEquals(CrossivaError.UNKNOWN, CrossivaErrors.from(RuntimeException("SECRET clipboard text")))
        assertEquals(CrossivaError.CONNECTION_CLOSED, CrossivaErrors.from(IOException("Broken stream")))
        // The detail token is the class name only, never the message.
        assertEquals("RuntimeException", CrossivaErrors.detail(RuntimeException("SECRET clipboard text")))
        assertNotNull(CrossivaErrors.detail(object : Exception("x") {}))
    }
}
