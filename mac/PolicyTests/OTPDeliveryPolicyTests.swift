import Foundation

func runOTPDeliveryPolicyTests() {
    check(OTPSourceDiagnostics.fingerprint("012345") == OTPSourceDiagnostics.fingerprint("012345"),
          "source diagnostics correlate identical synthetic OTPs within a launch")
    check(OTPSourceDiagnostics.fingerprint("012345") != OTPSourceDiagnostics.fingerprint("12345"),
          "source diagnostics distinguish leading-zero synthetic OTP")
    check(OTPSourceDiagnostics.payloadFingerprint("synthetic-payload") == OTPSourceDiagnostics.payloadFingerprint("synthetic-payload"),
          "ciphertext fingerprints permit Android upload to Mac document correlation")
    runOTPDeliveryLedgerTests()
    let now = Date(timeIntervalSince1970: 1_000)
    let older = now.addingTimeInterval(-10)
    let newer = now.addingTimeInterval(-1)
    for (current, stale) in [("34566", "75471"), ("454545", "242226")] {
        // Reproduce the old loop's overwrite with synthetic decoded documents.
        let decoded = [current, stale]
        var oldClipboard = ""
        for code in decoded { oldClipboard = code }
        check(oldClipboard == stale, "old snapshot loop reproduces stale OTP overwrite")
        let index = OTPDeliveryPolicy.newestIndex(timestamps: [newer, older], now: now, lastDelivered: nil)!
        check(decoded[index] == current, "newest-only delivery preserves synthetic \(current)")
    }
    check(OTPDeliveryPolicy.newestIndex(timestamps: [newer, older], now: now, lastDelivered: nil) == 0,
          "older snapshot OTP cannot overwrite newest OTP")
    check(OTPDeliveryPolicy.newestIndex(timestamps: [older, newer], now: now, lastDelivered: nil) == 1,
          "newest OTP selection is independent of snapshot order")
    check(OTPDeliveryPolicy.newestIndex(timestamps: [older, newer], now: now, lastDelivered: newer) == nil,
          "repeated snapshots do not replay already delivered OTPs")
    check(OTPDeliveryPolicy.newestIndex(timestamps: [older], now: now, lastDelivered: now) == nil,
          "old cloud OTP cannot replace newer local OTP")
    check(OTPDeliveryPolicy.newestIndex(timestamps: [nil, now.addingTimeInterval(-30), now.addingTimeInterval(1)],
          now: now, lastDelivered: nil) == nil, "missing, expired and future timestamps fail closed")
    for code in ["34566", "454545", "012345", "111111", "999999", "1234", "12345678"] {
        check(String(data: Data(code.utf8), encoding: .utf8) == code,
              "synthetic OTP UTF-8 preserves \(code)")
    }
}

