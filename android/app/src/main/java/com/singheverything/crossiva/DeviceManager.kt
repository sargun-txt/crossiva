package com.singheverything.crossiva

import com.singheverything.crossiva.domain.CrossivaEvent
import com.singheverything.crossiva.domain.CrossivaLog
import com.singheverything.crossiva.domain.SafeValue
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID
import org.json.JSONObject

/**
 * DeviceManager is the single source of truth for all device-level and pairing-level
 * persistent state in Crossiva.
 *
 * All data is stored in a private [SharedPreferences] file named `crossiva_prefs` so
 * that the rest of the codebase never accesses [SharedPreferences] directly. Typed
 * getters and setters are exposed for every logical domain.
 *
 * **Domains managed by this object:**
 * - **Device identity** — A stable UUID-based device ID and a human-readable device name,
 *   both generated once on first launch and persisted forever.
 * - **Pairing state** — Whether the device is paired, the paired Mac's ID and display name,
 *   and the Firestore document ID of the active pairing record.
 * - **Sync direction toggles** — Independent boolean flags controlling whether clipboard
 *   content flows from Android → Mac and/or Mac → Android.
 * - **Firestore region** — The target Firebase project region (`"CA"`, `"US"`, or `"IN"`) selected
 *   based on the user's physical location or the Mac's QR code.
 * - **AES encryption key** — The 64-character hex session key exchanged during pairing,
 *   used by [FirestoreManager] to encrypt and decrypt all clipboard content.
 */
object DeviceManager {
    @Volatile private var runtimeTrustPhase: TrustPhase? = null

    private const val PREFS_NAME = "crossiva_prefs"
    private const val ENCRYPTED_PREFS_NAME = "crossiva_prefs_secure"

    // Keys used to read and write individual values inside the crossiva_prefs file.
    // Each key is a stable string constant — changing any key is a breaking change that
    // would cause existing installs to lose their persisted data.
    private const val KEY_PAIRED             = "is_paired"
    private const val KEY_PAIRED_DEVICE_ID   = "paired_device_id"
    private const val KEY_PAIRED_DEVICE_NAME = "paired_device_name"
    private const val KEY_PAIRING_ID         = "pairing_id"
    private const val KEY_ENCRYPTION_KEY     = "encryption_key"
    private const val KEY_ANDROID_DEVICE_ID  = "android_device_id"
    private const val KEY_ANDROID_DEVICE_NAME = "android_device_name"
    private const val KEY_SYNC_TO_MAC        = "sync_to_mac"
    private const val KEY_SYNC_FROM_MAC      = "sync_from_mac"
    private const val KEY_REGION             = "server_region"
    private const val KEY_AUTO_SYNC_OTPS     = "auto_sync_otps"
    private const val KEY_AUTO_SYNC_SCREENSHOTS = "auto_sync_screenshots"
    private const val KEY_ENCRYPTION_FAILURE_POLICY = "encryption_failure_policy"
    private const val KEY_SYNC_MODE = "sync_mode"
    /** BLE address of the paired Mac — used by [WakeupPingSender] for wakeup pings. */
    private const val KEY_MAC_BLE_ADDRESS    = "mac_ble_address"
    /** Last known LAN IP of the paired Mac — discovered via BLE characteristic read. */
    private const val KEY_MAC_LOCAL_IP       = "mac_local_ip"
    /** Last known LAN port of the paired Mac TCP server. */
    private const val KEY_MAC_LOCAL_PORT     = "mac_local_port"
    /** Toggle for Ultra Fast mode: larger encrypted chunks for file transfers (never unencrypted). */
    private const val KEY_ULTRA_FAST_MODE    = "ultra_fast_mode"
    /** Default directory URI string for saving received files. */
    private const val KEY_DEFAULT_SAVE_DIR   = "default_save_dir"
    /** SSID under which the Mac's local IP was last resolved via BLE. Used to detect network changes. */
    private const val KEY_MAC_CACHE_SSID     = "mac_cache_ssid"
    private const val KEY_TRUST_RECORD       = "trust_record_v1"

    /**
     * Policy values for [getEncryptionFailurePolicy]:
     * - [ENCRYPTION_POLICY_NEVER_ALLOW]: Never send unencrypted data (default — fail safe).
     * - [ENCRYPTION_POLICY_ALWAYS_ALLOW]: Always fall back to plaintext on encryption failure.
     */
    const val ENCRYPTION_POLICY_NEVER_ALLOW  = "never_allow"
    const val ENCRYPTION_POLICY_ALWAYS_ALLOW = "always_allow"

