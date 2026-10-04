import Foundation
import Security

/// Only a fresh temporary Keychain with public synthetic data is touched by these checks.
func runKeychainIntegrationTests() {
    let root = makeTempDir()
    let path = root.appendingPathComponent("CrossivaIdentityFixture.keychain-db").path
    let password = Array("crossiva-public-test-fixture".utf8)
    var keychain: SecKeychain?
    let created = password.withUnsafeBytes {
        SecKeychainCreate(path, UInt32(password.count), $0.baseAddress, false, nil, &keychain)
    }
    check(created == errSecSuccess, "isolated temporary Keychain created")
    guard created == errSecSuccess, let keychain else { return }
    defer { SecKeychainDelete(keychain); try? FileManager.default.removeItem(at: root) }
    let store = SystemIdentityKeychain(keychain: keychain)
    let secret = Data(String(repeating: "01", count: 32).utf8)
    let record = SecureIdentityRecord(data: secret, protection: [kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlock])
    do {
        try store.write(record, service: SecureIdentityMigration.legacyService, account: "encryption_key")
        let pair = SecureIdentityRecord(data: Data("synthetic-pair".utf8), protection: record.protection)
        try store.write(pair, service: SecureIdentityMigration.legacyService, account: "current_pairing_id")
        let old = try store.read(service: SecureIdentityMigration.legacyService, account: "encryption_key")
        check(old?.data == secret, "real Keychain fixture reads original bytes")
        check(old?.protection[kSecAttrAccess as String] != nil, "real original ACL available for preservation")
        check(SecureIdentityMigration.migrate(store: store) == .migrated, "real Keychain service migration succeeds")
        let migrated = try store.read(service: SecureIdentityMigration.service, account: "encryption_key")
        check(migrated?.data == secret, "real migrated secret readable and unchanged")
        check(migrated?.protection[kSecAttrAccess as String] != nil, "real migrated entry retains macOS ACL")
        check(try store.read(service: SecureIdentityMigration.service, account: "current_pairing_id")?.data == pair.data,
              "real Keychain migration retains paired identity")
        check(try store.read(service: SecureIdentityMigration.legacyService, account: "encryption_key") == nil,
              "real legacy entry removed only after verification")
        check(SecureIdentityMigration.migrate(store: store) == .empty, "real Keychain migration idempotent")
    } catch { check(false, "isolated Keychain fixture operation failed (no secret logged)") }
}
