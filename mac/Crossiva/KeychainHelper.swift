import Foundation
import Security

enum KeychainHelper {
    private static let service = SecureIdentityMigration.service
    private static let store = SystemIdentityKeychain()
    private static let retiredKey = "crossiva_legacy_keychain_migration_retired"
    private static func migrateLegacyIfNeeded() {
        guard !UserDefaults.standard.bool(forKey: retiredKey) else { return }
        let result = SecureIdentityMigration.migrate(store: store)
        if result == .migrated || result == .empty { UserDefaults.standard.set(true, forKey: retiredKey) }
    }

    static func getEncryptionKey() -> String? {
        migrateFromUserDefaults(udKey: "encryption_key", keychainAccount: "encryption_key")
        return load(for: "encryption_key")
    }
    @discardableResult static func setEncryptionKey(_ key: String) -> Bool { save(key, for: "encryption_key") }

    static func migrateFromUserDefaults(udKey: String, keychainAccount: String) {
        migrateLegacyIfNeeded()
        guard let value = UserDefaults.standard.string(forKey: udKey),
              SecureIdentityMigration.valid(Data(value.utf8), account: keychainAccount) else { return }
        // Preserve an already-established pairing instead of overwriting it with stale defaults.
        if let current = load(for: keychainAccount), current != value { return }
        if save(value, for: keychainAccount), load(for: keychainAccount) == value {
            UserDefaults.standard.removeObject(forKey: udKey)
        }
    }
    static func load(for account: String) -> String? {
        migrateLegacyIfNeeded()
        guard let record = try? store.read(service: service, account: account) else { return nil }
        return String(data: record.data, encoding: .utf8)
    }
    @discardableResult static func save(_ value: String, for account: String) -> Bool {
        guard let data = value.data(using: .utf8), SecureIdentityMigration.valid(data, account: account) else { return false }
        let query: [String: Any] = [kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service, kSecAttrAccount as String: account]
        let status = SecItemUpdate(query as CFDictionary, [kSecValueData as String: data] as CFDictionary)
        if status == errSecSuccess { return true }
        guard status == errSecItemNotFound else { return false }
        let record = SecureIdentityRecord(data: data, protection: [kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock])
        do { try store.write(record, service: service, account: account); return true } catch { return false }
    }
    static func delete(for account: String) {
        // Retire import before deletion, so a crash/denied legacy delete cannot resurrect trust.
        UserDefaults.standard.set(true, forKey: retiredKey)
        _ = UserDefaults.standard.synchronize()
        try? store.remove(service: service, account: account)
        try? store.remove(service: SecureIdentityMigration.legacyService, account: account)
    }
}

nonisolated struct SystemIdentityKeychain: SecureIdentityStore {
    // Tests supply an isolated temporary Keychain; production uses the system search list.
    let keychain: SecKeychain?
    init(keychain: SecKeychain? = nil) { self.keychain = keychain }
    private func query(_ service: String, _ account: String) -> [String: Any] {
        var result: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
        if let keychain { result[kSecMatchSearchList as String] = [keychain] }
        return result
    }
    func read(service: String, account: String) throws -> SecureIdentityRecord? {
        var request = query(service, account)
        request[kSecReturnData as String] = true
        request[kSecReturnAttributes as String] = true
        request[kSecReturnRef as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let attrs = result as? [String: Any], let data = attrs[kSecValueData as String] as? Data else { throw KeychainError.access }
        var protection: [String: Any] = [:]
        if let accessible = attrs[kSecAttrAccessible as String] { protection[kSecAttrAccessible as String] = accessible }
        if let item = attrs[kSecValueRef as String] {
            var access: SecAccess?
            let status = SecKeychainItemCopyAccess(item as! SecKeychainItem, &access)
            guard status == errSecSuccess, let access else { throw KeychainError.access }
            protection[kSecAttrAccess as String] = access // Preserve the original macOS ACL.
        }
        return SecureIdentityRecord(data: data, protection: protection)
    }
    func write(_ record: SecureIdentityRecord, service: String, account: String) throws {
        var request = query(service, account)
        request.removeValue(forKey: kSecMatchSearchList as String)
        if let keychain { request[kSecUseKeychain as String] = keychain }
        request[kSecValueData as String] = record.data
        for (key, value) in record.protection { request[key] = value }
        if request[kSecAttrAccessible as String] == nil {
            request[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        }
        guard SecItemAdd(request as CFDictionary, nil) == errSecSuccess else { throw KeychainError.access }
    }
    func remove(service: String, account: String) throws {
        let status = SecItemDelete(query(service, account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw KeychainError.access }
    }
    private enum KeychainError: Error { case access }
}
