package com.singheverything.crossiva.domain

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Crashlytics sanitization and BLE/diagnostic log privacy. */
class DiagnosticsPrivacyTest {
    private val secrets = listOf("SECRET-CLIPBOARD text", "482913", "Tax-Return-2025.pdf", "/storage/emulated/0/Download/x.pdf",
        "content://media/external/file/42", "192.168.1.44", "pairing-7f3a9c", "uid-Q2xpcHN5bmM", "pairings/pairing-7f3a9c",
        "APA91bHun4MxP5", "a1b2c3d4e5f60718", "AA:BB:CC:DD:EE:FF", "Pixel of Alice")
    private val reports = mutableListOf<Throwable>()
    private var previous: (Throwable) -> Unit = {}
    private val events = mutableListOf<String>()
    private var previousLog: (String) -> Unit = {}

    @Before fun capture() {
        previous = CrashReports.sink; CrashReports.sink = { reports += it }
        previousLog = CrossivaLog.sink; CrossivaLog.sink = { events += it }
    }
    @After fun restore() { CrashReports.sink = previous; CrossivaLog.sink = previousLog }

    private fun rendered(t: Throwable): String = buildString {
        var cur: Throwable? = t
        while (cur != null) { append(cur.toString()).append(' ').append(cur.message).append(' '); cur = cur.cause }
        t.suppressed.forEach { append(it.toString()) }
    }

    @Test fun crashReportsCarryOnlyComponentCodeAndType() {
        val leaky = IOException(secrets.joinToString(" "), FileNotFoundException(secrets[3]))
        CrashReports.record("tcp_receiver", leaky)
        CrashReports.record(secrets[0], RuntimeException(secrets[1]))
        CrashReports.record("wake", SecurityException(secrets[4]))
        assertEquals(3, reports.size)
        for (report in reports) {
            assertTrue(report is SanitizedCrashReport)
            assertNull("no cause chain", report.cause)
            val text = rendered(report)
            for (s in secrets) assertFalse("crash report leaked $s: $text", text.contains(s))
        }
        val first = reports[0] as SanitizedCrashReport
        assertEquals("component=tcp_receiver code=connection_closed type=IOException", first.message)
        assertEquals("redacted", (reports[1] as SanitizedCrashReport).component)
        assertEquals(CrossivaError.IO_FAILED, (reports[2] as SanitizedCrashReport).error)
        // Stack frames (code locations) are kept for debugging; they never contain data.
        assertTrue(first.stackTrace.isNotEmpty())
        assertEquals(leaky.stackTrace.toList(), first.stackTrace.toList())
        for (line in events) for (s in secrets) assertFalse(line, line.contains(s))
        assertTrue(events.any { it.startsWith("CRASH_REPORTED component=tcp_receiver code=connection_closed") })
    }

    @Test fun fatalCrashesAreSanitizedBeforeCrashlyticsSeesThem() {
        val seen = mutableListOf<Throwable>()
        val handler = CrashReports.FatalSanitizer { _, e -> seen += e }
        handler.uncaughtException(Thread.currentThread(), IllegalStateException(secrets.joinToString(" ")))
        val report = seen.single() as SanitizedCrashReport
        assertEquals("component=uncaught code=unknown type=IllegalStateException", report.message)
        for (s in secrets) assertFalse(rendered(report).contains(s))
        val already = SanitizedCrashReport("x", CrossivaError.UNKNOWN, "T")
        handler.uncaughtException(Thread.currentThread(), already)
        assertSame(already, seen.last())
        CrashReports.FatalSanitizer(null).uncaughtException(Thread.currentThread(), RuntimeException("x")) // no delegate: no crash
    }

    // ── Source guards ─────────────────────────────────────────────────────────

    private val mainSources: List<File> by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "app/src/main/java").exists()) dir = dir.parentFile
        File(dir, "app/src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
    }

    @Test fun crashlyticsIsReachedOnlyThroughTheSanitizer() {
        val direct = mainSources.filter { it.name != "CrashReports.kt" && it.readText().contains("FirebaseCrashlytics") }.map { it.name }
        assertTrue("direct Crashlytics use: $direct", direct.isEmpty())
        for (f in mainSources) for (api in listOf("setCustomKey", "setUserId", "setCustomKeys", ".log("))
            if (f.name == "CrashReports.kt") assertFalse("${f.name}: $api", f.readText().contains(api))
        assertTrue(mainSources.single { it.name == "CrossivaApp.kt" }.readText().contains("CrashReports.installFatalSanitizer()"))
    }

    @Test fun localLogsNeverCarryRawExceptions() {
        // A Throwable argument prints its message and causes; only the class name may be logged.
        val call = Regex("""Log\.[dievw]\(([^()]|\([^()]*\))*,\s*(e|it|error|exception|t|ex|throwable|cause)\s*\)""")
        val offenders = mainSources.flatMap { f -> call.findAll(f.readText()).map { "${f.name}: ${it.value.take(80)}" }.toList() }
        assertTrue("raw exceptions in logs: $offenders", offenders.isEmpty())
    }

    @Test fun bleAndEndpointLogsNeverPrintNamesAddressesOrIps() {
        val call = Regex("""Log\.[dievw]\(([^\n]*)""")
        val interpolation = Regex("""\$\{([^}]*)}|\$([A-Za-z_][A-Za-z0-9_]*)""")
        val forbidden = Regex("""(?i)(^|[^a-z])(name|devicename|address|macaddress|localname|ip|macip|resolvedmacip|resolvedip|pairingid|uid)$""")
        val leaks = mainSources.flatMap { f ->
            call.findAll(f.readText()).flatMap { c ->
                interpolation.findAll(c.groupValues[1]).map { (it.groupValues[1].ifEmpty { it.groupValues[2] }).trim() }
                    .filter { expr -> forbidden.containsMatchIn(expr.substringAfterLast('.').substringBefore('(')) || forbidden.containsMatchIn(expr) }
                    .filterNot { it.endsWith(".isNotEmpty()") || it.endsWith("!= null") || it.endsWith(".size") || it.endsWith(".length") }
                    .map { "${f.name}: $it" }
            }.toList()
        }
        assertTrue("identifiers in logs: $leaks", leaks.isEmpty())
    }
}