private func runOTPDeliveryLedgerTests() {
    let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: directory) }
    let file = directory.appendingPathComponent("ledger.json")
    let start = Date(timeIntervalSince1970: 2_000)
    func candidate(_ id: String, _ seconds: TimeInterval) -> OTPDeliveryLedger.Candidate {
        .init(identity: OTPDeliveryLedger.identity(project: "synthetic-project", pairing: "synthetic-pair",
            document: "notifications/\(id)"), timestamp: start.addingTimeInterval(seconds))
    }
    let t1 = candidate("old-75471", 1)
    let t2 = candidate("old-242226", 2)
    let t3 = candidate("new-34566", 3)
    let t4 = candidate("new-454545", 4)
    let t5 = candidate("new-012345", 5)
    let ledger = OTPDeliveryLedger(file: file, startedAt: start)
    let first = ledger.reserveNewest([t2, t3, t1], now: start.addingTimeInterval(3))!
    check(first.identity == t3.identity, "history T1/T2/T3 selects only synthetic 34566")
    check(ledger.reserveNewest([t1, t2, t3], now: start.addingTimeInterval(3)) == nil,
          "identical scan before async completion cannot queue duplicate")
    check(ledger.complete(first, now: start.addingTimeInterval(3)), "reserved newest OTP delivers once")
    check(!ledger.complete(first, now: start.addingTimeInterval(3)), "same queued completion cannot deliver twice")
    check(ledger.reserveNewest([t1, t2, t3], now: start.addingTimeInterval(3)) == nil,
          "consumed newest never exposes older unprocessed history")
    let second = ledger.reserveNewest([t1, t2, t3, t4], now: start.addingTimeInterval(4))!
    check(second.identity == t4.identity && ledger.complete(second, now: start.addingTimeInterval(4)),
          "new synthetic 454545 supersedes old history")
    let restarted = OTPDeliveryLedger(file: file, startedAt: start.addingTimeInterval(4.5))
    check(restarted.reserveNewest([t1, t2, t3, t4], now: start.addingTimeInterval(4.5)) == nil,
          "restart cannot replay old history")
    let third = restarted.reserveNewest([t1, t2, t3, t4, t5], now: start.addingTimeInterval(5))!
    check(third.identity == t5.identity && restarted.complete(third, now: start.addingTimeInterval(5)),
          "new synthetic 012345 eligible after restart")
    check(restarted.reserveNewest([t5], now: start.addingTimeInterval(5)) == nil,
          "new OTP delivered exactly once")
    let modified = OTPDeliveryLedger.Candidate(identity: t5.identity, timestamp: start.addingTimeInterval(6))
    check(restarted.reserveNewest([modified], now: start.addingTimeInterval(6)) == nil,
          "timestamp update of same stable document cannot re-enable consumed OTP")
    let a = candidate("close-a", 7)
    let b = candidate("close-b", 7.001)
    let queuedA = restarted.reserveNewest([a], now: start.addingTimeInterval(7))!
    let queuedB = restarted.reserveNewest([a, b], now: start.addingTimeInterval(7.001))!
    check(!restarted.complete(queuedA, now: start.addingTimeInterval(7.002)),
          "newer arrival invalidates older queued async delivery")
    check(restarted.complete(queuedB, now: start.addingTimeInterval(7.002)),
          "only newest close arrival completes")
    let crashPending = candidate("crash-pending", 8)
    check(restarted.reserveNewest([crashPending], now: start.addingTimeInterval(8)) != nil,
          "reservation persists before completion")
    let crashRestart = OTPDeliveryLedger(file: file, startedAt: start.addingTimeInterval(8.1))
    check(crashRestart.reserveNewest([crashPending], now: start.addingTimeInterval(8.1)) == nil,
          "restart after reservation before completion cannot replay")
    let c = candidate("cancel-pending", 9)
    let queuedC = crashRestart.reserveNewest([c], now: start.addingTimeInterval(9))!
    crashRestart.cancelPending()
    check(!crashRestart.complete(queuedC, now: start.addingTimeInterval(9)), "listener stop invalidates queued work")
    let d = candidate("local-superseded", 10)
    let queuedD = crashRestart.reserveNewest([d], now: start.addingTimeInterval(10))!
    crashRestart.supersedeWithLocalDelivery(at: start.addingTimeInterval(10.1))
    check(!crashRestart.complete(queuedD, now: start.addingTimeInterval(10.2)),
          "newer local OTP supersedes queued cloud OTP")
    check(crashRestart.reserveNewest([candidate("expired", 11)], now: start.addingTimeInterval(41)) == nil,
          "30-second freshness cutoff rejects historical OTP")
    check(crashRestart.reserveNewest([candidate("future", 50)], now: start.addingTimeInterval(20)) == nil,
          "future timestamp rejected")
    let equalA = candidate("equal-a", 20)
    let equalB = candidate("equal-b", 20)
    let chosen = crashRestart.reserveNewest([equalA, equalB], now: start.addingTimeInterval(20))!
    check(crashRestart.complete(chosen, now: start.addingTimeInterval(20)), "equal timestamps select one candidate")
    check(crashRestart.reserveNewest([equalA, equalB], now: start.addingTimeInterval(20)) == nil,
          "equal timestamp alternatives cannot replay on next scan")
    let stored = try! String(contentsOf: file, encoding: .utf8)
    check(!stored.contains("012345") && !stored.contains("75471") && !stored.contains("242226"),
          "dedupe file contains no synthetic OTP plaintext")
    let corruptFile = directory.appendingPathComponent("corrupt.json")
    try! Data("invalid".utf8).write(to: corruptFile)
    let corrupt = OTPDeliveryLedger(file: corruptFile, startedAt: start)
    check(corrupt.reserveNewest([t3], now: start.addingTimeInterval(3)) == nil,
          "corrupt persistence fails closed")
    let firstInstall = OTPDeliveryLedger(file: directory.appendingPathComponent("first-install.json"),
        startedAt: start.addingTimeInterval(2.5))
    check(firstInstall.reserveNewest([t1, t2], now: start.addingTimeInterval(3)) == nil,
          "initial startup excludes even fresh pre-start history")
    let sharedFile = directory.appendingPathComponent("two-instances.json")
    let instanceA = OTPDeliveryLedger(file: sharedFile, startedAt: start)
    let instanceB = OTPDeliveryLedger(file: sharedFile, startedAt: start)
    let instanceAPending = instanceA.reserveNewest([t3], now: start.addingTimeInterval(3))!
    check(instanceB.reserveNewest([t3], now: start.addingTimeInterval(3)) == nil,
          "second app instance cannot reserve same stable identity")
    let instanceBPending = instanceB.reserveNewest([t4], now: start.addingTimeInterval(4))!
    check(!instanceA.complete(instanceAPending, now: start.addingTimeInterval(4)),
          "newer OTP in second app instance supersedes first instance queued delivery")
    check(instanceB.complete(instanceBPending, now: start.addingTimeInterval(4)),
          "newest shared-ledger OTP completes only once")
    var writes = [String]()
    for (index, code) in ["34566", "454545", "012345", "111111", "999999", "1234", "12345678"].enumerated() {
        let timestamp = TimeInterval(100 + index)
        let notification = candidate("regression-\(index)", timestamp)
        let reservation = crashRestart.reserveNewest([notification], now: start.addingTimeInterval(timestamp))!
        check(crashRestart.complete(reservation, now: start.addingTimeInterval(timestamp), write: { writes.append(code) }),
              "synthetic OTP \(code) clipboard callback runs once")
        check(!crashRestart.complete(reservation, now: start.addingTimeInterval(timestamp), write: { writes.append("unexpected") }),
              "synthetic OTP \(code) repeated completion produces no clipboard write")
    }
    check(writes == ["34566", "454545", "012345", "111111", "999999", "1234", "12345678"],
          "all required synthetic OTP strings copied exactly once including leading zero")
}
