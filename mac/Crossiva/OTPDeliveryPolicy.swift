import Foundation
import CryptoKit
import Darwin

/// Persist metadata before queuing a clipboard side effect (at-most-once, fail closed).
/// A crash after reservation may drop an OTP, but must never replay it on restart.
final class OTPDeliveryLedger {
    struct Candidate {
        let identity: String
        let timestamp: Date
    }
    private struct State: Codable {
        var consumed: Set<String> = []
        var watermark: Date? = nil
    }
    static let freshness: TimeInterval = 30
    private let file: URL
    private let startedAt: Date
    private var state = State()
    private var usable = true
    private var pending: String?

    init(file: URL, startedAt: Date = Date()) {
        self.file = file
        self.startedAt = startedAt
        if FileManager.default.fileExists(atPath: file.path) {
            do { state = try JSONDecoder().decode(State.self, from: Data(contentsOf: file)) }
            catch { usable = false } // Corrupt history must not enable replays.
        }
    }

    static func identity(project: String, pairing: String, document: String) -> String {
        // Length-safe structured encoding; no OTP plaintext or low-entropy OTP hash.
        let metadata = try! JSONEncoder().encode([project, pairing, document])
        return SHA256.hash(data: metadata).map { String(format: "%02x", $0) }.joined()
    }

    func reserveNewest(_ candidates: [Candidate], now: Date) -> Candidate? {
        withLockedState(failure: nil) { reserveNewestLocked(candidates, now: now) }
    }

    private func reserveNewestLocked(_ candidates: [Candidate], now: Date) -> Candidate? {
        guard usable else { return nil }
        let floor = max(startedAt, state.watermark ?? startedAt)
        let eligible = candidates.filter({ candidate in
            let age = now.timeIntervalSince(candidate.timestamp)
            return age >= 0 && age < Self.freshness && candidate.timestamp > floor
                && !state.consumed.contains(candidate.identity)
        })
#if DEBUG
        print("CrossivaOTP stage=scan discovered=\(candidates.count) eligible=\(eligible.count) consumed=\(state.consumed.count) startupCutoff=\(startedAt.timeIntervalSince1970) freshnessSeconds=\(Self.freshness)")
#endif
        guard let newest = eligible.max(by: {
            if $0.timestamp == $1.timestamp { return $0.identity < $1.identity }
            return $0.timestamp < $1.timestamp
        }) else { return nil }
        var updated = state
        updated.consumed.insert(newest.identity)
        updated.watermark = newest.timestamp
        guard persist(updated) else { pending = nil; return nil }
        state = updated
        pending = newest.identity
#if DEBUG
        print("CrossivaOTP stage=reserved identity=\(newest.identity) timestamp=\(newest.timestamp.timeIntervalSince1970) persisted=true")
#endif
        return newest
    }

    func complete(_ candidate: Candidate, now: Date, write: () -> Void = {}) -> Bool {
        withLockedState(failure: false) {
            guard completeLocked(candidate, now: now) else { return false }
            // Hold the cross-process lock through the synchronous clipboard side effect.
            write()
            return true
        }
    }

    private func completeLocked(_ candidate: Candidate, now: Date) -> Bool {
        guard usable, pending == candidate.identity,
              state.watermark == candidate.timestamp else { return false }
        pending = nil // Invalidate before performing the synchronous clipboard write.
        let age = now.timeIntervalSince(candidate.timestamp)
#if DEBUG
        print("CrossivaOTP stage=delivery identity=\(candidate.identity) ageSeconds=\(age)")
#endif
        return age >= 0 && age < Self.freshness
    }

    func cancelPending() { pending = nil }
    var diagnosticStartupTime: Date { startedAt }

    // Read-only source diagnostics; does not reserve or alter consumed state.
    func diagnosticReason(identity: String, timestamp: Date?, now: Date) -> String {
        guard usable else { return "persistence-unavailable" }
        guard let timestamp else { return "missing-timestamp" }
        if state.consumed.contains(identity) { return "consumed-identity" }
        if timestamp <= startedAt { return "predates-startup" }
        let age = now.timeIntervalSince(timestamp)
        if age < 0 { return "future-timestamp" }
        if age >= Self.freshness { return "expired" }
        if let watermark = state.watermark, timestamp <= watermark { return "superseded" }
        return "fresh-unconsumed-candidate"
    }

    func supersedeWithLocalDelivery(at time: Date) {
        pending = nil
        _ = withLockedState(failure: false) {
            var updated = state
            updated.watermark = max(time, state.watermark ?? time)
            if persist(updated) { state = updated; return true }
            return false
        }
    }

    // Separate running app instances must not each reserve the same notification.
    private func withLockedState<T>(failure: T, _ action: () -> T) -> T {
        guard usable else { return failure }
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(),
                withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            let descriptor = open(file.path + ".lock", O_CREAT | O_RDWR, 0o600)
            guard descriptor >= 0 else { usable = false; return failure }
            defer { close(descriptor) }
            guard flock(descriptor, LOCK_EX) == 0 else { usable = false; return failure }
            defer { flock(descriptor, LOCK_UN) }
            if FileManager.default.fileExists(atPath: file.path) {
                state = try JSONDecoder().decode(State.self, from: Data(contentsOf: file))
            }
            return action()
        } catch { usable = false; pending = nil; return failure }
    }

    private func persist(_ updated: State) -> Bool {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(),
                withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
            try JSONEncoder().encode(updated).write(to: file, options: .atomic)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: file.path)
            return true
        } catch { usable = false; return false }
    }
}

/// OTP notifications must not replay older values over a newer clipboard delivery.
enum OTPDeliveryPolicy {
    static func newestIndex(timestamps: [Date?], now: Date, lastDelivered: Date?) -> Int? {
        timestamps.indices.filter { index in
            guard let timestamp = timestamps[index] else { return false }
            let age = now.timeIntervalSince(timestamp)
            return age >= 0 && age < 30 && (lastDelivered == nil || timestamp > lastDelivered!)
        }.max { timestamps[$0]! < timestamps[$1]! }
    }
}
