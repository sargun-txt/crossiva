package com.singheverything.crossiva

import com.singheverything.crossiva.domain.CloudRegionException.Condition
import com.singheverything.crossiva.domain.CrossivaError
import com.singheverything.crossiva.domain.CrossivaErrors
import com.singheverything.crossiva.domain.CloudRegionException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Android region authority against `protocol/regions-v1.json`, plus routing source guards. */
class CrossivaRegionsTest {
    private val repo: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "protocol/regions-v1.json").exists()) dir = dir.parentFile
        requireNotNull(dir)
    }
    private val fx by lazy { JSONObject(File(repo, "protocol/regions-v1.json").readText()) }
    private val mainSources by lazy {
        File(repo, "android/app/src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
    }

    @Test fun descriptorsMatchTheSharedFixture() {
        val regions = fx.getJSONObject("regions")
        assertEquals(regions.keys().asSequence().toSet(), CrossivaRegions.all.map { it.id }.toSet())
        for (d in CrossivaRegions.all) {
            val r = regions.getJSONObject(d.id)
            assertEquals(d.id, r.getString("projectId"), d.projectId)
            assertEquals(d.id, r.getString("androidAppName"), d.androidAppName)
            assertEquals(d.id, r.getBoolean("isDefaultApp"), d.isDefaultApp)
            assertEquals(d.id, r.getString("fcmIssuerProjectId"), d.fcmIssuerProjectId)
            assertEquals(d.id, r.getString("firestoreLocation"), d.firestoreLocation)
            assertEquals(d.id, r.getString("physicalResidency"), d.physicalResidency)
            assertEquals(d.id, r.getBoolean("productionReady"), d.productionReady)
            assertFalse("${d.id} is a dev project", d.productionReady)
        }
        assertEquals(fx.getJSONObject("fcmIssuer").getString("projectId"), CrossivaRegions.FCM_ISSUER_PROJECT)
        assertTrue("India residency is not overstated", CrossivaRegions.IN.physicalResidency.contains("NOT India-hosted"))
        assertEquals(CrossivaRegions.FCM_ISSUER_PROJECT, FcmTokenPolicy.ANDROID_PUSH_PROJECT)
    }

    @Test fun caUsAndInRouteToTheirOwnAppsAndProjects() {
        for (d in CrossivaRegions.all) {
            assertNull(d.id, CrossivaRegions.verifyApps(d.id, "crossiva-dev-ca", d.androidAppName, d.projectId))
            assertNull(d.id, CrossivaRegions.verifyClient(d.id, d.projectId))
            assertEquals(d.projectId, FcmTokenPolicy.authProject(d.id))
            assertEquals(d.androidAppName, FirebaseRegion.appName(d.id))
        }
    }

    @Test fun everyMismatchFailsClosed() {
        assertEquals("default-app fallback for US", Condition.WRONG_APP,
            CrossivaRegions.verifyApps("US", "crossiva-dev-ca", "[DEFAULT]", "crossiva-dev-ca"))
        assertEquals("wrong Firebase app", Condition.WRONG_APP,
            CrossivaRegions.verifyApps("IN", "crossiva-dev-ca", "CrossivaUS", "crossiva-dev-in"))
        assertEquals("wrong regional project", Condition.PROJECT_MISMATCH,
            CrossivaRegions.verifyApps("IN", "crossiva-dev-ca", "CrossivaIN", "crossiva-dev-us"))
        assertEquals("token issuer mismatch", Condition.ISSUER_MISMATCH,
            CrossivaRegions.verifyApps("CA", "crossiva-dev-us", "[DEFAULT]", "crossiva-dev-us"))
        assertEquals("missing region config", Condition.MISSING_CONFIG,
            CrossivaRegions.verifyApps("US", "crossiva-dev-ca", null, null))
        for (bad in listOf(null, "", "EU", "us", "ca")) {
            assertEquals(bad.toString(), Condition.UNKNOWN_REGION, CrossivaRegions.verifyApps(bad, "crossiva-dev-ca", "CrossivaUS", "crossiva-dev-us"))
            assertNull(FcmTokenPolicy.authProject(bad ?: ""))
        }
        assertEquals("wrong Auth/Firestore client", Condition.CLIENT_MISMATCH, CrossivaRegions.verifyClient("US", "crossiva-dev-ca"))
        assertEquals(Condition.CLIENT_MISMATCH, CrossivaRegions.verifyClient("IN", null))
        assertNull(CrossivaRegions.verifyIssuer("crossiva-dev-ca"))
        for (bad in listOf("crossiva-dev-us", "crossiva-dev-in", null)) assertEquals(Condition.ISSUER_MISMATCH, CrossivaRegions.verifyIssuer(bad))
        for (c in Condition.entries) assertEquals(CrossivaError.REGION_MISMATCH, CrossivaErrors.from(CloudRegionException(c)))
        try { FirebaseRegion.appName("EU"); throw AssertionError("unknown region must throw") } catch (_: IllegalStateException) {}
    }

    @Test fun countryDefaultsMatchTheFixture() {
        val defaults = fx.getJSONObject("countryDefaults")
        for (k in defaults.keys()) assertEquals(k, defaults.getString(k), CrossivaRegions.forCountry(k))
        assertEquals(fx.getString("otherCountriesRegion"), CrossivaRegions.forCountry("France"))
    }

    @Test fun projectIdsLiveOnlyInTheRegionAuthority() {
        val offenders = mainSources.filter { it.name != "CrossivaRegions.kt" && it.readText().contains("crossiva-dev-") }.map { it.name }
        assertTrue("project IDs outside CrossivaRegions: $offenders", offenders.isEmpty())
    }

    @Test fun noImplicitDefaultAppClients() {
        val implicit = Regex("""FirebaseFirestore\.getInstance\(\)|FirebaseAuth\.getInstance\(\)|Firebase\.firestore\b|Firebase\.auth\b""")
        val offenders = mainSources.filter { implicit.containsMatchIn(it.readText()) }.map { it.name }
        assertTrue("default-app Auth/Firestore clients: $offenders", offenders.isEmpty())
        // The default app is used only as the FCM issuer (token registration).
        assertEquals(setOf("FCMTokenManager.kt"),
            mainSources.filter { Regex("""FirebaseApp\.getInstance\(\)""").containsMatchIn(it.readText()) }.map { it.name }.toSet())
        val auth = mainSources.single { it.name == "CloudAuth.kt" }.readText()
        assertTrue(auth.contains("CrossivaRegions.verifyApps(") && auth.contains("CrossivaRegions.verifyClient("))
        assertTrue(auth.contains("Condition.MISSING_CONFIG"))
        val db = mainSources.single { it.name == "FirestoreManager.kt" }.readText()
        assertTrue(db.contains("CrossivaRegions.verifyClient(DeviceManager.getTargetRegion(context), db.app.options.projectId)"))
    }
}
