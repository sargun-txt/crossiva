import Foundation

/// Keychain-to-Keychain migration. Secret bytes never pass through a file, defaults or logs.
nonisolated struct SecureIdentityRecord {
    let data: Data
    let protection: [String: Any]
}
nonisolated protocol SecureIdentityStore {
    func read(service: String, account: String) throws -> SecureIdentityRecord?
    func write(_ record: SecureIdentityRecord, service: String, account: String) throws
    func remove(service: String, account: String) throws
}
nonisolated enum SecureIdentityMigration {
    static let legacyService = "com.clipsync.encryption"
    static let service = "com.singheverything.crossiva.encryption"
    static let accounts = ["encryption_key", "current_pairing_id"]
    enum Result { case empty, migrated, conflict, invalid, failed }

    static func migrate(store: SecureIdentityStore) -> Result {
        do {
            var records: [String: SecureIdentityRecord] = [:]
            for account in accounts {
                guard let old = try store.read(service: legacyService, account: account) else { continue }
                guard valid(old.data, account: account) else { return .invalid }
                if let current = try store.read(service: service, account: account), current.data != old.data {
                    return .conflict // Never combine two different pairing identities.
                }
                records[account] = old
            }
            if records.isEmpty { return .empty }
            if let oldPair = records["current_pairing_id"], records["encryption_key"] == nil {
                guard let currentPair = try store.read(service: service, account: "current_pairing_id"),
                      currentPair.data == oldPair.data,
                      try store.read(service: service, account: "encryption_key") != nil else { return .invalid }
            }
            for (account, record) in records {
                if try store.read(service: service, account: account) == nil {
                    try store.write(record, service: service, account: account)
                }
                guard let verified = try store.read(service: service, account: account),
                      verified.data == record.data else { return .failed }
            }
            // All writes have been read back before any legacy account is deleted.
            for account in records.keys { try store.remove(service: legacyService, account: account) }
            return .migrated
        } catch { return .failed }
    }
    static func valid(_ data: Data, account: String) -> Bool {
        guard let text = String(data: data, encoding: .utf8), !text.isEmpty else { return false }
        if account == "encryption_key" {
            return text.count == 64 && text.utf8.allSatisfy { (48...57).contains($0) || (65...70).contains($0) || (97...102).contains($0) }
        }
        return text.utf8.count <= 256
    }
}