    /**
     * Stores the Firestore region that was active when Firebase was initialised in
     * [CrossivaApp]. [FirestoreManager] reads this value to detect whether a freshly
     * scanned QR code requests a different region, which would require an app restart
     * to switch Firebase instances. Defaults to `"CA"` (Canada).
     */
    var initializedRegion: String = "CA"

    // ── Device Identity helpers ───────────────────────────────────────────────

    fun getDefaultSaveDirectory(context: Context): String? =
        getPrefs(context).getString(KEY_DEFAULT_SAVE_DIR, null)

    fun saveDefaultSaveDirectory(context: Context, uriString: String) {
        getPrefs(context).edit().putString(KEY_DEFAULT_SAVE_DIR, uriString).commit()
    }

    fun isUltraFastModeEnabled(context: Context): Boolean {
        return getPrefs(context).getBoolean(KEY_ULTRA_FAST_MODE, false)
    }

    fun setUltraFastModeEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_ULTRA_FAST_MODE, enabled).apply()
    }

    // ── Region helpers ────────────────────────────────────────────────────────

    /**
     * Returns the persisted Firestore target region code (`"CA"`, `"US"`, or `"IN"`).
     * Defaults to `"CA"` if no region has been saved yet (e.g. on first launch before
     * [LocationHelper] has determined the user's location).
     */
    fun getTargetRegion(context: Context): String =
        getPrefs(context).getString(KEY_REGION, "CA") ?: "CA"

    /**
     * Returns `true` if a target region has already been saved to [SharedPreferences].
     *
     * Used by [CrossivaApp] and [LocationHelper] to determine whether the region-selection
     * step should be skipped on subsequent launches.
     */
    fun isRegionSet(context: Context): Boolean =
        getPrefs(context).contains(KEY_REGION)

    /**
     * Persists the Firestore target region, normalising the value to uppercase.
     *
     * Uses [SharedPreferences.Editor.commit] (synchronous) rather than `apply` because
     * [FirestoreManager.getDb] must be able to read the updated region value on the very
     * next call without waiting for an asynchronous disk write to complete.
     *
     * The write is skipped entirely if the new value equals the already-stored one to
     * avoid unnecessary disk I/O.
     *
     * @param region The region code to persist — typically `"CA"` or `"US"`.
     */
    fun setTargetRegion(context: Context, region: String) {
        synchronized(FCMTokenManager.stateLock) {
            val normalizedRegion = region.uppercase()
            require(FcmTokenPolicy.authProject(normalizedRegion) != null) { "Unknown Firebase region" }
            // Skip the write entirely when the value hasn't changed to avoid unnecessary disk I/O.
            if (normalizedRegion != getTargetRegion(context)) {
                FCMTokenManager.deleteStoredRegistration(context)
                getPrefs(context).edit().putString(KEY_REGION, normalizedRegion).commit()
            }

        }
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    /** Cached [SharedPreferences] singleton — M3 fix: avoid re-creating EncryptedSharedPreferences
     *  on every call, which is extremely expensive and causes ANRs in the AccessibilityService. */
    @Volatile
    private var cachedPrefs: SharedPreferences? = null
    private val prefsLock = Any()

    /**
     * Returns the [SharedPreferences] instance backed by the `crossiva_prefs` file.
     *
     * Uses [EncryptedSharedPreferences] backed by the Android Keystore so that both
     * the keys and values at rest are protected by a hardware-bound AES-256-GCM key.
     *
     * C2 fix: does NOT fall back to plain SharedPreferences. If the Keystore is
     * unavailable, the operation must fail — not silently downgrade to cleartext.
     *
     * C1 fix: on first creation, migrates data from the legacy plain-text prefs file
     * so existing users never lose their pairingId or encryption key during an update.
     */
    private fun getPrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(prefsLock) {
            cachedPrefs?.let { return it }
            // Never erase pairing state or downgrade to plaintext on a Keystore failure.
            val encPrefs = createEncryptedPrefs(context)
            val legacyEncryptedFile = java.io.File(context.applicationInfo.dataDir,
                "shared_prefs/${LegacyPreferenceMigration.ENCRYPTED_STORE}.xml")
            if (legacyEncryptedFile.exists()) {
                val old = createEncryptedPrefs(context, LegacyPreferenceMigration.ENCRYPTED_STORE)
                LegacyPreferenceMigration.migrate(old, encPrefs)
            }
            for (name in listOf(LegacyPreferenceMigration.PLAIN_STORE, PREFS_NAME)) {
                val file = java.io.File(context.applicationInfo.dataDir, "shared_prefs/$name.xml")
                if (file.exists()) LegacyPreferenceMigration.migrate(
                    context.getSharedPreferences(name, Context.MODE_PRIVATE), encPrefs)
            }
            cachedPrefs = encPrefs
            return encPrefs
        }
    }

    private fun createEncryptedPrefs(context: Context, name: String = ENCRYPTED_PREFS_NAME): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            name,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    /**
     * Surfaces a security error to the user via a Toast.
     * Called when a Keystore / encryption operation fails.
     */
    internal fun notifySecurityError(context: Context, message: String) {
        try {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(context.applicationContext, "⚠️ Crossiva: $message", Toast.LENGTH_LONG).show()
            }
        } catch (_: Exception) { /* best-effort UI notification */ }
    }

    // ── Device ID ─────────────────────────────────────────────────────────────

    /**
     * Returns the stable, persistent identifier for this Android device installation.
     *
     * The ID is composed as `"<Build.MODEL>_<UUID>"` and generated exactly once on the
     * first call. All subsequent calls return the persisted value, making this ID stable
     * across app restarts (but not across reinstalls or data clears, by design).
     *
     * This ID is written as `sourceDeviceId` in every Firestore clipboard document so
     * that each device can distinguish its own uploads from those of the paired Mac.
     *
     * @return A non-empty string that uniquely identifies this device installation.
     */
    fun getDeviceId(context: Context): String {
        var deviceId = getPrefs(context).getString(KEY_ANDROID_DEVICE_ID, null)
        if (deviceId == null) {
            // First call: generate a stable ID from the device model and a random UUID, then persist it.
            deviceId = "${Build.MODEL}_${UUID.randomUUID()}"
            getPrefs(context).edit().putString(KEY_ANDROID_DEVICE_ID, deviceId).apply()
        }
        return deviceId
    }

    // ── Pairing state ─────────────────────────────────────────────────────────

    /**
     * Returns `true` if this device has been successfully paired with a Mac.
     *
     * Used by [MainActivity] to decide whether to navigate directly to the home screen
     * or to the QR scanner pairing screen on app launch.
     */
    fun isPaired(context: Context): Boolean = currentTrustPhase(context).isTrusted
    fun currentTrustPhase(context: Context): TrustPhase = runtimeTrustPhase ?: getTrustPhase(context)

    /** Restores the versioned authority record, migrating old flags once and failing closed. */
    fun getTrustPhase(context: Context): TrustPhase {
        val prefs = getPrefs(context)
        val encoded = prefs.getString(KEY_TRUST_RECORD, null)
        if (encoded == null) return migrateLegacyTrust(prefs)
        return runCatching {
            val json = JSONObject(encoded)
            if (json.getInt("version") != 1) return@runCatching TrustPhase.REVOKED
            val phase = TrustPhase.valueOf(json.getString("phase"))
            TrustStateMachine.restoresSafely(
                phase,
                json.optString("pairingId").isNotBlank(),
                json.optString("peerId").isNotBlank(),
                !prefs.getString(KEY_ENCRYPTION_KEY, null).isNullOrBlank()
            )
        }.getOrElse { TrustPhase.REVOKED }
    }

    fun trustRecord(context: Context): TrustRecord? {
        val prefs = getPrefs(context)
        val phase = getTrustPhase(context)
        if (!phase.isTrusted && phase != TrustPhase.PROOF_VERIFIED) return null
        val pairingId = prefs.getString(KEY_PAIRING_ID, null) ?: return null
        val peerId = prefs.getString(KEY_PAIRED_DEVICE_ID, null) ?: return null
        return TrustRecord(1, pairingId, peerId,
            prefs.getString(KEY_PAIRED_DEVICE_NAME, "Mac") ?: "Mac", phase, 2,
            prefs.getLong("trust_created_at_ms", 0L), prefs.getLong("trust_updated_at_ms", 0L),
            getTargetRegion(context))
    }

    /** Advances only through a legal state-machine edge; illegal transitions are no-ops. */
    fun transitionTrust(context: Context, event: TrustEvent, reason: String): TrustTransition {
        val prefs = getPrefs(context)
        val old = currentTrustPhase(context)
        val result = TrustStateMachine.transition(old, event)
        if (result.changed) runtimeTrustPhase = result.to
        if (result.changed && result.to.isDurable) {
            if (result.to == TrustPhase.REVOKED || result.to == TrustPhase.UNPAIRED) {
                persistTrustPhase(prefs, result.to)
            } else {
                val id = prefs.getString(KEY_PAIRING_ID, null)
                val peer = prefs.getString(KEY_PAIRED_DEVICE_ID, null)
                val key = prefs.getString(KEY_ENCRYPTION_KEY, null)
                if (id.isNullOrBlank() || peer.isNullOrBlank() || key.isNullOrBlank()) {
                    persistTrustPhase(prefs, TrustPhase.REVOKED)
                    CrossivaLog.emit(CrossivaEvent.TRUST_STATE, "old" to SafeValue.of(old),
                        "new" to SafeValue.of(TrustPhase.REVOKED), "reason" to SafeValue.reason("inconsistent_record"))
                    return TrustTransition(old, TrustPhase.REVOKED, old != TrustPhase.REVOKED)
                }
                persistTrustPhase(prefs, result.to)
            }
        }
        if (result.changed) {
            CrossivaLog.emit(CrossivaEvent.TRUST_STATE, "old" to SafeValue.of(result.from),
                "new" to SafeValue.of(result.to), "reason" to SafeValue.reason(reason))
            // Trust wins over transfers: losing trust aborts every active transfer.
            com.singheverything.crossiva.transfer.CrossivaTransfers.onTrustChanged(result.to)
        }
        return result
    }

    fun markLocalReady(context: Context, reason: String): Boolean {
        var phase = currentTrustPhase(context)
        if (phase == TrustPhase.TRUSTED) phase = transitionTrust(context, TrustEvent.BEGIN_LOCAL_SETUP, reason).to
        return phase == TrustPhase.LOCAL_SETUP_PENDING &&
            transitionTrust(context, TrustEvent.VERIFY_SETUP_ACK, reason).to == TrustPhase.LOCAL_READY
    }

    fun markBackgroundReady(context: Context, reason: String): Boolean =
        transitionTrust(context, TrustEvent.VERIFY_BACKGROUND, reason).to == TrustPhase.BACKGROUND_READY

    private fun migrateLegacyTrust(prefs: SharedPreferences): TrustPhase {
        val paired = prefs.getBoolean(KEY_PAIRED, false)
        if (!paired) {
            persistTrustPhase(prefs, TrustPhase.UNPAIRED)
            return TrustPhase.UNPAIRED
        }
        val consistent = !prefs.getString(KEY_PAIRING_ID, null).isNullOrBlank() &&
            !prefs.getString(KEY_PAIRED_DEVICE_ID, null).isNullOrBlank() &&
            !prefs.getString(KEY_ENCRYPTION_KEY, null).isNullOrBlank()
        val phase = if (consistent) TrustPhase.TRUSTED else TrustPhase.REVOKED
        persistTrustPhase(prefs, phase)
        return phase
    }

    private fun persistTrustPhase(prefs: SharedPreferences, phase: TrustPhase) {
        val now = System.currentTimeMillis()
        val created = prefs.getLong("trust_created_at_ms", now)
        val json = JSONObject()
            .put("version", 1).put("phase", phase.name)
            .put("pairingId", prefs.getString(KEY_PAIRING_ID, "") ?: "")
            .put("peerId", prefs.getString(KEY_PAIRED_DEVICE_ID, "") ?: "")
            .put("peerName", prefs.getString(KEY_PAIRED_DEVICE_NAME, "") ?: "")
            .put("protocolVersion", 2).put("createdAtMs", created).put("updatedAtMs", now)
            .put("region", prefs.getString(KEY_REGION, "CA") ?: "CA")
            .put("keyReference", "android-keystore:crossiva_prefs_secure/encryption_key")
        check(prefs.edit().putString(KEY_TRUST_RECORD, json.toString())
            .putLong("trust_created_at_ms", created).putLong("trust_updated_at_ms", now).commit())
    }

    /**
     * Atomically persists all pairing data to [SharedPreferences] after a successful
     * QR scan and pairing handshake.
     *
     * Writes the following values in a single editor transaction:
     * - `is_paired` flag set to `true`.
     * - Pairing ID. In hybrid mode this is the Firestore document ID; in local mode it
     *   is the offline UUID carried by the Mac QR payload.
     * - Paired Mac device ID and display name.
     * - This Android device's display name (captured at pairing time).
     *
     * @param pairingId      The active pairing ID.
     * @param macDeviceId    The unique identifier of the paired Mac.
     * @param macDeviceName  The human-readable display name of the Mac.
     */
    fun savePairing(
        context: Context,
        pairingId: String,
        macDeviceId: String,
        macDeviceName: String
    ) {
        PeerCapabilityStore.invalidate()
        val androidDeviceName = getAndroidDeviceName(context)

        getPrefs(context).edit().apply {
            putBoolean(KEY_PAIRED,              true)
            putString(KEY_PAIRING_ID,           pairingId)
            putString(KEY_PAIRED_DEVICE_ID,     macDeviceId)
            putString(KEY_PAIRED_DEVICE_NAME,   macDeviceName)
            putString(KEY_ANDROID_DEVICE_NAME,  androidDeviceName)
            commit()
        }
        // QR possession/proof has already been validated by the caller; persist trust only now.
        persistTrustPhase(getPrefs(context), TrustPhase.TRUSTED)
        runtimeTrustPhase = TrustPhase.TRUSTED
    }

    /**
     * Persists an offline local-only pairing directly from the Mac QR payload.
     *
     * This intentionally does not create or validate any Firestore document. The QR code
     * already contains the shared encryption key, Mac identity, and offline pairing UUID
     * needed for LAN/BLE sync.
     */
    fun saveLocalPairingFromQr(context: Context, qrData: Map<String, Any>): String {
        val pairingId = (qrData["pairingId"] as? String)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val macDeviceId = qrData["macDeviceId"] as? String ?: ""
        val macDeviceName = qrData["macDeviceName"] as? String ?: "Mac"
        val secret = qrData["secret"] as? String

        if (!secret.isNullOrEmpty()) {
            saveEncryptionKey(context, secret)
        }

        savePairing(
            context = context,
            pairingId = pairingId,
            macDeviceId = macDeviceId,
            macDeviceName = macDeviceName
        )
        setSyncMode(context, "local")
        return pairingId
    }

    /**
     * Returns the display name of the currently paired Mac as stored during the last
     * successful [savePairing] call. Returns `"Unknown Device"` if no pairing exists yet.
     */
    fun getPairedMacDeviceName(context: Context): String =
        getPrefs(context).getString(KEY_PAIRED_DEVICE_NAME, "Unknown Device") ?: "Unknown Device"

    /** Stable peer identity used to bind authenticated capability state. */
    fun getPairedMacDeviceId(context: Context): String? =
        getPrefs(context).getString(KEY_PAIRED_DEVICE_ID, null)

    /**
     * Builds a human-readable display name for this Android device by combining
     * [Build.MANUFACTURER] and [Build.MODEL].
     *
     * Special cases:
     * - If the model string contains `"sdk"` (emulator detection), returns `"Android Emulator"`.
     * - The manufacturer name is title-cased for consistency (e.g. `"samsung"` → `"Samsung"`).
     * - The result is truncated to 20 characters to keep it suitable for compact UI display.
     *
     * Examples of returned values: `"Samsung Galaxy S23"`, `"Google Pixel 8"`,
     * `"Xiaomi Redmi Note"`, `"Android Emulator"`.
     */
    fun getAndroidDeviceName(context: Context? = null): String {
        if (context != null) {
            val configuredName = runCatching {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            }.getOrNull()?.trim()

            if (!configuredName.isNullOrEmpty()) {
                return configuredName.take(30)
            }
        }

        val manufacturer = Build.MANUFACTURER ?: ""
        val model        = Build.MODEL        ?: "Android"

        return when {
            model.contains("sdk", ignoreCase = true) -> "Android Emulator"
            manufacturer.isNotEmpty() -> {
                val capitalizedManufacturer = manufacturer.replaceFirstChar {
                    if (it.isLowerCase()) it.titlecase() else it.toString()
                }
                "$capitalizedManufacturer $model"
            }
            else -> model
        }.take(20) // Truncate to 20 chars for UI display compatibility.
    }

    /**
     * Returns the Firestore document ID of the active pairing record, or `null` if this
     * device is not currently paired.
     *
     * [FirestoreManager] uses this value to scope every Firestore query to the correct
     * pairing, ensuring that clipboard items belonging to other users are never visible.
     */
    fun getPairingId(context: Context): String? =
        getPrefs(context).getString(KEY_PAIRING_ID, null)

    /**
     * Removes all pairing-related keys from [SharedPreferences], returning the device
     * to an unpaired state.
     *
     * Note: this method only clears local storage. It does **not** delete the corresponding
     * Firestore document. Call [FirestoreManager.clearPairing] first if the cloud record
     * should also be removed.
     */
    fun clearPairing(context: Context) {
        PeerCapabilityStore.invalidate()
        synchronized(FCMTokenManager.stateLock) {
            FCMTokenManager.deleteStoredRegistration(context)
            getPrefs(context).edit().apply {
                putBoolean(KEY_PAIRED,           false)
                remove(KEY_PAIRING_ID)
                remove(KEY_PAIRED_DEVICE_ID)
                remove(KEY_PAIRED_DEVICE_NAME)
                remove(KEY_ENCRYPTION_KEY)
                remove(KEY_TRUST_RECORD)
                commit()
            }
            persistTrustPhase(getPrefs(context), TrustPhase.REVOKED)
            runtimeTrustPhase = TrustPhase.REVOKED
            com.singheverything.crossiva.transfer.CrossivaTransfers.onTrustChanged(TrustPhase.REVOKED)
            transitionTrust(context, TrustEvent.RESET, "revocation_cleanup_complete")
        }
    }

    // ── Encryption key ────────────────────────────────────────────────────────

    /**
     * Returns the AES-256 encryption key (64-character hex string) for the current
     * pairing session, or `null` if no key has been stored yet.
     *
     * M2 fix: no longer falls back to FALLBACK_ENCRYPTION_KEY. Callers must guard
     * with `if (!isPaired()) return` before using this value.
     */
    fun getEncryptionKey(context: Context): String? =
        getPrefs(context).getString(KEY_ENCRYPTION_KEY, null)

    /**
     * Persists the AES-256 session key received from the Mac's QR code payload.
     *
     * This key must be saved before [FirestoreManager.createPairing] writes to Firestore
     * so that the very first outgoing clipboard upload is encrypted with the correct key.
     *
     * @param key A 64-character hex string representing a 32-byte AES-256 key.
     */
    fun saveEncryptionKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_ENCRYPTION_KEY, key).apply()
    }

    /** Returns true when the UI must close this cloud-initialized process before local pairing. */
    fun setSyncMode(context: Context, mode: String): Boolean =
        synchronized(FCMTokenManager.stateLock) {
            val normalized = when (mode.lowercase()) {
                "local", "local_only", "local-only" -> "local"
                else -> "hybrid"
            }
            val previousMode = getSyncMode(context)
            val restart = FcmTokenPolicy.requiresLocalRestart(previousMode, normalized,
                com.google.firebase.FirebaseApp.getApps(context).isNotEmpty())
            if (normalized == "local" && previousMode == "hybrid") {
                FCMTokenManager.deleteStoredRegistration(context)
            }
            check(getPrefs(context).edit().putString(KEY_SYNC_MODE, normalized).commit()) {
                "Could not persist sync mode"
            }
            restart
        }

    /** Returns the selected sync mode. Defaults to hybrid until the user chooses. */
    fun getSyncMode(context: Context): String =
        getPrefs(context).getString(KEY_SYNC_MODE, "hybrid") ?: "hybrid"

    // ── Encryption failure policy ──────────────────────────────────────────────

    /**
     * Returns the user's chosen policy for what to do when AES encryption fails.
     *
     * Defaults to [ENCRYPTION_POLICY_NEVER_ALLOW] (skip sync) so that sensitive data
     * is never unknowingly sent as plaintext to Firestore.
     */
    fun getEncryptionFailurePolicy(context: Context): String =
        getPrefs(context).getString(KEY_ENCRYPTION_FAILURE_POLICY, ENCRYPTION_POLICY_NEVER_ALLOW)
            ?: ENCRYPTION_POLICY_NEVER_ALLOW

    /**
     * Persists the user's chosen encryption failure policy.
     *
     * @param policy One of [ENCRYPTION_POLICY_NEVER_ALLOW] or [ENCRYPTION_POLICY_ALWAYS_ALLOW].
     */
    fun setEncryptionFailurePolicy(context: Context, policy: String) {
        getPrefs(context).edit().putString(KEY_ENCRYPTION_FAILURE_POLICY, policy).apply()
    }

    // ── Sync direction toggles ────────────────────────────────────────────────

    /**
     * Returns `true` if the user has enabled clipboard sync from this Android device to
     * the paired Mac (default: `true`).
     *
     * When `false`, [ClipboardAccessibilityService] still detects copy events but does not
     * hand them to the transfer coordinator.
     */
    fun isSyncToMacEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_SYNC_TO_MAC, true)

    /** Persists the "Sync to Mac" toggle state.
     *
     * @param enabled `true` to allow Android → Mac clipboard sync; `false` to disable it.
     */
    fun setSyncToMacEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SYNC_TO_MAC, enabled).apply()
    }

    /**
     * Returns `true` if the user has enabled clipboard sync from the paired Mac to this
     * Android device (default: `true`).
     *
     * When `false`, incoming Firestore clipboard items are ignored by the snapshot
     * listener started in [ClipboardAccessibilityService].
     */
    fun isSyncFromMacEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_SYNC_FROM_MAC, true)

    /** Persists the "Sync from Mac" toggle state.
     *
     * @param enabled `true` to allow Mac → Android clipboard sync; `false` to disable it.
     */
    fun setSyncFromMacEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SYNC_FROM_MAC, enabled).apply()
    }

    /**
     * Returns `true` if the user has enabled auto-sync for OTPs (default: `true`).
     */
    fun isAutoSyncOTPsEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_SYNC_OTPS, true)

    /** Persists the "Auto-Sync OTPs" toggle state. */
    fun setAutoSyncOTPsEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_SYNC_OTPS, enabled).apply()
    }

    /**
     * Returns `true` if the user has enabled auto-sync for Screenshots (default: `true`).
     */
    fun isAutoSyncScreenshotsEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_SYNC_SCREENSHOTS, true)

    /** Persists the "Auto-Sync Screenshots" toggle state. */
    fun setAutoSyncScreenshotsEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_SYNC_SCREENSHOTS, enabled).apply()
    }

    // ── Local sync — Mac BLE address ──────────────────────────────────────────

    /**
     * Stores the BLE address of the paired Mac so [WakeupPingSender] can open a GATT
     * connection later to deliver wakeup pings.
     *
     * Called from [BLEConnector] after a successful GATT read of the DeviceName characteristic.
     */
    fun saveMacBleAddress(context: Context, address: String) {
        getPrefs(context).edit().putString(KEY_MAC_BLE_ADDRESS, address).apply()
    }

    /** Returns the stored BLE address of the paired Mac, or `null` if not yet stored. */
    fun getMacBleAddress(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_BLE_ADDRESS, null)

    // ── Local sync — Mac LAN IP ───────────────────────────────────────────────

    /**
     * Caches the Mac's LAN IP address discovered via BLE characteristic read.
     * Used by [LocalSyncManager] for TCP connections after BLE resolves the IP.
     */
    fun saveMacLocalIp(context: Context, ip: String) {
        getPrefs(context).edit().putString(KEY_MAC_LOCAL_IP, ip).apply()
    }

    /** Returns the last discovered LAN IP of the Mac, or `null` if not yet cached. */
    fun getMacLocalIp(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_LOCAL_IP, null)

    /**
     * Atomically saves both the Mac's LAN IP and TCP port.
     */
    fun saveMacLocalEndpoint(context: Context, host: String, port: Int) {
        getPrefs(context).edit()
            .putString(KEY_MAC_LOCAL_IP, host)
            .putInt(KEY_MAC_LOCAL_PORT, port)
            .apply()
    }

    /**
     * Returns the TCP port of the Mac's Crossiva server.
     * Defaults to 8765 if not yet discovered.
     */
    fun getMacLocalPort(context: Context): Int =
        getPrefs(context).getInt(KEY_MAC_LOCAL_PORT, 8765)

    /**
     * Saves the SSID of the network on which the Mac's local IP was last discovered.
     * Used by [LocalSyncManager] to detect a network switch and invalidate the stale IP cache.
     */
    fun saveMacCacheNetwork(context: Context, ssid: String?) {
        getPrefs(context).edit().putString(KEY_MAC_CACHE_SSID, ssid).apply()
    }

    /**
     * Returns the SSID under which the Mac's local IP was last cached, or null if unknown.
     */
    fun getMacCacheNetwork(context: Context): String? =
        getPrefs(context).getString(KEY_MAC_CACHE_SSID, null)
}
