package com.singheverything.crossiva

import android.util.Log
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object OTPSourceTrace {
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val startedAt = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime() +
        android.os.Process.getStartElapsedRealtime()
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun fingerprint(value: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    fun candidate(id: String?, source: String, timestamp: Long, timestampSource: String,
                  title: String, body: String, content: String, decision: String) {
        if (!Log.isLoggable("CrossivaOTP", Log.DEBUG)) return
        val matches = Regex("""\b\d{4,8}\b|\b\d{3}[\s-]\d{3}\b""").findAll(content).toList()
        Log.d("CrossivaOTP", "stage=candidate source=android-live-notification-or-SMS sourceApp=$source " +
            "identity=${id?.let { hash(it) } ?: "unavailable"} creationTime=unavailable modificationTime=unavailable " +
            "timestamp=$timestamp timestampSource=$timestampSource ageSeconds=${(System.currentTimeMillis()-timestamp)/1000.0} " +
            "predatesStartup=${timestamp < startedAt} titleLength=${title.length} bodyLength=${body.length} " +
            "otpMatchCount=${matches.size} otpFingerprints=${matches.map { fingerprint(it.value) }} decision=$decision")
    }
    fun extracted(source: String, otp: String) {
        if (Log.isLoggable("CrossivaOTP", Log.DEBUG))
            Log.d("CrossivaOTP", "stage=extracted source=$source otpFingerprint=${fingerprint(otp)} length=${otp.length}")
    }
    fun upload(document: String?, encoded: String) {
        if (Log.isLoggable("CrossivaOTP", Log.DEBUG))
            Log.d("CrossivaOTP", "stage=firestore-upload document=${document ?: "pending"} payloadFingerprint=${hash(encoded)}")
    }
}
