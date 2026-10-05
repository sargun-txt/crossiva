import Foundation

// Regional routing, payload-free wake requests, Crashlytics sanitization and BLE log privacy.

private func regionFixture() -> [String: Any] {
    let path = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
        .deletingLastPathComponent().appendingPathComponent("protocol/regions-v1.json")
    return try! JSONSerialization.jsonObject(with: Data(contentsOf: path)) as! [String: Any]
}

private func macSources() -> [(String, String)] {
    let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
    var out: [(String, String)] = []
    for dir in ["Crossiva", "CrossivaShare"] {
        let url = root.appendingPathComponent(dir)
        for file in (try? FileManager.default.contentsOfDirectory(at: url, includingPropertiesForKeys: nil)) ?? []
        where file.pathExtension == "swift" {
            out.append((file.lastPathComponent, (try? String(contentsOf: file, encoding: .utf8)) ?? ""))
        }
    }
    return out
}

func runRegionRoutingTests() {
    let fx = regionFixture()
    let regions = fx["regions"] as! [String: [String: Any]]
    check(Set(regions.keys) == Set(FirebaseRegion.all.map(\.id)), "regions match the shared fixture")
    for d in FirebaseRegion.all {
        let r = regions[d.id]!
        check(r["projectId"] as? String == d.projectID, "\(d.id) project")
        check(r["macAppName"] as? String == d.macAppName, "\(d.id) app name")
        check(r["isDefaultApp"] as? Bool == d.isDefaultApp, "\(d.id) default app")
        check(r["fcmIssuerProjectId"] as? String == d.fcmIssuerProjectID, "\(d.id) issuer")
        check(r["firestoreLocation"] as? String == d.firestoreLocation, "\(d.id) location")
        check(r["physicalResidency"] as? String == d.physicalResidency, "\(d.id) residency")
        check(r["productionReady"] as? Bool == d.productionReady && !d.productionReady, "\(d.id) not production-ready")
    }
    check((fx["fcmIssuer"] as! [String: String])["projectId"] == FirebaseRegion.fcmIssuerProjectID, "FCM issuer is Canada")
    check(FirebaseRegion.descriptor(for: "IN")!.physicalResidency.contains("NOT India-hosted"), "India residency is not overstated")

    // CA, US, IN route correctly.
    for d in FirebaseRegion.all {
        check(FirebaseRegion.verifyApps(region: d.id, defaultAppProject: "crossiva-dev-ca", selectedAppName: d.macAppName,
                                        selectedAppProject: d.projectID) == nil, "\(d.id) routes")
        check(FirebaseRegion.verifyClient(region: d.id, clientProjectID: d.projectID) == nil, "\(d.id) clients")
    }
    // Every mismatch fails closed with a specific condition.
    check(FirebaseRegion.verifyApps(region: "US", defaultAppProject: "crossiva-dev-ca", selectedAppName: FirebaseRegion.defaultAppName,
                                    selectedAppProject: "crossiva-dev-ca") == .wrongApp, "default-app fallback rejected")
    check(FirebaseRegion.verifyApps(region: "IN", defaultAppProject: "crossiva-dev-ca", selectedAppName: "CrossivaIN",
                                    selectedAppProject: "crossiva-dev-us") == .projectMismatch, "wrong regional project rejected")
    check(FirebaseRegion.verifyApps(region: "CA", defaultAppProject: "crossiva-dev-us", selectedAppName: FirebaseRegion.defaultAppName,
                                    selectedAppProject: "crossiva-dev-us") == .issuerMismatch, "non-Canada default app rejected")
    check(FirebaseRegion.verifyApps(region: "US", defaultAppProject: "crossiva-dev-ca", selectedAppName: nil,
                                    selectedAppProject: nil) == .missingConfig, "missing regional config fails closed")
    for bad in [nil, "", "EU", "us", "ca"] as [String?] {
        check(FirebaseRegion.verifyApps(region: bad, defaultAppProject: "crossiva-dev-ca", selectedAppName: "CrossivaUS",
                                        selectedAppProject: "crossiva-dev-us") == .unknownRegion, "unknown region \(bad ?? "nil")")
        check(FirebaseRegion.projectID(for: bad ?? "") == nil, "no project for \(bad ?? "nil")")
    }
    check(FirebaseRegion.verifyClient(region: "US", clientProjectID: "crossiva-dev-ca") == .clientMismatch, "wrong Auth/Firestore client")
    check(FirebaseRegion.verifyClient(region: "IN", clientProjectID: nil) == .clientMismatch, "missing client project")
    check(FirebaseRegion.verifyIssuer("crossiva-dev-ca") == nil, "Canada issuer accepted")
    for bad in ["crossiva-dev-us", "crossiva-dev-in", nil] as [String?] {
        check(FirebaseRegion.verifyIssuer(bad) == .issuerMismatch, "token issuer mismatch \(bad ?? "nil")")
    }
    for e in [CloudRegionError.wrongApp, .issuerMismatch, .missingConfig, .clientMismatch] {
        check(CrossivaErrors.from(e) == .regionMismatch, "\(e.rawValue) maps to region_mismatch")
    }

    // Source guards: one authority for project IDs; no implicit default-app clients.
    let sources = macSources()
    for (name, text) in sources where name != "FirebaseRegion.swift" {
        check(!text.contains("crossiva-dev-"), "\(name) names no Firebase project directly")
    }
    for (name, text) in sources {
        for pattern in [#"Firestore\.firestore\(\)"#, #"Auth\.auth\(\)"#] {
            check(text.range(of: pattern, options: .regularExpression) == nil, "\(name): \(pattern) would use the default app implicitly")
        }
    }
    let manager = sources.first { $0.0 == "FirebaseManager.swift" }!.1
    check(manager.contains("FirebaseRegion.verifyApps(") && manager.contains("verifyClient(region: region, clientProjectID: auth.app")
          && manager.contains("verifyClient(region: region, clientProjectID: db.app"), "startup verifies apps and both clients")
}

