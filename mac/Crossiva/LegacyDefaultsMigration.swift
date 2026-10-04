import Foundation

/// Imports only an accessible old defaults domain; never crosses sandbox boundaries.
enum LegacyDefaultsMigration {
    static let legacyDomain = "com.OP.ClipSync"
    static func run() {
        let defaults = UserDefaults.standard
        guard var old = defaults.persistentDomain(forName: legacyDomain), !old.isEmpty,
              let currentDomain = Bundle.main.bundleIdentifier else { return }
        var current = defaults.persistentDomain(forName: currentDomain) ?? [:]
        // Secret goes directly into Keychain memory/API, never into the new defaults file.
        if let secret = old["encryption_key"] as? String {
            if let existing = KeychainHelper.load(for: "encryption_key"), existing != secret { return }
            guard KeychainHelper.save(secret, for: "encryption_key"),
                  KeychainHelper.load(for: "encryption_key") == secret else { return }
            old.removeValue(forKey: "encryption_key")
        }
        if let pair = old["current_pairing_id"] as? String {
            guard KeychainHelper.getEncryptionKey() != nil else { return }
            if let existing = KeychainHelper.load(for: "current_pairing_id"), existing != pair { return }
            guard KeychainHelper.save(pair, for: "current_pairing_id"),
                  KeychainHelper.load(for: "current_pairing_id") == pair else { return }
        }
        // Metadata/flags only; preserve current preferences on a conflict and retain old domain.
        for (key, value) in old {
            if let existing = current[key], !NSDictionary(dictionary: [key: existing]).isEqual(to: [key: value]) { return }
            current[key] = value
        }
        defaults.setPersistentDomain(current, forName: currentDomain)
        guard defaults.synchronize(), let readback = defaults.persistentDomain(forName: currentDomain),
              NSDictionary(dictionary: current).isEqual(to: readback) else { return }
        defaults.removePersistentDomain(forName: legacyDomain)
        _ = defaults.synchronize()
    }
}
