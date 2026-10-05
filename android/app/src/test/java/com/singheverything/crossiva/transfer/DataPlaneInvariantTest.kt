package com.singheverything.crossiva.transfer

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level guards for the transport architecture: payloads only travel over authenticated
 * TCP v2. Firebase may carry control documents (wake requests), never clipboard/file payloads,
 * and BLE carries no outbound payload.
 */
class DataPlaneInvariantTest {
    private val mainSources: List<File> by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "app/src/main/java").exists() && !File(dir, "src/main/java").exists()) dir = dir.parentFile
        val root = listOf(File(dir, "app/src/main/java"), File(dir, "src/main/java")).first { it.exists() }
        root.walkTopDown().filter { it.extension == "kt" }.toList()
    }

    private fun violations(pattern: Regex) = mainSources.flatMap { file ->
        pattern.findAll(file.readText()).map { "${file.name}: ${it.value.take(120)}" }.toList()
    }

    @Test fun noFirestoreClipboardPayloadWrites() {
        val writes = violations(Regex("""collection\("(clipboardItems|fileTransfers)"\)[\s\S]{0,200}?\.(add|set)\(""", RegexOption.MULTILINE))
        assertTrue("clipboard/file payloads must never be written to Firestore: $writes", writes.isEmpty())
    }

    @Test fun noOutboundBlePayloads() {
        val direct = violations(Regex("""directPayload\s*=\s*(?!null)[A-Za-z_]"""))
        assertTrue("outbound BLE payloads are forbidden: $direct", direct.isEmpty())
    }

    @Test fun wakeRequestsCarryOnlyControlFields() {
        val writer = mainSources.first { it.name == "CrossivaTransfers.kt" }.readText()
        val block = Regex("""collection\("wakeRequests"\)\.add\(hashMapOf\(([\s\S]*?)\)\)""").find(writer)!!.groupValues[1]
        val keys = Regex(""""([A-Za-z]+)" to""").findAll(block).map { it.groupValues[1] }.toSet()
        assertTrue("wake request fields: $keys", keys == setOf("pairingId", "sourceUid", "reason", "timestamp"))
    }

    @Test fun sendersNeverBypassTheCoordinator() {
        // Only the coordinator's wire layer may open authenticated payload streams.
        val callers = mainSources.filter { f ->
            f.name != "CrossivaSender.kt" && f.name != "CrossivaTransfers.kt" &&
                Regex("""CrossivaSender\.(sendText|sendImage|sendFile|sendImageFile|sendFileStream|sendAuthenticated)\(""").containsMatchIn(f.readText())
        }.map { it.name }
        assertTrue("direct sender calls outside the coordinator: $callers", callers.isEmpty())
    }
}