func runWakeRequestPolicyTests() {
    let id = "0123456789abcdef0123456789abcdef"
    func pairing(_ overrides: [String: Any?] = [:]) -> [String: Any] {
        var p: [String: Any] = ["pairingId": "P", "status": "active", "members": ["A", "M"]]
        for (k, v) in overrides { p[k] = v }
        return p
    }
    let fields = WakeRequestPolicy.fields(requestID: id, pairingID: "P", sourceUid: "A", pairing: pairing(), region: "IN")
    check(fields?["targetUid"] as? String == "M" && fields?["region"] as? String == "IN" && fields?["version"] as? Int == 1
          && fields?["reason"] as? String == "transfer" && fields?["requestId"] as? String == id, "wake targets the other member")
    check(WakeRequestPolicy.fields(requestID: id, pairingID: "P", sourceUid: "M", pairing: pairing(), region: "CA")?["targetUid"] as? String == "A",
          "either member may wake the other")
    let badPairings: [[String: Any]?] = [nil, pairing(["status": "pending"]), pairing(["pairingId": "Q"]), pairing(["members": ["A"]]),
                                          pairing(["members": ["A", "A"]]), pairing(["members": ["A", "M", "S"]]), pairing(["members": ["S", "M"]])]
    for p in badPairings {
        check(WakeRequestPolicy.fields(requestID: id, pairingID: "P", sourceUid: "A", pairing: p, region: "US") == nil, "no wake outside an active pairing")
    }
    for region in ["", "EU", "us"] {
        check(WakeRequestPolicy.fields(requestID: id, pairingID: "P", sourceUid: "A", pairing: pairing(), region: region) == nil, "region \(region)")
    }
    for bad in ["", "w1", id.uppercased(), id + "0"] {
        check(WakeRequestPolicy.fields(requestID: bad, pairingID: "P", sourceUid: "A", pairing: pairing(), region: "US") == nil, "request ID \(bad)")
    }
    let ids = Set((0..<200).map { _ in WakeRequestPolicy.newRequestID() })
    check(ids.count == 200 && ids.allSatisfy { $0.count == 32 && $0.allSatisfy { "0123456789abcdef".contains($0) } }, "fresh 128-bit nonces")
}

