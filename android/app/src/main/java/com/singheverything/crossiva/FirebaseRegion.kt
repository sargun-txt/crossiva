package com.singheverything.crossiva

/** Region policy contains no Firebase credentials. Delegates to [CrossivaRegions]; unknown regions fail closed. */
object FirebaseRegion {
    fun appName(region: String): String = CrossivaRegions.byId(region)?.androidAppName ?: error("Unknown Firebase region")
    fun forCountry(country: String): String = CrossivaRegions.forCountry(country)
}
