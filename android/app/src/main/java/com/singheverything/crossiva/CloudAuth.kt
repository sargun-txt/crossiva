package com.singheverything.crossiva

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.ListenerRegistration
import com.singheverything.crossiva.domain.CloudRegionException
import com.singheverything.crossiva.domain.CrossivaLog
import kotlinx.coroutines.tasks.await

/**
 * The device's Firebase identity for cloud (hybrid) sync.
 *
 * Firestore rules require an authenticated member identity for every protected document, so
 * cloud operations run only after [withUid] / [awaitUid] yields a UID; on failure they are
 * skipped (fail closed). The identity is a persisted anonymous Firebase user on the SAME
 * FirebaseApp that [FirestoreManager.getDb] uses — the US region has its own app, and
 * therefore its own Auth instance.
 */
object CloudAuth {

    /**
     * The region's Firebase app. The default Canada app owns push/Crashlytics; the secondary US
     * and IN apps own their regions' Auth/Firestore. Every selection is verified against
     * [CrossivaRegions]; anything unknown or mismatched throws [CloudRegionException] (fail closed,
     * never a silent default-app fallback).
     */
    @Synchronized
    fun app(context: Context): FirebaseApp {
        check(DeviceManager.getSyncMode(context) == "hybrid") { "Cloud sync disabled" }
        // A paired device always persisted its pairing's region; a missing one is never guessed.
        if (DeviceManager.getPairingId(context) != null && !DeviceManager.isRegionSet(context))
            throw CloudRegionException(CloudRegionException.Condition.MISSING_CONFIG)
        val region = DeviceManager.getTargetRegion(context)
        val descriptor = CrossivaRegions.byId(region)
            ?: throw CloudRegionException(CloudRegionException.Condition.UNKNOWN_REGION)
        val defaultApp = FirebaseApp.getApps(context).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }
            ?: FirebaseApp.initializeApp(context.applicationContext)
            ?: throw CloudRegionException(CloudRegionException.Condition.MISSING_CONFIG)
        val selected = if (descriptor.isDefaultApp) defaultApp else {
            FirebaseApp.getApps(context).firstOrNull { it.name == descriptor.androidAppName }
                ?: run {
                    val options = RegionConfig.getOptionsForRegion(context, region)
                        ?: throw CloudRegionException(CloudRegionException.Condition.MISSING_CONFIG)
                    FirebaseApp.initializeApp(context.applicationContext, options, descriptor.androidAppName)
                }
        }
        CrossivaRegions.verifyApps(region, defaultApp.options.projectId, selected.name, selected.options.projectId)
            ?.let { throw CloudRegionException(it) }
        return selected
    }

    private fun auth(context: Context): FirebaseAuth {
        val auth = FirebaseAuth.getInstance(app(context))
        CrossivaRegions.verifyClient(DeviceManager.getTargetRegion(context), auth.app.options.projectId)
            ?.let { throw CloudRegionException(it) }
        return auth
    }

    /** The signed-in UID, or null. Never triggers network activity. */
    fun currentUid(context: Context): String? = try {
        auth(context).currentUser?.uid
    } catch (e: Exception) {
        null
    }

    /** Calls [onReady] with the UID, signing in anonymously first if needed. */
    fun withUid(context: Context, onFailure: (Exception) -> Unit = {}, onReady: (String) -> Unit) {
        if (DeviceManager.getSyncMode(context) != "hybrid") { onFailure(IllegalStateException("Cloud sync disabled")); return }
        val region = DeviceManager.getTargetRegion(context)
        val auth = try { auth(context) } catch (e: Exception) { onFailure(e); return }
        auth.currentUser?.uid?.let { onReady(it); return }
        auth.signInAnonymously()
            .addOnSuccessListener { result ->
                val uid = result.user?.uid
                if (DeviceManager.getSyncMode(context) != "hybrid") return@addOnSuccessListener
                if (DeviceManager.getTargetRegion(context) != region) {
                    onFailure(CloudRegionException(CloudRegionException.Condition.REGION_CHANGED))
                    return@addOnSuccessListener
                }
                if (uid != null) onReady(uid) else onFailure(IllegalStateException("No Firebase user"))
            }
            .addOnFailureListener { e ->
                CrossivaLog.cloudError("sign_in", e)
                onFailure(e)
            }
    }

    /** Suspending form of [withUid]; null means "not signed in — do not touch Firestore". */
    suspend fun awaitUid(context: Context): String? {
        if (DeviceManager.getSyncMode(context) != "hybrid") return null
        return try {
            val region = DeviceManager.getTargetRegion(context)
            val auth = auth(context)
            val uid = auth.currentUser?.uid ?: auth.signInAnonymously().await().user?.uid
            if (DeviceManager.getSyncMode(context) == "hybrid" && DeviceManager.getTargetRegion(context) == region) uid else null
        } catch (e: Exception) {
            CrossivaLog.cloudError("sign_in", e)
            null
        }
    }

    /**
     * A listener registration that is attached only once authentication succeeds, so callers
     * can hold and remove it immediately even though the real listener starts later.
     */
    class DeferredRegistration : ListenerRegistration {
        @Volatile private var inner: ListenerRegistration? = null
        @Volatile private var removed = false

        @Synchronized
        fun attach(registration: ListenerRegistration) {
            if (removed) registration.remove() else inner = registration
        }

        @Synchronized
        override fun remove() {
            removed = true
            inner?.remove()
            inner = null
        }
    }

    const val SIGN_IN_FAILED_MESSAGE = "Couldn't connect to Crossiva cloud sync. Check your connection and try again."
    const val MAC_TOO_OLD_MESSAGE = "Update Crossiva on your Mac, then show a new QR code to pair with cloud sync."
    const val REPAIR_REQUIRED_MESSAGE = "Cloud sync was updated for security. Unpair and pair your devices again."
}
