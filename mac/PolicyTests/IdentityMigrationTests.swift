import Foundation

private final class MemorySecureStore: SecureIdentityStore {
    var values: [String: SecureIdentityRecord] = [:]
    var failWrite = false, corruptWrite = false, failDelete = false
    func read(service: String, account: String) throws -> SecureIdentityRecord? { values[service + "/" + account] }
    func write(_ record: SecureIdentityRecord, service: String, account: String) throws {
        if failWrite { throw Failure.test }
        values[service + "/" + account] = corruptWrite ? SecureIdentityRecord(data: Data(), protection: record.protection) : record
    }
    func remove(service: String, account: String) throws {
        if failDelete { throw Failure.test }
        values.removeValue(forKey: service + "/" + account)
    }
    enum Failure: Error { case test }
}
func runIdentityMigrationTests() {
    let secret = Data(String(repeating: "01", count: 32).utf8)
    let pair = Data("synthetic-pair".utf8)
    func fixture() -> MemorySecureStore {
        let s = MemorySecureStore()
        s.values[SecureIdentityMigration.legacyService + "/encryption_key"] = SecureIdentityRecord(data: secret, protection: ["testACL": "restricted"])
        s.values[SecureIdentityMigration.legacyService + "/current_pairing_id"] = SecureIdentityRecord(data: pair, protection: ["testACL": "restricted"])
        return s
    }
    let s = fixture()
    check(SecureIdentityMigration.migrate(store: s) == .migrated, "legacy Keychain pairing migrates")
    check(s.values[SecureIdentityMigration.service + "/encryption_key"]?.data == secret, "pairing key bytes unchanged")
    check(s.values[SecureIdentityMigration.service + "/current_pairing_id"]?.data == pair, "pairing ID unchanged")
    check(s.values[SecureIdentityMigration.service + "/encryption_key"]?.protection["testACL"] as? String == "restricted", "access controls carried to new item")
    check(s.values[SecureIdentityMigration.legacyService + "/encryption_key"] == nil, "old secret removed after verified new writes")
    check(SecureIdentityMigration.migrate(store: s) == .empty, "Keychain migration idempotent")
    for failure in [0, 1, 2] {
        let s = fixture(); s.failWrite = failure == 0; s.corruptWrite = failure == 1; s.failDelete = failure == 2
        check(SecureIdentityMigration.migrate(store: s) == .failed, "Keychain migration fails closed at step \(failure)")
        check(s.values[SecureIdentityMigration.legacyService + "/encryption_key"]?.data == secret, "legacy secret retained on failure \(failure)")
        s.failWrite = false; s.corruptWrite = false; s.failDelete = false
        if failure == 2 {
            check(SecureIdentityMigration.migrate(store: s) == .migrated, "crash after write retries safely")
        }
    }
    let conflict = fixture()
    conflict.values[SecureIdentityMigration.service + "/encryption_key"] = SecureIdentityRecord(data: Data(String(repeating: "02", count: 32).utf8), protection: [:])
    check(SecureIdentityMigration.migrate(store: conflict) == .conflict, "existing different trusted key never overwritten")
    check(conflict.values[SecureIdentityMigration.service + "/current_pairing_id"] == nil, "different pairing IDs/keys never mixed")
    let bad = fixture()
    bad.values[SecureIdentityMigration.legacyService + "/encryption_key"] = SecureIdentityRecord(data: Data("invalid".utf8), protection: [:])
    check(SecureIdentityMigration.migrate(store: bad) == .invalid, "invalid legacy key not migrated")
}
