package com.singheverything.crossiva

import com.singheverything.crossiva.domain.CloudRegionException.Condition

/**
 * The single source of truth for Crossiva logical cloud regions (shared fixture
 * `protocol/regions-v1.json`). A logical region selects the Firebase project used for Auth and
 * Firestore; FCM is always issued by the Canada default app. Logical region is not data
 * residency: the US and IN Firestore databases are both in `nam5` (United States).
 * Unknown or mismatched routing fails closed.
 */
data class RegionDescriptor(
    val id: String,
    val projectId: String,
    val androidAppName: String,
    val isDefaultApp: Boolean,
    val fcmIssuerProjectId: String,
    val firestoreLocation: String,
    val physicalResidency: String,
    val productionReady: Boolean
)

object CrossivaRegions {
    const val FCM_ISSUER_PROJECT = "crossiva-dev-ca"
    const val DEFAULT_APP_NAME = "[DEFAULT]"

    val CA = RegionDescriptor("CA", "crossiva-dev-ca", DEFAULT_APP_NAME, true, FCM_ISSUER_PROJECT,
        "northamerica-northeast2", "Canada (Toronto, northamerica-northeast2)", productionReady = false)
    val US = RegionDescriptor("US", "crossiva-dev-us", "CrossivaUS", false, FCM_ISSUER_PROJECT,
        "nam5", "United States (nam5 multi-region)", productionReady = false)
    val IN = RegionDescriptor("IN", "crossiva-dev-in", "CrossivaIN", false, FCM_ISSUER_PROJECT,
        "nam5", "United States (nam5 multi-region); NOT India-hosted", productionReady = false)
    val all = listOf(CA, US, IN)

    fun byId(id: String?): RegionDescriptor? = all.firstOrNull { it.id == id }
    fun forProject(projectId: String?): RegionDescriptor? = all.firstOrNull { it.projectId == projectId }

    /** Canada and India map to their regions; every other country uses US. */
    fun forCountry(country: String): String = when (country.trim().lowercase()) {
        "canada", "ca" -> CA.id
        "india", "in" -> IN.id
        else -> US.id
    }

    /**
     * Verifies the Firebase apps selected for [region]: the default app must be the Canada FCM
     * issuer, and the regional app must be exactly that region's named app and project.
     * Returns the failing condition, or null when routing is correct.
     */
    fun verifyApps(region: String?, defaultAppProject: String?, selectedAppName: String?,
                   selectedAppProject: String?): Condition? {
        val descriptor = byId(region) ?: return Condition.UNKNOWN_REGION
        if (defaultAppProject != FCM_ISSUER_PROJECT) return Condition.ISSUER_MISMATCH
        if (selectedAppName == null || selectedAppProject == null) return Condition.MISSING_CONFIG
        if (selectedAppName != descriptor.androidAppName) return Condition.WRONG_APP
        if (selectedAppProject != descriptor.projectId) return Condition.PROJECT_MISMATCH
        return null
    }

    /** An Auth or Firestore client must belong to the region's project (no default-app fallback). */
    fun verifyClient(region: String?, clientProjectId: String?): Condition? {
        val descriptor = byId(region) ?: return Condition.UNKNOWN_REGION
        return if (clientProjectId == descriptor.projectId) null else Condition.CLIENT_MISMATCH
    }

    /** FCM registrations must be issued by the Canada default app. */
    fun verifyIssuer(messagingProjectId: String?): Condition? =
        if (messagingProjectId == FCM_ISSUER_PROJECT) null else Condition.ISSUER_MISMATCH
}
