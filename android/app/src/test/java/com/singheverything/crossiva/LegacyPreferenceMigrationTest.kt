package com.singheverything.crossiva

import org.junit.Assert.*
import org.junit.Test

class LegacyPreferenceMigrationTest {
    private class Memory(values: Map<String, Any?> = emptyMap()) : LegacyPreferenceMigration.Store {
        var data = values; var failWrite = false; var corruptWrite = false; var failClear = false
        override fun snapshot() = data
        override fun write(values: Map<String, Any?>): Boolean {
            if (failWrite) return false
            data = if (corruptWrite) emptyMap() else values.toMap()
            return true
        }
        override fun clear(): Boolean { if (failClear) return false; data = emptyMap(); return true }
    }
    private val fixture = mapOf("encryption_key" to "01".repeat(32), "pairing_id" to "synthetic-pair", "is_paired" to true,
        "paired_device_name" to "Synthetic Mac", "region" to "CA", "mac_local_port" to 63444)
    @Test fun oldPairingMigratesAndRemainsPaired() {
        val old = Memory(fixture); val current = Memory()
        assertEquals(LegacyPreferenceMigration.Result.MIGRATED, LegacyPreferenceMigration.migrate(old, current))
        assertEquals(fixture, current.data); assertTrue(old.data.isEmpty())
        assertEquals(LegacyPreferenceMigration.Result.EMPTY, LegacyPreferenceMigration.migrate(old, current))
    }
    @Test fun failedWriteNeverDeletesLegacyPairing() {
        val old = Memory(fixture); val current = Memory().apply { failWrite = true }
        assertEquals(LegacyPreferenceMigration.Result.WRITE_FAILED, LegacyPreferenceMigration.migrate(old, current))
        assertEquals(fixture, old.data)
    }
    @Test fun failedReadbackNeverDeletesLegacyPairing() {
        val old = Memory(fixture); val current = Memory().apply { corruptWrite = true }
        assertEquals(LegacyPreferenceMigration.Result.VERIFY_FAILED, LegacyPreferenceMigration.migrate(old, current))
        assertEquals(fixture, old.data)
    }
    @Test fun crashAfterWriteRetriesWithoutTrustReset() {
        val old = Memory(fixture).apply { failClear = true }; val current = Memory()
        assertEquals(LegacyPreferenceMigration.Result.CLEANUP_PENDING, LegacyPreferenceMigration.migrate(old, current))
        old.failClear = false
        assertEquals(LegacyPreferenceMigration.Result.MIGRATED, LegacyPreferenceMigration.migrate(old, current))
        assertEquals(fixture, current.data)
    }
    @Test fun conflictingCurrentPairingIsNeverOverwritten() {
        val old = Memory(fixture); val newer = fixture + ("encryption_key" to "02".repeat(32)); val current = Memory(newer)
        assertEquals(LegacyPreferenceMigration.Result.CONFLICT, LegacyPreferenceMigration.migrate(old, current))
        assertEquals(newer, current.data); assertEquals(fixture, old.data)
    }
    @Test fun invalidOrIncompletePairingIsRetainedAndNotImported() {
        for (values in listOf(fixture + ("encryption_key" to "invalid"), fixture - "encryption_key", fixture - "pairing_id")) {
            val old = Memory(values); val current = Memory()
            assertEquals(LegacyPreferenceMigration.Result.INVALID, LegacyPreferenceMigration.migrate(old, current))
            assertTrue(current.data.isEmpty()); assertEquals(values, old.data)
        }
    }
    @Test fun historyAndSettingsPreserveUnknownSupportedKeys() {
        val values = mapOf("history_list" to "[]", "custom" to setOf("safe-setting"), "other" to 3L)
        val current = Memory()
        assertEquals(LegacyPreferenceMigration.Result.MIGRATED, LegacyPreferenceMigration.migrate(Memory(values), current))
        assertEquals(values, current.data)
    }
}
