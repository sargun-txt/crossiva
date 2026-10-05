package com.singheverything.crossiva.domain

/**
 * The only way Crossiva reports to Crashlytics. A report carries a fixed component token, the
 * mapped [CrossivaError] code and the exception's class name, plus the original stack frames
 * (code locations only). Exception messages and causes are dropped, because they can embed
 * clipboard text, OTPs, file names, URIs, paths, IPs, pairing IDs, UIDs, document paths, FCM
 * tokens or key material. No custom keys or user IDs are ever set.
 */
class SanitizedCrashReport(
    val component: String,
    val error: CrossivaError,
    val type: String
) : RuntimeException("component=$component code=${error.code} type=$type")

object CrashReports {
    /** Where sanitized reports go. Replaced in tests; production records them in Crashlytics. */
    @Volatile var sink: (Throwable) -> Unit = { report ->
        runCatching { com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance().recordException(report) }
    }

    /** Builds the sanitized report: safe component token, domain code, type name, code-location frames. */
    fun sanitize(component: String, error: Throwable): SanitizedCrashReport {
        val report = SanitizedCrashReport(SafeValue.reason(component).toString(), CrossivaErrors.from(error),
            SafeValue.reason(CrossivaErrors.detail(error)).toString())
        report.stackTrace = error.stackTrace
        return report
    }

    /** Records a non-fatal: never the exception itself, only its sanitized report. */
    fun record(component: String, error: Throwable) {
        val report = sanitize(component, error)
        CrossivaLog.emit(CrossivaEvent.CRASH_REPORTED, "component" to SafeValue.reason(report.component),
            "code" to SafeValue.of(report.error), "type" to SafeValue.reason(report.type))
        runCatching { sink(report) }
    }

    /**
     * Wraps the current default uncaught-exception handler (installed by Crashlytics) so fatal
     * crash reports also carry only the sanitized report. Idempotent.
     */
    fun installFatalSanitizer() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current is FatalSanitizer) return
        Thread.setDefaultUncaughtExceptionHandler(FatalSanitizer(current))
    }

    internal class FatalSanitizer(private val delegate: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            val report = if (error is SanitizedCrashReport) error else sanitize("uncaught", error)
            delegate?.uncaughtException(thread, report)
        }
    }
}
