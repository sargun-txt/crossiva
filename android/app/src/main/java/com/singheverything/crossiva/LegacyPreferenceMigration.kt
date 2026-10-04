package com.singheverything.crossiva

import android.content.SharedPreferences

/** Legacy identities exist only to import accessible stores from an earlier installation. */
internal object LegacyPreferenceMigration {
    const val ENCRYPTED_STORE = "clipsync_prefs_secure"
    const val PLAIN_STORE = "clipsync_prefs"
    const val HISTORY_STORE = "clipsync_history"

    interface Store {
        fun snapshot(): Map<String, Any?>
        fun write(values: Map<String, Any?>): Boolean
        fun clear(): Boolean
    }
    enum class Result { EMPTY, MIGRATED, CONFLICT, INVALID, WRITE_FAILED, VERIFY_FAILED, CLEANUP_PENDING }

    fun migrate(old: Store, current: Store): Result {
        val source = old.snapshot()
        if (source.isEmpty()) return Result.EMPTY
        if (source.values.any { it !is String && it !is Boolean && it !is Int && it !is Long && it !is Float && it !is Set<*> })
            return Result.INVALID
        val secret = source["encryption_key"]
        if (secret != null && (secret !is String || !secret.matches(Regex("[0-9a-fA-F]{64}")))) return Result.INVALID
        if (source["is_paired"] == true && (secret == null || (source["pairing_id"] as? String).isNullOrBlank()))
            return Result.INVALID
        val destination = current.snapshot()
        if (source.any { (key, value) -> destination.containsKey(key) && destination[key] != value }) return Result.CONFLICT
        val merged = source + destination
        if (!current.write(merged)) return Result.WRITE_FAILED
        val verified = current.snapshot()
        if (merged.any { (key, value) -> !verified.containsKey(key) || verified[key] != value }) return Result.VERIFY_FAILED
        return if (old.clear()) Result.MIGRATED else Result.CLEANUP_PENDING
    }

    fun migrate(old: SharedPreferences, current: SharedPreferences): Result = migrate(Adapter(old), Adapter(current))

    private class Adapter(private val prefs: SharedPreferences) : Store {
        override fun snapshot(): Map<String, Any?> = prefs.all
        override fun write(values: Map<String, Any?>): Boolean {
            val editor = prefs.edit()
            for ((key, value) in values) when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> {
                    if (value.any { it !is String }) return false
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
                else -> return false
            }
            return editor.commit()
        }
        override fun clear(): Boolean = prefs.edit().clear().commit()
    }
}