func runCrashPrivacyTests() {
    let secrets = ["SECRET-CLIPBOARD text", "482913", "Tax-Return-2025.pdf", "/Users/me/Documents/x.pdf", "file:///tmp/a",
                   "192.168.1.44", "pairing-7f3a9c", "uid-Q2xpcHN5bmM", "pairings/pairing-7f3a9c", "APA91bHun4MxP5", "a1b2c3d4e5f60718"]
    let leaky = NSError(domain: NSCocoaErrorDomain, code: 4, userInfo: [
        NSLocalizedDescriptionKey: secrets.joined(separator: " "), NSFilePathErrorKey: secrets[3],
        NSUnderlyingErrorKey: NSError(domain: "FIRFirestoreErrorDomain", code: 7, userInfo: [NSLocalizedDescriptionKey: secrets[8]])])
    struct Custom: Error { let text = "SECRET-CLIPBOARD text" }
    let captured = Box<[NSError]>([])
    let previous = CrashReports.sink
    CrashReports.sink = { captured.value.append($0) }
    CrashReports.record(component: "tcp_listener", leaky)
    CrashReports.record(component: secrets[0], Custom())
    CrashReports.record(component: "wake", NSError(domain: "FIRFirestoreErrorDomain", code: 7, userInfo: [NSLocalizedDescriptionKey: secrets[9]]))
    CrashReports.sink = previous
    check(captured.value.count == 3, "every record produces one sanitized report")
    for report in captured.value {
        check(report.domain == CrashReports.domain, "fixed report domain")
        check(Set(report.userInfo.keys) == ["component", "code", "type"], "report userInfo is the fixed safe set")
        let rendered = "\(report) \(report.userInfo) \(report.localizedDescription)"
        for secret in secrets { check(!rendered.contains(secret), "crash report never contains \(secret)") }
        check(report.userInfo[NSUnderlyingErrorKey] == nil && report.userInfo[NSFilePathErrorKey] == nil, "no underlying error or path")
    }
    check(captured.value[0].userInfo["code"] as? String == "io_failed" && captured.value[0].userInfo["component"] as? String == "tcp_listener",
          "file error maps to io_failed")
    check(captured.value[1].userInfo["component"] as? String == "redacted", "free-text component redacted")
    check(captured.value[2].userInfo["code"] as? String == "cloud_permission_denied", "Firestore error mapped")

    // Source guards: Crashlytics is reached only through the sanitized sink; no keys or user IDs.
    let sources = macSources()
    for (name, text) in sources {
        if name != "FirebaseManager.swift" { check(!text.contains("Crashlytics.crashlytics()"), "\(name) never calls Crashlytics directly") }
        for api in ["setCustomValue", "setUserID", "setCustomKeysAndValues", "Crashlytics.crashlytics().log("] {
            check(!text.contains(api), "\(name) never uses \(api)")
        }
    }
    let manager = sources.first { $0.0 == "FirebaseManager.swift" }!.1
    check(manager.contains("CrashReports.sink = { Crashlytics.crashlytics().record(error: $0) }"), "the only Crashlytics call records sanitized reports")
}

func runBleLogPrivacyTests() {
    // BLE/pairing logs never print advertised names, device names, addresses or IPs.
    let forbidden = ["publishedDeviceName", "deviceName", "localName", "peripheral.name", "identifier.uuidString",
                     "advertisedIp ??", "activeIPv4", "pairedDeviceName", "lastAndroidIp", "pairingId"]
    for (name, text) in macSources() {
        for line in text.components(separatedBy: "\n") where line.contains("NSLog(") || line.contains("print(") || line.contains(".record(") {
            let args = line.components(separatedBy: "\", ").dropFirst().joined(separator: ", ")
            let interpolations = line.components(separatedBy: "\\(").dropFirst().joined(separator: " ")
            func mentions(_ text: String, _ token: String) -> Bool {
                let pattern = "(?<![A-Za-z0-9_])" + NSRegularExpression.escapedPattern(for: token) + "(?![A-Za-z0-9_])"
                return text.range(of: pattern, options: .regularExpression) != nil
            }
            for token in forbidden where mentions(args, token) || mentions(interpolations, token) {
                // `.utf8.count` and `!= nil` reduce a value to a length or flag.
                let reduced = args.contains("\(token).utf8.count") || args.contains("\(token) != nil")
                if !reduced { check(false, "\(name): log prints \(token): \(line.trimmingCharacters(in: .whitespaces).prefix(120))") }
            }
        }
    }
    check(true, "BLE log privacy scan completed")
}
