import Foundation

/// One logical cloud region (shared fixture `protocol/regions-v1.json`). A logical region selects
/// the Firebase project used for Auth and Firestore; FCM is always issued by the Canada default
/// app. Logical region is not data residency: US and IN Firestore are both in `nam5` (US).
nonisolated struct RegionDescriptor: Equatable, Sendable {
    let id: String
    let projectID: String
    let macAppName: String
    let isDefaultApp: Bool
    let fcmIssuerProjectID: String
    let firestoreLocation: String
    let physicalResidency: String
    let productionReady: Bool
}

/// The single source of truth for Crossiva regions on macOS (credential-free; policy-tested).
/// Unknown or mismatched routing fails closed.
nonisolated enum FirebaseRegion {
    static let fcmIssuerProjectID = "crossiva-dev-ca"
    static let defaultAppName = "__FIRAPP_DEFAULT"

    static let all: [RegionDescriptor] = [
        RegionDescriptor(id: "CA", projectID: "crossiva-dev-ca", macAppName: defaultAppName, isDefaultApp: true,
                         fcmIssuerProjectID: fcmIssuerProjectID, firestoreLocation: "northamerica-northeast2",
                         physicalResidency: "Canada (Toronto, northamerica-northeast2)", productionReady: false),
        RegionDescriptor(id: "US", projectID: "crossiva-dev-us", macAppName: "CrossivaUS", isDefaultApp: false,
                         fcmIssuerProjectID: fcmIssuerProjectID, firestoreLocation: "nam5",
                         physicalResidency: "United States (nam5 multi-region)", productionReady: false),
        RegionDescriptor(id: "IN", projectID: "crossiva-dev-in", macAppName: "CrossivaIN", isDefaultApp: false,
                         fcmIssuerProjectID: fcmIssuerProjectID, firestoreLocation: "nam5",
                         physicalResidency: "United States (nam5 multi-region); NOT India-hosted", productionReady: false),
    ]

    static func descriptor(for region: String?) -> RegionDescriptor? { all.first { $0.id == region } }
    static func projectID(for region: String) -> String? { descriptor(for: region)?.projectID }
    static func appName(for region: String) -> String? { descriptor(for: region)?.macAppName }

    /// Canada and India map to their regions; every other country uses US.
    static func forCountry(_ country: String) -> String {
        switch country.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "canada", "ca": return "CA"
        case "india", "in": return "IN"
        default: return "US"
        }
    }

    /// The default app must be the Canada FCM issuer and the regional app exactly that region's
    /// named app and project. Returns the failing condition, or nil when routing is correct.
    static func verifyApps(region: String?, defaultAppProject: String?, selectedAppName: String?,
                           selectedAppProject: String?) -> CloudRegionError? {
        guard let descriptor = descriptor(for: region) else { return .unknownRegion }
        guard defaultAppProject == fcmIssuerProjectID else { return .issuerMismatch }
        guard let selectedAppName, let selectedAppProject else { return .missingConfig }
        guard selectedAppName == descriptor.macAppName else { return .wrongApp }
        guard selectedAppProject == descriptor.projectID else { return .projectMismatch }
        return nil
    }

    /// An Auth or Firestore client must belong to the region's project (no default-app fallback).
    static func verifyClient(region: String?, clientProjectID: String?) -> CloudRegionError? {
        guard let descriptor = descriptor(for: region) else { return .unknownRegion }
        return clientProjectID == descriptor.projectID ? nil : .clientMismatch
    }

    /// FCM registrations must be issued by the Canada default app.
    static func verifyIssuer(_ messagingProjectID: String?) -> CloudRegionError? {
        messagingProjectID == fcmIssuerProjectID ? nil : .issuerMismatch
    }
}

/// Main-thread, idempotent ordering gate used by the real Firebase startup path.
nonisolated final class FirebaseStartupSequence {
    private(set) var isReady = false
    func start(configureDefault: () -> Void, configureRegional: () -> Void, prepareClients: () -> Void) {
        precondition(Thread.isMainThread, "Firebase startup must run on the main thread")
        guard !isReady else { return }
        configureDefault()
        configureRegional()
        prepareClients()
        isReady = true
    }
}
